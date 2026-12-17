"""mobile-use 操作者 CLI（默认使用后台虚拟屏）。

通过 Relay 向 Android 执行器下发 status/observe/launch/tap/swipe/input/back 及主屏交接单步动作。
默认所有界面动作均发往后台虚拟屏，不抢占用户主屏。
"""
import argparse
import getpass
import hashlib
import http.client
import json
import os
import platform
import re
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from contextlib import closing, contextmanager
from functools import wraps
from pathlib import Path
from urllib.parse import quote
from urllib.request import ProxyHandler, Request, build_opener
from urllib.error import HTTPError, URLError

_DIRECT_OPENER = build_opener(ProxyHandler({}))
_PROXY_OPENER = build_opener()

try:
    from .e2e_signer import (
        generate_keypair_hex as _generate_keypair_hex,
        sign_action as _sign_action,
        sign_refresh_proof as _sign_refresh_proof,
    )
except ImportError:
    from e2e_signer import (
        generate_keypair_hex as _generate_keypair_hex,
        sign_action as _sign_action,
        sign_refresh_proof as _sign_refresh_proof,
    )

# Keep self-update usable if an earlier online update was interrupted.
try:
    if __package__:
        from . import app_memory_rules as memory
    else:
        import app_memory_rules as memory
except ImportError:
    if "self-update" not in sys.argv:
        raise SystemExit("missing app_memory_rules.py; run self-update or reinstall the complete Skill")


USER_CONFIG_PATH = Path(
    os.environ.get(
        "MOBILE_USE_CONFIG",
        "~/.config/mobile-use/operator.env",
    )
).expanduser()

PLAYBOOKS_PATH = Path(
    os.environ.get(
        "MOBILE_USE_PLAYBOOKS",
        "~/.config/mobile-use/playbooks.json",
    )
).expanduser()

LOOP_STATE_PATH = Path(
    os.environ.get(
        "MOBILE_USE_STATE_FILE",
        "~/.config/mobile-use/loop_state.json",
    )
).expanduser()

SKILL_SYNC_STATE_PATH = Path(
    os.environ.get(
        "MOBILE_USE_SYNC_STATE",
        "~/.config/mobile-use/skill_sync.json",
    )
).expanduser()

_AUTO_SYNC_INTERVAL_SEC = 600
_STAGNANT_THRESHOLD = 2
_VAR_PATTERN = re.compile(r"\{\{([a-zA-Z0-9_.-]+)\}\}")

_APP_ALIASES = {
    "微信": "com.tencent.mm",
    "wechat": "com.tencent.mm",
    "支付宝": "com.eg.android.AlipayGphone",
    "alipay": "com.eg.android.AlipayGphone",
    "淘宝": "com.taobao.taobao",
    "taobao": "com.taobao.taobao",
    "闲鱼": "com.taobao.idlefish",
    "xianyu": "com.taobao.idlefish",
    "京东": "com.jingdong.app.mall",
    "jd": "com.jingdong.app.mall",
    "拼多多": "com.xunmeng.pinduoduo",
    "pdd": "com.xunmeng.pinduoduo",
    "美团": "com.sankuai.meituan",
    "饿了么": "me.ele",
    "抖音": "com.ss.android.ugc.aweme",
    "douyin": "com.ss.android.ugc.aweme",
    "小红书": "com.xingin.xhs",
    "xhs": "com.xingin.xhs",
    "b站": "tv.danmaku.bili",
    "哔哩哔哩": "tv.danmaku.bili",
    "bilibili": "tv.danmaku.bili",
    "高德": "com.autonavi.minimap",
    "高德地图": "com.autonavi.minimap",
    "百度地图": "com.baidu.BaiduMap",
    "12306": "com.MobileTicket",
    "铁路12306": "com.MobileTicket",
    "去哪儿": "com.Qunar",
    "携程": "ctrip.android.view",
    "滴滴": "com.sdu.didi.psnger",
    "神州租车": "com.szzc",
    "中国移动": "com.greenpoint.android.mc10086.activity",
    "移动": "com.greenpoint.android.mc10086.activity",
    "中国联通": "com.sinovatech.unicom.ui",
    "中国电信": "com.ct.client",
    "网易云音乐": "com.netease.cloudmusic",
    "qq音乐": "com.tencent.qqmusic",
    "qq": "com.tencent.mobileqq",
    "飞书": "com.ss.android.lark",
    "钉钉": "com.alibaba.android.rimet",
    "微博": "com.sina.weibo",
    "知乎": "com.zhihu.android",
    "nekobox": "moe.nb4a",
    "设置": "com.android.settings",
    "settings": "com.android.settings",
    "chrome": "com.android.chrome",
}


def resolve_package_name(name):
    """Resolve Chinese/common App aliases to Android package names; pass full package names through."""
    if not name:
        return name
    raw = name.strip()
    if "." in raw:
        return raw
    return _APP_ALIASES.get(raw.lower(), raw)


_CONFIG_KEYS = {
    "MOBILE_USE_BASE_URL",
    "MOBILE_USE_OPERATOR_TOKEN",
    "MOBILE_USE_OPERATOR_PRIVATE_KEY",
    "MOBILE_USE_DEFAULT_DEVICE_ID",
    "MOBILE_USE_SLOT",
    "MOBILE_USE_CLIENT_ID",
    "MOBILE_USE_REFRESH_TOKEN",
    "MOBILE_USE_ACCESS_EXPIRES_AT",
}


def _active_config_path():
    if USER_CONFIG_PATH.is_file():
        return USER_CONFIG_PATH
    sibling = Path(__file__).resolve().parent / "operator.env"
    if sibling.is_file():
        return sibling
    return USER_CONFIG_PATH


def _load_user_config():
    """Read the local operator endpoint/token/key without changing process-wide environment."""
    path = _active_config_path()
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except (FileNotFoundError, OSError):
        return {}
    config = {}
    for line in lines:
        key, separator, value = line.strip().partition("=")
        if separator and key in _CONFIG_KEYS:
            config[key] = value
    return config


def _save_user_config(updates):
    """Persist updated auth keys to operator.env with strict 0600 permissions."""
    path = _active_config_path()
    current = _load_user_config()
    current.update({k: str(v) for k, v in updates.items() if k in _CONFIG_KEYS and v is not None})
    path.parent.mkdir(parents=True, exist_ok=True)
    content = "\n".join(f"{k}={v}" for k, v in current.items() if v != "") + "\n"
    tmp = path.with_suffix(".env.tmp")
    tmp.write_text(content, encoding="utf-8")
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    tmp.replace(path)
    USER_CONFIG.clear()
    USER_CONFIG.update(current)


def _collect_machine_info():
    """Collect privacy-preserving local computer metadata for phone approval & audit."""
    hostname = socket.gethostname() or "unknown"
    os_info = f"{platform.system()} {platform.release()} ({platform.machine()})"
    try:
        username = getpass.getuser()
    except Exception:
        username = os.environ.get("USER") or os.environ.get("USERNAME") or ""
    raw_id = ""
    for candidate in ("/etc/machine-id", "/var/lib/dbus/machine-id"):
        try:
            text = Path(candidate).read_text(encoding="utf-8").strip()
            if text:
                raw_id = text
                break
        except OSError:
            pass
    if not raw_id and platform.system() == "Darwin":
        try:
            out = subprocess.check_output(
                ["ioreg", "-rd1", "-c", "IOPlatformExpertDevice"],
                timeout=2,
                text=True,
                stderr=subprocess.DEVNULL,
            )
            m = re.search(r'"IOPlatformUUID"\s*=\s*"([^"]+)"', out)
            if m:
                raw_id = m.group(1)
        except Exception:
            pass
    if not raw_id:
        raw_id = f"{uuid.getnode()}:{hostname}"
    fp = hashlib.sha256(raw_id.encode("utf-8")).hexdigest()[:12]
    return {
        "hostname": hostname[:64],
        "os": os_info[:64],
        "username": username[:64],
        "machine_fingerprint": fp,
    }


USER_CONFIG = _load_user_config()
DEFAULT_BASE_URL = os.environ.get(
    "MOBILE_USE_BASE_URL",
    USER_CONFIG.get("MOBILE_USE_BASE_URL", "http://127.0.0.1:8788"),
)


def request_json(method, path, body=None, timeout=30, token=None):
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    url = f"{base_url_from_env().rstrip('/')}{path}"
    req = Request(url, data=data, headers=headers, method=method)
    opener = _PROXY_OPENER if os.environ.get("MOBILE_USE_USE_PROXY") == "1" else _DIRECT_OPENER
    try:
        with opener.open(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
            return resp.status, json.loads(text) if text else {}
    except HTTPError as exc:
        text = exc.read().decode("utf-8", errors="replace")
        try:
            body = json.loads(text)
        except json.JSONDecodeError:
            body = {"detail": text}
        return exc.code, body
    except URLError as exc:
        return 0, {"detail": str(exc)}


def base_url_from_env():
    return (os.environ.get("MOBILE_USE_BASE_URL") or DEFAULT_BASE_URL).rstrip("/")


def operator_token():
    _maybe_refresh_access_token()
    return os.environ.get("MOBILE_USE_OPERATOR_TOKEN") or USER_CONFIG.get("MOBILE_USE_OPERATOR_TOKEN")


def operator_private_key():
    return os.environ.get("MOBILE_USE_OPERATOR_PRIVATE_KEY") or USER_CONFIG.get("MOBILE_USE_OPERATOR_PRIVATE_KEY")


def operator_client_id():
    return os.environ.get("MOBILE_USE_CLIENT_ID") or USER_CONFIG.get("MOBILE_USE_CLIENT_ID") or None


def _maybe_refresh_access_token(force=False):
    """Silently rotate 24h access token using refresh token + Ed25519 proof before expiry.

    If Relay state was rebuilt from the phone's authoritative pubkey directory,
    proving possession of the Ed25519 private key self-heals the session without re-pairing.
    """
    if os.environ.get("MOBILE_USE_OPERATOR_TOKEN"):
        return False
    cid = USER_CONFIG.get("MOBILE_USE_CLIENT_ID")
    priv = USER_CONFIG.get("MOBILE_USE_OPERATOR_PRIVATE_KEY")
    if not (cid and priv):
        return False
    rtok = USER_CONFIG.get("MOBILE_USE_REFRESH_TOKEN") or f"mbr_{uuid.uuid4().hex}{uuid.uuid4().hex[:16]}"
    try:
        exp = int(USER_CONFIG.get("MOBILE_USE_ACCESS_EXPIRES_AT") or "0")
    except ValueError:
        exp = 0
    now = int(time.time())
    if not force and exp > now + 600 and USER_CONFIG.get("MOBILE_USE_OPERATOR_TOKEN"):
        return False
    try:
        ts, sig_hex = _sign_refresh_proof(cid, rtok, priv, now_sec=now)
        status, body = request_json(
            "POST",
            "/api/mobile/auth/refresh",
            {"client_id": cid, "refresh_token": rtok, "ts": ts, "sig": sig_hex},
            timeout=15,
        )
        if status == 200 and isinstance(body, dict) and body.get("access_token"):
            _save_user_config({
                "MOBILE_USE_OPERATOR_TOKEN": body["access_token"],
                "MOBILE_USE_REFRESH_TOKEN": rtok,
                "MOBILE_USE_ACCESS_EXPIRES_AT": body.get("access_expires_at", now + 86400),
            })
            return True
    except Exception:
        pass
    return False


_REFRESHABLE_AUTH_CODES = {"access_token_expired", "invalid_access_token"}


def _request_authed_json(method, path, body=None, timeout=30):
    status, resp_body = request_json(method, path, body=body, timeout=timeout, token=operator_token())
    if status == 401 and isinstance(resp_body, dict):
        detail = resp_body.get("detail")
        code = detail.get("code") if isinstance(detail, dict) else detail
        if code in _REFRESHABLE_AUTH_CODES and _maybe_refresh_access_token(force=True):
            status, resp_body = request_json(method, path, body=body, timeout=timeout, token=operator_token())
    return status, resp_body


def auth_login(args):
    """Pair this computer with the phone using a 1-hour single-use pairing code and a local Ed25519 keypair."""
    priv_hex, pub_hex = _generate_keypair_hex()
    machine = _collect_machine_info()
    client_id = f"cli-{uuid.uuid4().hex[:10]}"
    slot = args.slot or os.environ.get("MOBILE_USE_SLOT") or "default"
    name = (args.name or "").strip() or f"{machine['username'] or 'agent'}@{machine['hostname']}"

    status, body = request_json(
        "POST",
        "/api/mobile/auth/request",
        {
            "code": args.code.strip().upper(),
            "client_id": client_id,
            "name": name,
            "slot": slot,
            "pubkey": pub_hex,
            **machine,
        },
        timeout=15,
    )
    if status != 200 or not isinstance(body, dict) or not body.get("request_id"):
        print_json({"status": status, "body": body})
        return 1

    request_id = body["request_id"]
    sys.stderr.write(
        f"[mobile-use] 已向手机提交授权申请（名称={name}, 槽位={slot}, 公钥指纹={pub_hex[:12]}），请在手机「天上飞 → 已授权电脑」点批准…\n"
    )
    sys.stderr.flush()

    deadline = time.time() + max(30, int(args.wait_timeout))
    while time.time() < deadline:
        time.sleep(2.0)
        p_status, p_body = request_json("GET", f"/api/mobile/auth/poll/{quote(request_id)}", timeout=15)
        if p_status != 200 or not isinstance(p_body, dict):
            continue
        state = p_body.get("status")
        if state == "pending":
            continue
        if state == "rejected":
            print_json({"status": "rejected", "detail": "authorization was rejected on the phone"})
            return 1
        if state == "approved":
            _save_user_config({
                "MOBILE_USE_BASE_URL": base_url_from_env(),
                "MOBILE_USE_CLIENT_ID": client_id,
                "MOBILE_USE_OPERATOR_TOKEN": p_body["access_token"],
                "MOBILE_USE_REFRESH_TOKEN": p_body["refresh_token"],
                "MOBILE_USE_ACCESS_EXPIRES_AT": p_body["access_expires_at"],
                "MOBILE_USE_OPERATOR_PRIVATE_KEY": priv_hex,
                "MOBILE_USE_DEFAULT_DEVICE_ID": p_body["target_id"],
                "MOBILE_USE_SLOT": p_body.get("slot") or slot,
            })
            print_json({
                "status": "approved",
                "clientId": client_id,
                "name": name,
                "targetId": p_body["target_id"],
                "slot": p_body.get("slot") or slot,
                "trusted": p_body.get("trusted", False),
                "pubkeyFingerprint": pub_hex[:12],
                "machine": machine,
                "configPath": str(_active_config_path()),
            })
            return 0
    print_json({"status": "timeout", "detail": "timed out waiting for phone approval"})
    return 1


def auth_status(args):
    cid = operator_client_id()
    exp = USER_CONFIG.get("MOBILE_USE_ACCESS_EXPIRES_AT")
    print_json({
        "status": "ok",
        "mode": "per_client_v2" if cid else "legacy_shared_v1",
        "clientId": cid,
        "slot": _resolve_slot(args),
        "defaultDeviceId": USER_CONFIG.get("MOBILE_USE_DEFAULT_DEVICE_ID"),
        "accessExpiresAt": int(exp) if exp and exp.isdigit() else None,
        "configPath": str(_active_config_path()),
        "machine": _collect_machine_info(),
    })
    return 0


def print_json(value):
    print(json.dumps(value, ensure_ascii=False, indent=2))


def new_session_id():
    return f"sess-{uuid.uuid4().hex[:12]}"


def request_bytes(path, timeout=15, token=None):
    headers = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    url = f"{base_url_from_env().rstrip('/')}{path}"
    req = Request(url, headers=headers, method="GET")
    opener = _PROXY_OPENER if os.environ.get("MOBILE_USE_USE_PROXY") == "1" else _DIRECT_OPENER
    try:
        with opener.open(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except HTTPError as exc:
        return exc.code, b""
    except URLError:
        return 0, b""


def sync_skill_files(force=False, timeout=8):
    """Online sync skill code/docs from Relay /api/mobile/skill/* without ever touching operator.env."""
    if not force and os.environ.get("MOBILE_USE_NO_AUTO_UPDATE") == "1":
        return {"status": "skipped", "reason": "disabled"}
    tok = operator_token()
    if not tok:
        return {"status": "skipped", "reason": "no_token"}
    now = int(time.time())
    if not force:
        st = _load_json_file(SKILL_SYNC_STATE_PATH, {})
        if now - int(st.get("lastCheckedAt", 0)) < _AUTO_SYNC_INTERVAL_SEC:
            return {"status": "skipped", "reason": "recent"}

    code, manifest = _request_authed_json("GET", "/api/mobile/skill/manifest", timeout=timeout)
    if code != 200 or not isinstance(manifest, dict) or not isinstance(manifest.get("files"), dict):
        return {"status": "error", "httpStatus": code}
    tok = operator_token()

    skill_dir = Path(__file__).resolve().parent
    updated, failed = [], []
    for rel, meta in manifest["files"].items():
        if not isinstance(meta, dict) or ".." in rel or rel.startswith("/") or rel == "operator.env":
            continue
        expected_sha = meta.get("sha256", "")
        dest = skill_dir / rel
        local_sha = hashlib.sha256(dest.read_bytes()).hexdigest() if dest.is_file() else ""
        if local_sha == expected_sha:
            continue
        fc, raw = request_bytes(f"/api/mobile/skill/file?path={quote(rel)}", timeout=timeout, token=tok)
        if fc != 200 or hashlib.sha256(raw).hexdigest() != expected_sha:
            failed.append(rel)
            continue
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_suffix(dest.suffix + ".sync.tmp")
        tmp.write_bytes(raw)
        tmp.replace(dest)
        updated.append(rel)

    if failed:
        return {"status": "error", "reason": "incomplete_update", "failed": failed, "updated": updated}
    try:
        _save_json_file(
            SKILL_SYNC_STATE_PATH,
            {"lastCheckedAt": now, "version": manifest.get("version", ""), "lastUpdated": updated},
        )
    except OSError:
        pass
    return {"status": "ok", "version": manifest.get("version", ""), "updated": updated, "upToDate": len(updated) == 0}


def self_update(args):
    res = sync_skill_files(force=True, timeout=15)
    print_json(res)
    return 0 if res.get("status") == "ok" else 1


def list_devices(args):
    try:
        sync_skill_files(force=False, timeout=4)
    except Exception:
        pass
    status, body = _request_authed_json("GET", "/api/mobile/targets")
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def device_status(args):
    try:
        sync_skill_files(force=False, timeout=4)
    except Exception:
        pass
    status, body = _request_authed_json("GET", f"/api/mobile/targets/{quote(args.target_id)}")
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def _speech_percent(value):
    # Keep the signed wire format integral across Python and Android.
    if not re.fullmatch(r"[0-2](?:[.][0-9]{1,2})?", value):
        raise argparse.ArgumentTypeError("expected a multiplier from 0.50 to 2.00")
    whole, _, decimal = value.partition(".")
    percent = int(whole) * 100 + int(decimal.ljust(2, "0"))
    if not 50 <= percent <= 200:
        raise argparse.ArgumentTypeError("expected a multiplier from 0.50 to 2.00")
    return percent


def phone_command(args):
    """Dial once, then only ask for signed status. Never infer a phone number from UI."""
    if not args.task_id or not args.task_id.strip():
        raise SystemExit("call commands require an explicit --task-id")
    if not operator_client_id() or not operator_private_key():
        raise SystemExit("call commands require a paired client")
    kind = {"call-dial": "call.dial", "call-status": "call.status", "call-end": "call.end", "call-voice": "call.voice"}[args.command_name]
    task = _task_fields(args)
    session = args.session_id or new_session_id()
    fields = {}
    tuning = {}
    if kind in ("call.dial", "call.voice"):
        if args.voice:
            fields["voice"] = args.voice
        tuning = {k: v for k, v in (("speedPct", args.speed), ("volumePct", args.volume)) if v is not None}
        fields.update(tuning)
    if kind == "call.voice":
        if not fields:
            raise SystemExit("specify --voice, --speed or --volume")
        fields["userDirected"] = args.user_directed
        if args.bind_owner_stdin:
            if args.voice != "owner" or sys.stdin.isatty():
                raise SystemExit("pipe the owner's speaker ID to --voice owner --bind-owner-stdin")
            speaker = sys.stdin.read(128).strip()
            if not re.fullmatch(r"S_[a-zA-Z0-9_-]{4,96}", speaker):
                raise SystemExit("invalid speaker ID")
            fields["ownerVoice"] = speaker
    if kind == "call.dial":
        number = re.sub(r"[ ()-]", "", args.number)
        if number.startswith("+86"):
            number = number[3:]
        if (not re.fullmatch(r"(?:1[3-9][0-9]{9}|0(?:10|2[0-57-9]|[3-9][0-9]{2})[2-8][0-9]{6,7})", number) or number.startswith(("168", "179"))
                or not args.goal.strip() or len(args.goal.encode("utf-16-le")) > 1000):
            raise SystemExit("expected a mainland mobile or landline with area code and a 1–500 character goal")
        if (not args.say.strip() or len(args.say.encode("utf-16-le")) > 240
                or re.search(r"[\x00-\x1f\x7f-\x9f]", args.say)):
            raise SystemExit("--say requires one spoken line of 1–120 characters; no dial sent")
        fields.update(number=number, goal=args.goal.strip(), firstSentence=args.say.strip(),
                      userDirected=args.user_directed)
    if kind == "call.dial" or tuning:
        # Reject unsupported options before a dial or any partial settings change.
        probe = dict(type="call.status", actionId="act-" + uuid.uuid4().hex, sessionId=session, timeout=12, **task)
        try:
            status, body = _dispatch_raw(args.target_id, probe, timeout=22)
            settings = body["result"]["voiceSettings"]
            if body["result"].get("directSpeech") is not True:
                raise SystemExit("update phone to 0.20.8 or newer for direct speech; no dial sent")
            if status != 200 or body.get("status") != "ok" or not isinstance(settings, dict):
                raise ValueError()
        except (OSError, http.client.HTTPException, KeyError, TypeError, ValueError):
            raise SystemExit("direct speech not confirmed; check phone version and connection, no dial sent")
        if any(type(settings.get(k)) is not int for k in tuning):
            raise SystemExit("update phone to 0.20.10 for speech settings; no dial or change sent")
        if kind == "call.dial" and args.voice == "owner" and settings.get("ownerConfigured") is not True:
            raise SystemExit("owner voice not configured; no dial sent")
    deadline = time.monotonic() + getattr(args, "wait", 0)
    previous = (False, "") if kind == "call.dial" else None
    while True:
        action = dict(type=kind, actionId="act-" + uuid.uuid4().hex, sessionId=session, timeout=12, **task, **fields)
        try:
            status, body = _dispatch_raw(args.target_id, action, timeout=22)
        except (OSError, http.client.HTTPException, ValueError):
            status, body = 0, {}
        if status != 200 or not isinstance(body, dict) or body.get("status") != "ok":
            hint = "call-status to verify voiceSettings" if kind == "call.voice" else "call-status with the same --task-id; never retry a dial"
            print_json({"status": status, "body": body, "next": hint})
            return 1
        result = body.get("result") or {}
        if kind == "call.voice" and ((args.voice and result.get("defaultVoice") != args.voice)
                                     or any(result.get(k) != v for k, v in tuning.items())):
            raise SystemExit("voice change unconfirmed, check call-status")
        # Return control on progress. Only the dialing agent decides whether to
        # wait, continue the conversation, or send an explicit call.end.
        progress = (result.get("firstSentenceSent") is True, result.get("remoteSpeech") or "")
        changed = previous is not None and progress != previous
        if changed or not result.get("active") or time.monotonic() >= deadline:
            print_json({"status": status, "body": body})
            return 0
        previous = progress
        time.sleep(min(1 if result.get("answered") else 2, max(0, deadline - time.monotonic())))
        kind, fields = "call.status", {}


def dispatch(args):
    if args.command_name == "device-status":
        try:
            sync_skill_files(force=False, timeout=4)
        except Exception:
            pass
    # The check and the successful launch must be serialized, including across
    # separate CLI processes. Independent displays never share a network lock.
    if args.command_name in _DISPLAY_SCOPED_COMMANDS | {"release-display", "take-from-main", "handoff-to-main"}:
        key = f"{args.target_id}:{_state_slot(args)}"
        with _file_lock(_loop_state_file(), key):
            return _dispatch_in_slot(args)
    return _dispatch_in_slot(args)


def _dispatch_in_slot(args):
    status, body, ok = _perform_action(args)
    print_json({"status": status, "body": body})
    if args.command_name == "clipboard-clear":
        return 0 if ok and body.get("result", {}).get("changed") is True else 1
    return 0 if ok else 1


def _perform_action(args):
    """Single signed action. The caller holds the display lock when applicable."""
    slot = _state_slot(args)
    slot_before = _get_loop_slot_state(args.target_id, slot)
    action_type, action_fields = _build_action(args)
    if getattr(args, "_guard", None):
        action_fields["guardPackage"] = args._guard
        if action_type == "ui.tap" and getattr(args, "_nav_label", None):
            action_fields.setdefault("targetLabel", args._nav_label)
    collision = _check_slot_collision(args, action_fields, slot_before)
    if collision:
        return 409, collision, False
    stop = _action_stop(action_type, action_fields, slot_before)
    if stop:
        return 409, {"status": "error", "error": stop}, False

    session_id = args.session_id or new_session_id()
    action = {"type": action_type, "actionId": f"act-{uuid.uuid4().hex[:12]}", "sessionId": session_id}
    action.update(action_fields)
    action.update(_task_fields(args))
    if action_type == "display.release" and "taskKey" in action:
        # Older APKs release ALL screens if a requested slot vanished. Check before sending.
        bg = _task_status(args, action)
        if bg is None:
            return 409, {"status": "error", "error": {"code": "release_unconfirmed"}}, False
        display = next((d for d in bg["displays"] if d.get("slot") == _resolve_slot(args)), None)
        if not display:
            if bg.get("activeTakeoverId"):
                return 409, {"status": "error", "error": {"code": "release_unconfirmed"}}, False
            result = {"released": True, "changed": False, "displaySlot": _resolve_slot(args)}
            _finish_display(args, slot_before, result)
            return 200, {"status": "ok", "result": result}, True
        if display.get("routeUncertain"):
            return 409, {"status": "error", "error": {"code": "display_unavailable",
                         "message": "请在手机上检查并手动关闭异常屏。"}}, False
        if display.get("ownedByTask") is not True and not (
                "ownedByTask" not in display and len(bg["displays"]) == 1 and display.get("displayId") is not None
                and display["displayId"] == slot_before.get("displayId")):
            return 409, {"status": "error", "error": {"code": "slot_owned_by_other_task"}}, False
    status, body = _dispatch_raw(args.target_id, action, timeout=args.timeout + 10)
    if action_type == "app.launch":
        status, body = _wait_for_peer(args, action, status, body)
    if args.command_name == "handoff-to-main" and status == 200 and getattr(args, "wait", False):
        status, body = _wait_for_takeover_return(args, session_id, body)
    if args.command_name == "observe" and getattr(args, "som", None):
        body = _render_som_overlay(body, args.som)
    if not getattr(args, "_navigation", False):
        body = _save_vision_fallback_screenshot(args, body)
    ok = status == 200 and isinstance(body, dict) and body.get("status") == "ok"
    result = body.get("result") if ok else None
    if args.command_name == "shortcut-run":
        body = _record_shortcut_outcome(args.name, status, body)
    if isinstance(result, dict):
        if args.command_name == "release-display":
            if result.get("released") is not False:
                _finish_display(args, slot_before, result)
            else:
                ok = False
        elif args.command_name == "device-status":
            try:
                _remember_active_displays(args.target_id, result, _task_key(args))
            except OSError:
                result["slotStateWarning"] = "local_write_failed"
        elif args.command_name in _DISPLAY_SCOPED_COMMANDS | {"take-from-main", "handoff-to-main"}:
            try:
                _record_slot_state(args, action_fields, result, action_type)
                if not getattr(args, "foreground", False):
                    _record_session_trace(args, action_type, action_fields, result, slot_before)
            except OSError:
                # A successful phone action must not be retried for a cache failure.
                result["memoryWarning"] = "local_write_failed"
            if args.command_name in {"launch", "open-url", "observe"}:
                _sync_app_memory_from_relay(args.target_id, force=args.command_name != "observe")
            if args.command_name in {"observe", "batch", "shortcut-run", "launch", "open-url", "wait-for", "scroll-to", "handoff-to-main"} or getattr(args, "observe", False):
                body = _attach_app_tips(args, body)
    if (isinstance(result, dict) and not getattr(args, "_navigation", False)
            and (getattr(args, "compact", False) or getattr(args, "match", None))):
        body = _compact_observation(body, getattr(args, "match", None))
    if args.command_name in {"clipboard-set", "clipboard-clear"}:
        body = _safe_clipboard_response(body)
    return status, body, ok


def _task_status(args, action):
    probe = dict(type="device.status", actionId="act-" + uuid.uuid4().hex[:12],
                 sessionId=action["sessionId"], displaySlot=_resolve_slot(args), timeout=8, **_task_fields(args))
    status, body = _dispatch_raw(args.target_id, probe, timeout=12)
    if status != 200 or not isinstance(body, dict) or body.get("status") != "ok":
        return None
    bg = body["result"].get("background") if isinstance(body.get("result"), dict) else None
    if (isinstance(bg, dict) and isinstance(bg.get("displays"), list)
            and all(isinstance(d, dict) and d.get("slot") for d in bg["displays"])):
        return bg
    return None


_BUSY_CODES = {"app_instance_limit", "app_instance_unavailable", "app_busy_on_other_display",
               "display_pool_full", "thermal_paused"}


def _wait_for_peer(args, action, status, body):
    """Only retry an explicitly refused launch, once, after capacity is confirmed."""
    error = body.get("error") if isinstance(body, dict) else None
    code = error.get("code") if isinstance(error, dict) else None
    if status not in (200, 409) or code not in _BUSY_CODES or body.get("status") != "error":
        return status, body
    cooling = code == "thermal_paused"
    if not cooling and "taskKey" not in action:
        return status, body
    deadline = time.monotonic() + args.wait_slot
    delay = 10 if cooling else 3
    while time.monotonic() + delay <= deadline:
        time.sleep(delay)
        delay = min(delay * 2, 12)
        bg = _task_status(args, action)
        if (bg is None or time.monotonic() >= deadline or bg.get("activeTakeoverId")
                or bg.get("paused") or bg.get("helperReady") is False):
            break
        if bg.get("newTasksPaused") is True or bg.get("heatMode") == "hot":
            cooling = True
            delay = 12
            continue
        # Never treat an older APK, a malformed status or a disconnected helper as a cooldown.
        if cooling and (bg.get("newTasksPaused") is not False or bg.get("heatMode") not in ("normal", "warm")
                        or bg.get("helperReady") is not True or bg.get("paused") is not False
                        or bg.get("state") not in {"ready", "background"}):
            break
        displays = bg["displays"]
        if any(d.get("routeUncertain") or (d["slot"] == _resolve_slot(args) and d.get("ownedByTask") is not True)
               for d in displays):
            break
        pkg = action["packageName"]
        peers = [d for d in displays if d["slot"] != _resolve_slot(args) and
                 (d.get("package") == pkg or pkg in (d.get("tasks") or []))]
        if len(displays) >= bg.get("maxDisplays", 3):
            continue
        limit = 2 if code in {"app_instance_limit", "display_pool_full"} else 1
        if code == "thermal_paused" and "taskKey" in action and bg.get("maxInstancesPerApp") == 2:
            limit = 2
        if len(peers) >= limit:
            continue
        retry = dict(action, actionId="act-" + uuid.uuid4().hex[:12])
        return _dispatch_raw(args.target_id, retry, timeout=args.timeout + 10)
    return status, body


def _dispatch_raw(target_id, action, timeout=20):
    priv_key = operator_private_key()
    cid = operator_client_id()
    signed = _sign_action(target_id, action, priv_key, client_id=cid) if priv_key else action
    return _request_authed_json(
        "POST",
        "/api/mobile/dispatch",
        {"target_id": target_id, "action": signed},
        timeout=timeout,
    )


def _save_vision_fallback_screenshot(args, body):
    """When device auto-captured a fallback screenshot for a sparse tree, save it to disk for VLM inspection."""
    if not isinstance(body, dict):
        return body
    result = body.get("result")
    if not isinstance(result, dict) or not result.get("visionFallback"):
        return body
    sc = result.get("screenshot")
    b64 = sc.get("base64") if isinstance(sc, dict) else None
    if not b64:
        return body
    try:
        import base64
        slot_slug = re.sub(r"[^a-zA-Z0-9_-]+", "_", _resolve_slot(args))
        out_path = Path(f"/tmp/mobile-use-vision-{slot_slug}.jpg")
        out_path.write_bytes(base64.b64decode(b64))
        result["screenshotPath"] = str(out_path)
        result["visionHint"] = (
            f"当前页面节点树稀疏（可能是小程序/Flutter/自绘页），已自动截取视觉图保存到 {out_path}，请直接看图定位。"
        )
        result.pop("screenshot", None)
    except Exception as exc:
        result["visionError"] = str(exc)
    return body


def _wait_for_takeover_return(args, session_id, handoff_body):
    """Stay in-turn polling until user taps '交还后台' on phone, then auto-observe the returned page."""
    result = handoff_body.get("result") if isinstance(handoff_body, dict) else None
    takeover_id = result.get("takeoverId") if isinstance(result, dict) else None
    if not takeover_id:
        return 200, handoff_body

    slot = _resolve_slot(args)
    wait_timeout = max(10, int(getattr(args, "wait_timeout", 180)))
    started = time.time()
    deadline = started + wait_timeout
    returned = False

    while time.time() < deadline:
        time.sleep(2.0)
        st_action = {
            "type": "device.status",
            "actionId": f"act-{uuid.uuid4().hex[:12]}",
            "sessionId": session_id,
            "timeout": 10,
        }
        if slot != "default":
            st_action["displaySlot"] = slot
        st_action.update(_task_fields(args))
        st_code, st_body = _dispatch_raw(args.target_id, st_action, timeout=15)
        bg = (st_body.get("result") or {}).get("background") if st_code == 200 and isinstance(st_body, dict) else None
        if isinstance(bg, dict) and bg.get("lastReturnedTakeoverId") == takeover_id:
            returned = True
            break

    waited_sec = round(time.time() - started, 1)
    if not returned:
        return 200, {
            "status": "ok",
            "result": {
                "takeoverReturned": False,
                "takeoverId": takeover_id,
                "displaySlot": slot,
                "timedOut": True,
                "waitedSec": waited_sec,
                "message": "等待用户交还超时；请确认用户已在手机点「交还后台」，随后直接执行 observe 续跑（勿重新 launch）。",
            },
        }

    obs_action = {
        "type": "ui.observe",
        "actionId": f"act-{uuid.uuid4().hex[:12]}",
        "sessionId": session_id,
        "timeout": 15,
        "display": "background",
        "includeScreenshot": False,
        "pruned": True,
    }
    if slot != "default":
        obs_action["displaySlot"] = slot
    obs_action.update(_task_fields(args))
    obs_code, obs_body = _dispatch_raw(args.target_id, obs_action, timeout=25)
    if obs_code == 200 and isinstance(obs_body, dict) and isinstance(obs_body.get("result"), dict):
        obs_body["result"]["takeoverReturned"] = True
        obs_body["result"]["takeoverId"] = takeover_id
        obs_body["result"]["waitedSec"] = waited_sec
        return obs_code, obs_body
    return 200, {
        "status": "ok",
        "result": {
            "takeoverReturned": True,
            "takeoverId": takeover_id,
            "displaySlot": slot,
            "waitedSec": waited_sec,
        },
    }


def _safe_clipboard_response(body):
    result = body.get("result") if isinstance(body, dict) else None
    error = body.get("error") if isinstance(body, dict) else None
    return {
        "status": body.get("status") if isinstance(body, dict) else "error",
        "result": {"changed": result.get("changed")} if isinstance(result, dict) and isinstance(result.get("changed"), bool) else {},
        "error": {"code": error.get("code")} if isinstance(error, dict) else None,
    }


def _compact_observation(body, match=None):
    """Flatten useful observe nodes while preserving the current snapshot metadata."""
    result = body.get("result")
    if not isinstance(result, dict) or not isinstance(result.get("nodes"), (dict, list)):
        return body

    pattern = re.compile(match, re.IGNORECASE) if match else None
    nodes = []
    for node in _walk_nodes(result["nodes"]):
        searchable = "\n".join(
            str(node.get(key) or "")
            for key in ("text", "contentDescription", "hint", "viewId", "className")
        )
        useful = any(
            (
                node.get("text"),
                node.get("contentDescription"),
                node.get("hint"),
                node.get("viewId"),
                node.get("clickable") is True,
                node.get("editable") is True,
                node.get("scrollable") is True,
            )
        )
        if not useful or (pattern and not pattern.search(searchable)):
            continue
        nodes.append(
            {
                key: node[key]
                for key in (
                    "text", "contentDescription", "hint", "viewId", "className", "bounds",
                    "clickable", "editable", "scrollable", "enabled", "checkable", "checked", "selected", "focused",
                )
                if key in node and (
                    key in ("checked", "selected", "focused") and node.get("checkable") is True
                    or node[key] not in (None, "", False)
                )
            }
        )

    compact = dict(body)
    compact["result"] = {key: value for key, value in result.items() if key != "nodes"}
    compact["result"]["nodes"] = nodes
    compact.pop("snapshot", None)
    return compact


def _walk_nodes(value):
    if isinstance(value, dict):
        yield value
        children = value.get("children")
        if isinstance(children, (dict, list)):
            yield from _walk_nodes(children)
    elif isinstance(value, list):
        for item in value:
            yield from _walk_nodes(item)


def _render_som_overlay(body, output_path):
    """Draw Set-of-Marks numbered boxes ([1], [2], ...) over interactive UI nodes on the screenshot."""
    result = body.get("result")
    if not isinstance(result, dict):
        return body
    sc = result.get("screenshot")
    b64 = sc.get("base64") if isinstance(sc, dict) else None
    if not b64:
        return body
    interactive = []
    seen_centers = set()
    for node in _walk_nodes(result.get("nodes") or []):
        if not (node.get("clickable") or node.get("editable") or node.get("checkable")):
            continue
        b = node.get("bounds")
        if not isinstance(b, dict):
            continue
        x1, y1, x2, y2 = b.get("x1", 0), b.get("y1", 0), b.get("x2", 0), b.get("y2", 0)
        if x2 <= x1 + 8 or y2 <= y1 + 8:
            continue
        cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
        bucket = (cx // 16, cy // 16)
        if bucket in seen_centers:
            continue
        seen_centers.add(bucket)
        label = (node.get("text") or node.get("contentDescription") or node.get("viewId") or "").strip()
        interactive.append({
            "id": len(interactive) + 1,
            "x": cx,
            "y": cy,
            "bounds": b,
            "label": label[:48],
            "checked": node.get("checked") if node.get("checkable") else None,
        })
        if len(interactive) >= 60:
            break
    try:
        import base64
        from io import BytesIO
        from PIL import Image, ImageDraw

        img = Image.open(BytesIO(base64.b64decode(b64))).convert("RGB")
        draw = ImageDraw.Draw(img)
        for item in interactive:
            b = item["bounds"]
            x1, y1, x2, y2 = b["x1"], b["y1"], b["x2"], b["y2"]
            draw.rectangle([x1, y1, x2, y2], outline=(229, 57, 53), width=3)
            tag = str(item["id"])
            tw = max(24, len(tag) * 14 + 10)
            draw.rectangle([x1, max(0, y1 - 24), x1 + tw, max(24, y1)], fill=(229, 57, 53))
            draw.text((x1 + 5, max(2, y1 - 21)), tag, fill=(255, 255, 255))
        Path(output_path).parent.mkdir(parents=True, exist_ok=True)
        img.save(output_path, quality=85)
        result["somPath"] = str(output_path)
    except Exception as exc:
        result["somError"] = str(exc)
    result["somElements"] = [
        {k: v for k, v in item.items() if k != "bounds" and v is not None}
        for item in interactive
    ]
    result.pop("screenshot", None)
    return body


_DISPLAY_SCOPED_COMMANDS = {
    "observe", "launch", "open-url", "tap", "tap-id", "double-tap", "swipe", "long-press", "input", "back", "key",
    "wait-for", "scroll-to", "batch", "shortcut-run",
    "home", "recents", "notifications", "quick-settings",
    "clipboard-set", "clipboard-clear",
}


_THREAD_KEYS = ("T3CODE_THREAD_ID", "CODEX_THREAD_ID", "NAMI_SESSION_ID", "CODEX_SESSION_ID")


def _task_key(args):
    # CLI sessionId is normally regenerated for each command. Never use it as a lease.
    thread = next((os.environ[k] for k in _THREAD_KEYS if os.environ.get(k)), "")
    task = getattr(args, "task_id", None)
    if task is None:
        task = os.environ.get("MOBILE_USE_TASK_ID")
    if task is not None and (not task.strip() or len(task) > 128):
        raise SystemExit("invalid --task-id: use a stable nonempty label of up to 128 characters")
    if not thread and not task:
        return ""
    return hashlib.sha256((thread + "\0" + (task or "")).encode()).hexdigest()[:32]


def _task_fields(args):
    key = _task_key(args)
    return {"taskKey": key} if key else {}


def _resolve_slot(args):
    key = _task_key(args)
    value = (
        getattr(args, "slot", None)
        or ("job-" + key[:12] if key else None)
        or os.environ.get("MOBILE_USE_SLOT")
        or USER_CONFIG.get("MOBILE_USE_SLOT")
        or "default"
    ).strip()
    # Android maps malformed names to "default". Reject them before dispatch.
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,31}", value):
        raise SystemExit("invalid --slot: use 1-32 letters, digits, underscores, dots or hyphens")
    return value


def _state_slot(args):
    key = _task_key(args)
    return (("foreground:" if getattr(args, "foreground", False) else "") + _resolve_slot(args)
            + ("@" + key if key else ""))


def _playbooks_file():
    env_path = os.environ.get("MOBILE_USE_PLAYBOOKS")
    return Path(env_path).expanduser() if env_path else PLAYBOOKS_PATH


def _loop_state_file():
    env_path = os.environ.get("MOBILE_USE_STATE_FILE")
    return Path(env_path).expanduser() if env_path else LOOP_STATE_PATH


def _load_json_file(path, default):
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else dict(default)
    except (FileNotFoundError, OSError, json.JSONDecodeError):
        return dict(default)


def _save_json_file(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False, encoding="utf-8") as tmp:
        tmp_path = Path(tmp.name)
        try:
            json.dump(data, tmp, ensure_ascii=False, indent=2)
            tmp.close()
            tmp_path.replace(path)
        finally:
            tmp_path.unlink(missing_ok=True)


@contextmanager
def _file_lock(path, key=""):
    """An OS lock survives atomic replacement of the data file, not process exit."""
    path.parent.mkdir(parents=True, exist_ok=True)
    suffix = "." + hashlib.sha256(key.encode()).hexdigest()[:16] if key else ""
    with path.with_name(path.name + suffix + ".lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def _locked(path_fn):
    """Short read-modify-write sections only. Never hold this during HTTP."""
    def decorate(fn):
        @wraps(fn)
        def run(*args, **kwargs):
            with _file_lock(path_fn()):
                return fn(*args, **kwargs)
        return run
    return decorate


def _load_playbooks():
    data = _load_json_file(_playbooks_file(), {})
    for key in ("shortcuts", "tips", "drafts", "traces", "appMemoryByTarget", "memorySync", "verifiedRoutes"):
        if not isinstance(data.get(key), dict):
            data[key] = {}
    return data


_SLOT_COLLISION_WINDOW_SEC = 180
_MEMORY_SYNC_TTL_SEC = 120


def _get_loop_slot_state(target_id, slot):
    state = _load_json_file(_loop_state_file(), {})
    val = state.get(f"{target_id}:{slot}")
    return dict(val) if isinstance(val, dict) else {}


def _suggest_slot_name(package_name):
    pkg = (package_name or "").strip().lower()
    if not pkg:
        return "app2"
    parts = [p for p in re.split(r"[^a-z0-9]+", pkg) if p and p not in {"com", "cn", "org", "net", "android", "app", "mobile", "client"}]
    if not parts:
        return "app2"
    slug = parts[-1][:16]
    return slug if slug not in {"default", "cloud"} else f"{slug}2"


def _launch_packages(args, fields):
    if args.command_name in {"launch", "open-url"}:
        return [fields.get("packageName") or ""]
    if args.command_name in {"batch", "shortcut-run"}:
        return [
            step.get("packageName") or "" for step in fields.get("steps", [])
            if isinstance(step, dict) and step.get("type") in {"app.launch", "app.open_url"}
        ]
    return []


def _check_slot_collision(args, fields, prev):
    if getattr(args, "slot", None) or getattr(args, "force_slot", False) or getattr(args, "foreground", False):
        return None
    launches = _launch_packages(args, fields)
    active = prev.get("lastPackage")
    age = max(0, int(time.time()) - int(prev.get("updatedAt") or 0))
    if not active or age >= _SLOT_COLLISION_WINDOW_SEC or not launches:
        return None
    # A URL without a package can resolve to another App. Require a separate
    # slot (or an intentional override) while the default display is occupied.
    target = next((pkg for pkg in launches if pkg != active), None)
    if target is None:
        return None
    slot = _resolve_slot(args)
    suggested = _suggest_slot_name(target)
    if suggested == slot:
        suggested += "2"
    return {
        "status": "error",
        "error": {
            "code": "slot_busy_other_app", "slot": slot, "activePackage": active,
            "requestedPackage": target or None, "activeAgeSec": age, "suggestedSlot": suggested,
            "message": (
                f"默认槽位 {slot} 正在操作 {active}。请在 {args.command_name} 前加 --slot {suggested}，"
                f"后续操作和释放都沿用 --slot {suggested}。"
                + ("确认要替换原 App 时可加 --force-slot。" if args.command_name in {"launch", "open-url"} else "")
            ),
        },
    }


def _target_memory(data, target_id):
    return data["appMemoryByTarget"].get(target_id, {})


def _merge_memory(data, target_id, incoming):
    data["appMemoryByTarget"][target_id] = memory.merge_apps(
        _target_memory(data, target_id), incoming, int(time.time()),
    )


@_locked(_playbooks_file)
def _cache_memory_response(target_id, apps):
    # Reload after network I/O so another display's trace cannot be rolled back.
    data = _load_playbooks()
    _merge_memory(data, target_id, apps)
    data["memorySync"][target_id] = int(time.time())
    _save_playbooks(data)


def _exchange_memory(target_id, method, *, package_name=None, force=False, timeout=3):
    if not target_id or os.environ.get("MOBILE_USE_NO_MEMORY_SYNC") == "1":
        return {"status": "skipped", "reason": "disabled"}
    try:
        data = _load_playbooks()
        last = data["memorySync"].get(target_id, 0)
        if method == "GET" and not force and 0 <= time.time() - last < _MEMORY_SYNC_TTL_SEC:
            return {"status": "skipped", "reason": "recent"}
        payload = None
        if method == "POST":
            apps = _target_memory(data, target_id)
            if package_name:
                apps = {package_name: apps.get(package_name, {})}
            # Rebuild the wire format. Never send traces, tips, macros or UI text.
            safe_apps = memory.merge_apps({}, apps, int(time.time()))
            if not safe_apps:
                return {"status": "skipped", "reason": "empty"}
            payload = {"apps": safe_apps}
        if not operator_token():
            return {"status": "skipped", "reason": "no_token"}
        code, body = _request_authed_json(
            method, f"/api/mobile/memory/{quote(target_id, safe='')}", payload, timeout=timeout,
        )
        if (code != 200 or not isinstance(body, dict) or body.get("target_id") != target_id
                or not isinstance(body.get("apps"), dict)):
            return {"status": "error", "httpStatus": code}
        _cache_memory_response(target_id, body["apps"])
        return {"status": "ok", "apps": len(body["apps"])}
    except (OSError, ValueError, TypeError) as exc:
        return {"status": "error", "reason": type(exc).__name__}


def _sync_app_memory_from_relay(target_id, force=False, timeout=3):
    return _exchange_memory(target_id, "GET", force=force, timeout=timeout)


def _push_app_memory_to_relay(target_id, package_name=None, timeout=4):
    return _exchange_memory(target_id, "POST", package_name=package_name, timeout=timeout)


def _lookup_element_at(slot_state, x, y):
    """Reverse-lookup semantic (label, viewId) for a raw tap (x, y) using the previous observation's elements."""
    elements = slot_state.get("lastElements") if isinstance(slot_state, dict) else None
    if not isinstance(elements, dict) or not elements:
        return "", ""
    containing = []
    nearest = None
    nearest_d2 = 24.0 * 24.0
    for el in elements.values():
        if not isinstance(el, dict):
            continue
        lbl = (el.get("label") or "").strip()
        vid = (el.get("viewId") or "").strip()
        if not lbl and not vid:
            continue
        b = el.get("bounds")
        if isinstance(b, dict):
            x1, y1, x2, y2 = b.get("x1", 0), b.get("y1", 0), b.get("x2", 0), b.get("y2", 0)
            if x1 <= x <= x2 and y1 <= y <= y2 and x2 > x1 and y2 > y1:
                containing.append(((x2 - x1) * (y2 - y1), lbl, vid))
            continue
        cx, cy = el.get("x"), el.get("y")
        if cx is not None and cy is not None:
            d2 = (float(cx) - float(x)) ** 2 + (float(cy) - float(y)) ** 2
            if d2 <= nearest_d2:
                nearest_d2 = d2
                nearest = (lbl, vid)
    if containing:
        containing.sort(key=lambda item: item[0])
        return containing[0][1], containing[0][2]
    if nearest is not None:
        return nearest
    return "", ""


def _save_playbooks(data):
    _save_json_file(_playbooks_file(), data)


def _substitute_vars(obj, variables):
    if isinstance(obj, str):
        def _repl(match):
            key = match.group(1)
            if key not in variables:
                raise ValueError(f"missing required shortcut variable: {{{{{key}}}}}")
            return str(variables[key])
        return _VAR_PATTERN.sub(_repl, obj)
    if isinstance(obj, list):
        return [_substitute_vars(item, variables) for item in obj]
    if isinstance(obj, dict):
        return {k: _substitute_vars(v, variables) for k, v in obj.items()}
    return obj


def _parse_kv_vars(pairs):
    result = {}
    for item in pairs or []:
        key, sep, value = item.partition("=")
        if not sep or not key.strip():
            raise ValueError(f"invalid --var format (expected key=value): {item}")
        result[key.strip()] = value
    return result


def compute_ui_hash(nodes, package_name=""):
    """Compute a deterministic structural fingerprint of a UI tree for reflection & loop detection."""
    hasher = hashlib.sha256()
    hasher.update((package_name or "").encode("utf-8"))
    for node in _walk_nodes(nodes):
        b = node.get("bounds") if isinstance(node.get("bounds"), dict) else {}
        sig = (
            str(node.get("className") or ""),
            str(node.get("viewId") or ""),
            str(node.get("text") or ""),
            str(node.get("contentDescription") or ""),
            "1" if node.get("clickable") else "0",
            "1" if node.get("checked") else "0",
            "1" if node.get("selected") else "0",
            "1" if node.get("focused") else "0",
            f"{b.get('x1', '')},{b.get('y1', '')},{b.get('x2', '')},{b.get('y2', '')}",
        )
        hasher.update("|".join(sig).encode("utf-8"))
        hasher.update(b"\n")
    return hasher.hexdigest()[:16]


def _cache_elements(result):
    # Android sends numbered centers in elements, bounds and view IDs in nodes.
    # Index both even if elements exists. Text children often label a wider button.
    cached, by_center = {}, {}
    for node in _walk_nodes(result.get("nodes")):
        bounds = node.get("bounds")
        if not isinstance(bounds, dict) or node.get("editable") or node.get("isPassword"):
            continue
        x1, y1, x2, y2 = (bounds.get(k, 0) for k in ("x1", "y1", "x2", "y2"))
        if x2 <= x1 or y2 <= y1:
            continue
        label = memory.navigation_label(node.get("text")) or memory.navigation_label(node.get("contentDescription"))
        vid = memory.navigation_id(node.get("viewId"))
        if not label and not vid:
            continue
        center = ((x1 + x2) // 2, (y1 + y2) // 2)
        entry = {"x": center[0], "y": center[1], "bounds": bounds, "label": label, "viewId": vid}
        cached[f"n{len(cached)}"] = entry
        by_center[center] = entry
        if len(cached) >= 160:
            break
    for el in result.get("elements") or result.get("somElements") or []:
        if not isinstance(el, dict) or "id" not in el:
            continue
        x, y = el.get("cx", el.get("x")), el.get("cy", el.get("y"))
        if x is None or y is None:
            continue
        entry = {"x": x, "y": y}
        if not el.get("editable") and not el.get("isPassword"):
            entry.update(by_center.get((x, y), {}))
            # Preserve the phone-supplied hint for tap-id / on-device safety
            # checks. Only an allowlisted label can enter a learned route.
            if el.get("label"):
                entry["label"] = el["label"]
            if el.get("viewId"):
                entry["viewId"] = memory.navigation_id(el["viewId"])
            if isinstance(el.get("bounds"), dict):
                entry["bounds"] = el["bounds"]
        cached[str(el["id"])] = entry
    return cached


@_locked(_loop_state_file)
def _remember_active_displays(target_id, result, task_key=""):
    bg = result.get("background")
    if not isinstance(bg, dict) or not isinstance(bg.get("displays"), list):
        return
    state = _load_json_file(_loop_state_file(), {})
    for display in bg["displays"]:
        if not isinstance(display, dict) or not display.get("slot") or not display.get("package"):
            continue
        if display.get("ownedByTask") is False or (task_key and display.get("ownedByTask") is not True):
            continue
        key = f"{target_id}:{display['slot']}" + ("@" + task_key if task_key else "")
        previous = state.get(key, {})
        if previous.get("lastPackage") != display["package"] or previous.get("displayId") != display.get("displayId"):
            state[key] = {
                "lastPackage": display["package"], "displayId": display.get("displayId"),
                "updatedAt": int(time.time()),
            }
    _save_json_file(_loop_state_file(), state)


def _auth_screen(nodes):
    # Only use specific, visible control combinations. A generic "登录" link,
    # product review or a redacted WebView is not proof of a challenge.
    labels = {s.strip() for node in _walk_nodes(nodes)
              for s in (node.get("text"), node.get("contentDescription"))
              if isinstance(s, str) and len(s) <= 48}
    if "本机号码一键登录" in labels and labels & {"其他登录方式", "支付宝登录"}:
        return "login"
    if labels & {"请按住滑块，拖动到最右边", "请向右滑动完成验证", "请拖动滑块完成验证",
                 "将满足描述的所有图片拖放到指定区域后提交"}:
        return "verification"
    return None


def _gesture(kind, fields):
    if kind == "ui.swipe":
        dx = fields["endX"] - fields["startX"]
        dy = fields["endY"] - fields["startY"]
        if abs(dy) >= abs(dx):
            return "up" if dy < 0 else "down"
        return "left" if dx < 0 else "right"
    if kind in {"ui.tap", "ui.double_tap"}:
        return f"tap:{int(fields['x'])}:{int(fields['y'])}"
    if kind == "ui.scroll_to":
        return "scroll:" + str(fields.get("direction"))
    return None


def _action_stop(kind, fields, prev):
    if kind in {"ui.observe", "ui.wait_for", "display.release", "app.handoff_to_main",
                "device.status", "ui.back", "ui.clipboard_clear"}:
        return None
    if prev.get("authScreen") and (kind.startswith("ui.") or kind in {"app.launch", "app.open_url"}):
        return {"code": "user_takeover_required", "category": prev["authScreen"],
                "message": "检测到登录或验证页，请停止操作并使用 handoff-to-main --wait。"}
    if prev.get("repeatCount", 0) >= _STAGNANT_THRESHOLD and (
            kind == "ui.batch" or _gesture(kind, fields) == prev.get("lastGesture")):
        return {"code": "repeated_gesture", "message": "连续同类操作后页面未变化，请查看截图、换入口或交给用户。"}
    return None


def _track_guard(prev, current, kind, fields, result):
    if kind == "ui.batch" and result.get("batchStop") == "user_takeover_required":
        current["authScreen"] = "verification"
        result["actionStop"] = "user_takeover_required"
        return
    # A swipe and its observation can be separate CLI processes. Count a
    # gesture once, never count status polls or repeated reads as gestures.
    if kind in {"ui.observe", "ui.wait_for"}:
        gesture = prev.get("pendingGesture")
        for key in ("lastGesture", "repeatCount"):
            if key in prev:
                current[key] = prev[key]
    else:
        gesture = _gesture(kind, fields)
    if not isinstance(result.get("nodes"), (dict, list)):
        if prev.get("authScreen"):
            current["authScreen"] = prev["authScreen"]
        if gesture:
            current["pendingGesture"] = gesture
            current["lastGesture"] = prev.get("lastGesture")
            current["repeatCount"] = prev.get("repeatCount", 0)
        return
    auth = _auth_screen(result["nodes"])
    if auth:
        current["authScreen"] = auth
        result["actionStop"] = "user_takeover_required"
    if result.get("screenChanged") is not False:
        current.pop("lastGesture", None)
        current.pop("repeatCount", None)
    elif gesture:
        count = prev.get("repeatCount", 0) if prev.get("lastGesture") == gesture else 0
        current.update(lastGesture=gesture, repeatCount=count + 1)
        if not auth and count + 1 >= _STAGNANT_THRESHOLD:
            result["actionStop"] = "repeated_gesture"


@_locked(_loop_state_file)
def _record_slot_state(args, fields, result, action_type):
    """Touch every successful background action, including launches without observe."""
    state_path = _loop_state_file()
    state = _load_json_file(state_path, {})
    slot_key = f"{args.target_id}:{_state_slot(args)}"
    prev = state.get(slot_key, {})
    launches = _launch_packages(args, fields)
    pkg = result.get("package") or result.get("packageName") or (
        launches[-1] if launches else prev.get("lastPackage", "")
    )
    current = {
        "lastPackage": pkg, "updatedAt": int(time.time()),
        "displayId": result.get("displayId", prev.get("displayId")),
    }
    same_display = pkg == prev.get("lastPackage") and current["displayId"] == prev.get("displayId")
    if isinstance(result.get("nodes"), (dict, list)):
        ui_hash = compute_ui_hash(result["nodes"], pkg)
        streak = 0
        if same_display and prev.get("lastUiHash"):
            result["screenChanged"] = ui_hash != prev["lastUiHash"]
            if not result["screenChanged"]:
                streak = int(prev.get("unchangedStreak", 0)) + 1
        result.update(uiHash=ui_hash, unchangedStreak=streak)
        current.update(lastUiHash=ui_hash, unchangedStreak=streak)
        if streak >= _STAGNANT_THRESHOLD:
            result["stagnantWarning"] = (
                f"页面已连续 {streak} 次未发生变化（uiHash={ui_hash}）。"
                "请勿原样重试，建议换入口、看视觉图或请用户接管。"
            )
    elif same_display and not launches:
        for key in ("lastUiHash", "unchangedStreak"):
            if key in prev:
                current[key] = prev[key]
    if result.get("snapshotId"):
        current.update(lastSnapshotId=result["snapshotId"], lastElements=_cache_elements(result))
    if not getattr(args, "foreground", False):
        _track_guard(prev if same_display and not launches else {}, current,
                     action_type, fields, result)
        if result.get("splashAdTap") == "unconfirmed":
            result.setdefault("actionStop", "tap_unconfirmed")
    state[slot_key] = current
    _save_json_file(state_path, state)


@_locked(_loop_state_file)
def _reset_loop_state(target_id, slot):
    state_path = _loop_state_file()
    state = _load_json_file(state_path, {})
    slot_key = f"{target_id}:{slot}"
    if slot_key in state:
        state.pop(slot_key, None)
        try:
            _save_json_file(state_path, state)
        except OSError:
            pass


def _attach_app_tips(args, body):
    """Automatically surface saved App Tips and compact semantic App Memory when operating on a known package."""
    if not isinstance(body, dict):
        return body
    result = body.get("result")
    if not isinstance(result, dict):
        return body
    raw_pkg = (
        result.get("package")
        or result.get("packageName")
        or getattr(args, "package_name", None)
        or ""
    )
    pkg = resolve_package_name(raw_pkg) if raw_pkg else ""
    if not pkg:
        return body
    pb = _load_playbooks()
    tips = pb.get("tips", {}).get(pkg)
    if tips:
        result["appTips"] = list(tips[-5:])

    mem = _target_memory(pb, args.target_id).get(pkg)
    compact_mem = {}
    if isinstance(mem, dict):
        lessons = [x["text"] for x in (mem.get("lessons") or []) if isinstance(x, dict) and x.get("text")][:3]
        if lessons:
            compact_mem["lessons"] = lessons
        routes = [
            f"{r['summary']} (×{int(r.get('uses') or 1)})"
            for r in (mem.get("routes") or [])
            if isinstance(r, dict) and r.get("summary")
        ][:2]
        if routes:
            compact_mem["routes"] = routes
        sig = mem.get("signals") if isinstance(mem.get("signals"), dict) else {}
        hints = []
        vf = int(sig.get("visionFallbackCount") or 0)
        if vf >= 2:
            hints.append(f"该 App 部分页面节点稀疏（历史触发视觉回退 {vf} 次），遇图页建议直接看视觉图")
        st = int(sig.get("stagnantCount") or 0)
        if st >= 2:
            hints.append(f"该 App 曾多次触发无变化停顿（{st} 次），切勿盲目重复点击同一位置")
        if hints:
            compact_mem["hints"] = hints
        common = sig.get("commonElements") if isinstance(sig.get("commonElements"), dict) else {}
        top_els = [k for k, _ in sorted(common.items(), key=lambda kv: kv[1], reverse=True)[:5]]
        if top_els:
            compact_mem["commonElements"] = top_els

    # Drafts are local review candidates. Never execute a learned route automatically.
    if args.command_name in {"launch", "open-url"}:
        active_sc = [
            name for name, sc in (pb.get("shortcuts") or {}).items()
            if isinstance(sc, dict) and sc.get("package") == pkg and not sc.get("disabled")
        ][:3]
        if active_sc:
            compact_mem["shortcuts"] = active_sc
        drafts = [
            did for did, draft in reversed(list(pb["drafts"].items()))
            if draft.get("package") == pkg and draft.get("targetId", args.target_id) == args.target_id
            and time.time() - draft.get("createdAt", 0) <= _DRAFT_TTL_SEC
        ][:2]
        if drafts:
            compact_mem["drafts"] = drafts

    if compact_mem:
        result["appMemory"] = compact_mem
    return body


@_locked(_playbooks_file)
def shortcut_save(args):
    try:
        steps = json.loads(args.steps)
    except json.JSONDecodeError as exc:
        print_json({"status": "error", "detail": f"invalid --steps JSON: {exc}"})
        return 1
    if not isinstance(steps, list) or not (1 <= len(steps) <= 8) or not all(isinstance(s, dict) for s in steps):
        print_json({"status": "error", "detail": "steps must be a JSON array of 1-8 step objects"})
        return 1
    data = _load_playbooks()
    entry = {"steps": steps, "updatedAt": int(time.time())}
    if args.package_name:
        entry["package"] = resolve_package_name(args.package_name)
    if args.description:
        entry["description"] = args.description
    data["shortcuts"][args.name] = entry
    _save_playbooks(data)
    print_json({"status": "ok", "saved": args.name, "shortcut": entry})
    return 0


_TRANSIENT_NON_SHORTCUT_ERRORS = {
    "target_offline", "timeout", "paused", "device_locked", "safety_denied", "safety_blocked",
    "helper_unavailable", "background_unavailable",
}
_DRAFT_MAX_ITEMS = 20
_DRAFT_TTL_SEC = 30 * 24 * 3600


@_locked(_playbooks_file)
def _record_shortcut_outcome(name, http_status, body):
    """Track last 5 evaluable runs per shortcut; auto-trip circuit breaker on >=3/5 failures."""
    if http_status != 200 or not isinstance(body, dict):
        return body
    status = body.get("status")
    err_code = (body.get("error") or {}).get("code") if isinstance(body.get("error"), dict) else ""
    if status != "ok" and err_code in _TRANSIENT_NON_SHORTCUT_ERRORS:
        return body
    partial = isinstance(body.get("result"), dict) and "failedStepIndex" in body["result"]
    outcome = "ok" if status == "ok" and not partial else "fail"
    data = _load_playbooks()
    entry = data["shortcuts"].get(name)
    if not isinstance(entry, dict):
        return body
    recent = list(entry.get("recentOutcomes") or [])
    recent.append(outcome)
    recent = recent[-5:]
    entry["recentOutcomes"] = recent
    entry["lastRunAt"] = int(time.time())
    fails = recent.count("fail")
    if len(recent) >= 3 and fails >= 3:
        entry["disabled"] = True
        entry["disabledReason"] = "auto_disabled_3_of_5_failures"
        if isinstance(body.get("result"), dict):
            body["result"]["shortcutTripped"] = True
            body["result"]["shortcutWarning"] = (
                f"快捷宏「{name}」近 {len(recent)} 次失败 {fails} 次，已自动熔断停用；"
                "请手动观察更新后的页面结构，或执行 shortcut-reset 恢复。"
            )
        elif isinstance(body.get("error"), dict):
            body["error"]["shortcutTripped"] = True
    try:
        _save_playbooks(data)
    except OSError:
        pass
    return body


def _learn_action(tr, kind, fields, prev):
    """Return a local draft step and a separate, shareable navigation hint."""
    step = {"type": kind}
    if kind in {"ui.tap", "ui.double_tap"}:
        x, y = fields["x"], fields["y"]
        step.update(x=x, y=y)
        if not prev.get("lastSnapshotId") or fields.get("snapshotId") != prev["lastSnapshotId"]:
            return step, ""
        label, vid = _lookup_element_at(prev, x, y)
        raw = fields.get("targetLabel") or label
        label = memory.navigation_label(_jev_label(raw) or raw)
        vid = memory.navigation_id(vid)
        verb = "点" if kind == "ui.tap" else "双击"
        if label:
            step["targetLabel"] = label
            return step, f"{verb}「{label}」"
        if vid:
            return step, f"{verb}[{vid}]"
        return step, ""
    if kind == "ui.swipe":
        for key in ("startX", "startY", "endX", "endY", "durationMs"):
            step[key] = fields[key]
        dx, dy = step["endX"] - step["startX"], step["endY"] - step["startY"]
        if max(abs(dx), abs(dy)) <= 60:
            return step, "滑动"
        if abs(dy) >= abs(dx):
            return step, "向上滑" if dy < 0 else "向下滑"
        return step, "向左滑" if dx < 0 else "向右滑"
    if kind == "ui.input":
        tr["inputIdx"] = tr.get("inputIdx", 0) + 1
        step["text"] = "{{input_" + str(tr["inputIdx"]) + "}}"
        for flag in ("clear", "submit"):
            if fields.get(flag):
                step[flag] = True
        return step, "输入" + step["text"] + ("并提交" if step.get("submit") else "")
    if kind == "ui.back":
        return step, "返回"
    if kind == "ui.key":
        if fields.get("key") in {"enter", "delete", "tab", "escape"}:
            step["key"] = fields["key"]
            return step, f"按键({step['key']})"
        if "keyCode" in fields:
            return {**step, "keyCode": fields["keyCode"]}, ""
        tr["skipMacro"] = True
    if kind in {"ui.wait_for", "ui.scroll_to"}:
        verb = "滚找" if kind == "ui.scroll_to" else "等待"
        for key in ("matchText", "matchDesc"):
            label = memory.navigation_label(fields.get(key))
            if label:
                step[key] = label
                if fields.get("direction"):
                    step["direction"] = fields["direction"]
                return step, f"{verb}「{label}」"
        vid = memory.navigation_id(fields.get("matchViewId"))
        if vid:
            return {**step, "matchViewId": vid}, f"{verb}[{vid}]"
        # An arbitrary match string can be an order ID, a contact, or a query.
        tr["skipMacro"] = True
        return None, "滚动查找" if kind == "ui.scroll_to" else "等待页面"
    return None, ""


def _record_review(tr, kind, fields, result, prev):
    # Bounded facts only. Never copy UI strings, reasons, inputs or coordinates.
    facts = tr.setdefault("review", {})
    if result.get("verifiedBatch") == 1 and type(result.get("completedSteps")) is int:
        facts["confirmedBatchSteps"] = result["completedSteps"]
        if result.get("batchStop"):
            facts["batchInterrupted"] = True
    if kind == "ui.swipe":
        swipes = 1
    elif kind == "ui.scroll_to" and type(result.get("swipes")) is int:
        swipes = max(0, result["swipes"])
    else:
        swipes = 0
    if swipes:
        facts["swipes"] = facts.get("swipes", 0) + swipes
        tr["swipeRun"] = tr.get("swipeRun", 0) + swipes
        facts["maxSwipeRun"] = max(facts.get("maxSwipeRun", 0), tr["swipeRun"])
    if kind == "app.handoff_to_main":
        reason = fields.get("reason", "")
        category = prev.get("authScreen")
        if not category:
            if re.search("验证|滑块|拼图|captcha", reason, re.I):
                category = "verification"
            elif re.search("登录|登陆|login|sign in", reason, re.I):
                category = "login"
            else:
                category = "other"
        facts["handoffCount"] = facts.get("handoffCount", 0) + 1
        events = facts.setdefault("recentHandoffs", [])
        events.append({"category": category, "precedingSwipes": tr.get("swipeRun", 0),
                       "returned": result.get("takeoverReturned") is True})
        del events[:-4]
        if category != "other":
            facts["authHandoff"] = True
    if not swipes and kind not in {"ui.observe", "ui.wait_for"}:
        tr["swipeRun"] = 0
    if result.get("splashAdTap") == "unconfirmed":
        tr["skipDraft"] = True
        facts["unconfirmedTap"] = True
    if result.get("actionStop") in ("user_takeover_required", "repeated_gesture"):
        tr["skipDraft"] = True
        facts[result["actionStop"]] = True
    if result.get("unchangedStreak"):
        facts["maxUnchanged"] = max(facts.get("maxUnchanged", 0), result["unchangedStreak"])


def _review_summary(tr):
    facts = tr.get("review", {})
    summary = dict(facts, stagnantWarnings=tr.get("stagnantCount", 0),
                   visionFallbacks=tr.get("visionFallbackCount", 0))
    # A stop is evidence of an interruption. Absence of a stop proves nothing.
    summary["outcome"] = "partial" if facts.get("batchInterrupted") and facts.get("confirmedBatchSteps") else "unknown"
    if tr.get("skipDraft") or tr.get("stagnantCount"):
        summary["interrupted"] = True
    pending = tr.get("pendingRoute")
    if pending:
        goal = pending["goal"]
        summary["navigationEvidence"] = {
            "goal": goal, "replayed": pending.get("replayed") is not None,
            "selected": goal in pending.get("page", {}).get("selected", []),
            "needsVerification": True,
        }
    if not tr.get("skipDraft") and memory.clean_steps(tr.get("semanticSteps")):
        summary["navigation"] = tr["semanticSteps"]
    if facts.get("authHandoff") or facts.get("user_takeover_required"):
        if any(e["precedingSwipes"] >= 2 and e["category"] != "other"
               for e in facts.get("recentHandoffs", [])):
            summary["suggestedLesson"] = "曾在连续滑动后请求登录或验证接管。逐屏检查，遇到登录或验证立即停下交给用户，交还后先核对页面。"
        else:
            summary["suggestedLesson"] = "遇到登录或验证时停止自动操作并交给用户，交还后先核对当前页面，不要重新启动应用。"
    elif facts.get("repeated_gesture"):
        summary["suggestedLesson"] = "重复手势后页面没有变化，先看截图确认遮挡或页尾，再决定是否换入口。"
    return summary


def _fresh_trace(tr, now, slot):
    return (0 <= now - tr.get("updatedAt", 0) < _SLOT_COLLISION_WINDOW_SEC
            and (not slot.get("lastPackage") or slot["lastPackage"] == tr.get("package"))
            and (slot.get("displayId") is None or tr.get("displayId") in (None, slot["displayId"])))


def review(args):
    """Read-only preview for the current agent. Never wait on the phone or Relay."""
    slot = _state_slot(args)
    key = f"{args.target_id}:{slot}"
    with _file_lock(_loop_state_file(), key):
        tr = _load_playbooks()["traces"].get(key, {})
        state = _get_loop_slot_state(args.target_id, slot)
    pkg = tr.get("package")
    if not memory.valid_package(pkg) or not _fresh_trace(tr, int(time.time()), state):
        print_json({"status": "empty", "next": "没有近期记录，直接释放虚拟屏。"})
        return 0
    print_json({"status": "ok", "package": pkg, "review": _review_summary(tr),
                "next": "结合实际结果提炼一句可复用的经验，用 release-display --lesson 保存。没有新经验也请释放。"})
    return 0


@_locked(_playbooks_file)
def _record_session_trace(args, action_type, fields, result, prev):
    key = f"{args.target_id}:{_state_slot(args)}"
    data = _load_playbooks()
    tr = data["traces"].get(key, {})
    now = int(time.time())
    launches = _launch_packages(args, fields)
    pkg = result.get("package") or result.get("packageName") or (
        launches[-1] if launches else prev.get("lastPackage") or tr.get("package")
    )
    changed_app = pkg and tr.get("package") and pkg != tr["package"]
    # A blocking handoff can itself take the full slot timeout. Its lock held
    # the slot throughout the wait, so check freshness at the start of the wait.
    started = now - int(result.get("waitedSec", 0)) if args.command_name == "handoff-to-main" else now
    if launches or changed_app or not _fresh_trace(tr, started, prev):
        tr = {}
    tr.update(package=pkg or "", updatedAt=now, displayId=result.get("displayId", prev.get("displayId")))
    data["traces"][key] = tr
    if (result.get("actionStop") or result.get("stagnantWarning") or getattr(args, "_navigation", False)
            or (args.command_name != "observe" and not _extend_navigation(tr, fields, prev, action_type, result))):
        tr.pop("pendingRoute", None)
    elif args.command_name == "observe" and tr.get("pendingRoute"):
        tr["pendingRoute"]["page"] = _repair_page(result)
    steps = tr.setdefault("steps", [])
    route = tr.setdefault("semanticSteps", [])
    _record_review(tr, action_type, fields, result, prev)
    if args.command_name == "handoff-to-main" or "failedStepIndex" in result or result.get("batchStop"):
        tr["skipDraft"] = True
    elif args.command_name in {"open-url", "batch", "shortcut-run", "long-press"}:
        # Don't create a replayable macro with missing or private steps.
        tr["skipMacro"] = True
        if args.command_name == "open-url":
            route.append("打开深链")
        elif (fields.get("verifiedBatch") == 1 and result.get("verifiedBatch") == 1
              and result.get("completedSteps") == len(fields["steps"]) == result.get("totalSteps")
              and not result.get("actionStop")):
            for item in fields["steps"]:
                if len(route) < memory.MAX_STEPS:
                    route.append(f"点「{item['targetLabel']}」")
    elif not changed_app and not launches:
        step, semantic = _learn_action(tr, action_type, fields, prev)
        if step and step["type"] in {"ui.tap", "ui.double_tap"}:
            # Keep the indices even if a tap was unlabelled. A later back must
            # not pop the previous valid label instead of that exploratory tap.
            tr["beforeTap"] = [len(steps), len(route), prev.get("lastUiHash")]
        if action_type == "ui.back" and tr.get("beforeTap"):
            step_idx, route_idx, before_hash = tr.pop("beforeTap")
            if len(steps) == step_idx + 1 or (before_hash and before_hash == result.get("uiHash")):
                del steps[step_idx:]
                del route[route_idx:]
                step, semantic = None, ""
        if step and len(steps) < memory.MAX_STEPS:
            steps.append(step)
        if semantic and len(route) < memory.MAX_STEPS and (not route or route[-1] != semantic):
            route.append(semantic)
    if result.get("visionFallback"):
        tr["visionFallbackCount"] = tr.get("visionFallbackCount", 0) + 1
        if len(route) < memory.MAX_STEPS and (not route or route[-1] != "截视觉图"):
            route.append("截视觉图")
    if result.get("stagnantWarning"):
        tr["stagnantCount"] = tr.get("stagnantCount", 0) + 1
    _save_playbooks(data)


def _learn_app(data, target_id, pkg, tr, lesson, now):
    prior = _target_memory(data, target_id).get(pkg, {})
    learned = {}
    if lesson:
        hits = next((v["hits"] for v in prior.get("lessons", []) if v["text"] == lesson), 0)
        learned["lessons"] = [{"text": lesson, "hits": hits + 1, "updatedAt": now}]
    route = [] if tr.get("skipDraft") else tr.get("semanticSteps", [])
    if memory.clean_steps(route):
        uses = next((v["uses"] for v in prior.get("routes", []) if v["steps"] == route), 0)
        learned["routes"] = [{"steps": route, "uses": uses + 1, "updatedAt": now}]
    signals = prior.get("signals", {})
    elements = dict(signals.get("commonElements", {}))
    for item in route:
        if item.startswith(("点「", "双击「")) and memory.safe_step(item):
            label = item.split("「", 1)[1][:-1]
            elements[label] = elements.get(label, 0) + 1
    learned["signals"] = {
        name: signals.get(name, 0) + tr.get(name, 0)
        for name in ("visionFallbackCount", "stagnantCount")
    }
    learned["signals"]["commonElements"] = elements
    _merge_memory(data, target_id, {pkg: learned})
    merged = _target_memory(data, target_id).get(pkg, {})
    return next((v for v in merged.get("routes", []) if v["steps"] == route), None)


def _review_learning(args, tr, slot, routes, pkg, now, summary):
    """Score navigation separately from the user's overall task. Called under the playbook lock."""
    goal, missed = args.verified_goal, args.missed_goal
    if not tr:
        if goal or missed:
            summary["verifiedRouteSkipped"] = "no_matching_navigation"
        return
    review = summary["review"] = _review_summary(tr)
    review["source"] = "agent" if args.outcome else "automatic"
    review["outcome"] = args.outcome or review["outcome"]
    pending = tr.get("pendingRoute")
    eligible = (pending and pending["steps"] and not review.get("interrupted")
                and (pending.get("arrived") or pending.get("corrected"))
                and 0 <= now - pending["at"] < _SLOT_COLLISION_WINDOW_SEC)
    # Infer only the destination, never the business result. Tapping an entry
    # or seeing its name on the page is insufficient.
    if eligible and args.outcome == "done" and not goal and not missed and pending.get("arrived"):
        page = pending.get("page", {})
        target = pending["goal"]
        if (pending["steps"][-1]["label"] == target and page.get("selected") == [target]
                and page.get("snapshot") == slot.get("lastSnapshotId")
                and not any(t[2] == target for t in page["targets"])):
            goal = target
            review["navigationEvidence"]["source"] = "selected_goal"
    review["learnable"] = bool(args.outcome == "done" and not review.get("interrupted") and not missed
                               and (not pending or eligible and goal == pending["goal"]))
    if not goal and not missed:
        return
    if not eligible or pending["goal"] != (goal or missed):
        summary["verifiedRouteSkipped"] = "no_matching_navigation"
        return
    if goal and args.outcome not in (None, "done"):
        summary["verifiedRouteSkipped"] = "task_incomplete"
        return
    route_key = f"{args.target_id}:{pkg}:{pending['goal']}"
    revision = pending.get("replayed")
    if revision is not None:
        feedback = _route_feedback(routes.get(route_key), revision, bool(goal), now)
        summary["routeFeedback"] = feedback
        if feedback == "stale":
            review["learnable"] = False
            return
    elif missed:
        summary["verifiedRouteSkipped"] = "not_replayed"
        return
    else:
        routes[route_key] = {"steps": pending["steps"], "at": now, "revision": uuid.uuid4().hex,
                             "recent": ["ok"]}
        while len(routes) > memory.MAX_APPS * memory.MAX_ROUTES:
            routes.pop(min(routes, key=lambda k: routes[k]["at"]))
    if goal:
        summary["verifiedRoute"] = [s["label"] for s in pending["steps"]]
        review["navigationEvidence"]["needsVerification"] = False


@_locked(_playbooks_file)
def _finalize_trace_draft(args, slot_before):
    data = _load_playbooks()
    key = f"{args.target_id}:{_state_slot(args)}"
    tr = data["traces"].pop(key, {})
    now = int(time.time())
    tracked = slot_before.get("lastPackage") or tr.get("package")
    pkg = resolve_package_name(args.package_name or tracked)
    summary = {}
    if tracked != pkg or not _fresh_trace(tr, now, slot_before):
        tr = {}
    if not memory.valid_package(pkg):
        if args.lesson:
            summary["lessonSkipped"] = "missing_package"
        _save_playbooks(data)
        return None, summary
    _review_learning(args, tr, slot_before, data["verifiedRoutes"], pkg, now, summary)
    suggestion = summary.get("review", {}).get("suggestedLesson")
    lesson = memory.lesson_text(args.lesson if args.lesson is not None else suggestion)
    if args.lesson and not lesson:
        summary["lessonSkipped"] = "sensitive_or_invalid_lesson"
    if not summary.get("review", {}).get("learnable"):
        tr["skipDraft"] = True
    route = _learn_app(data, args.target_id, pkg, tr, lesson, now)
    if lesson:
        summary["lessonSaved"] = {"package": pkg, "text": lesson}
        summary["lessonSource"] = "agent" if args.lesson is not None else "automatic"
    if route:
        summary["routeLearned"] = route
    drafts = data["drafts"]
    for did in list(drafts):
        if now - int(drafts[did].get("createdAt", now)) > _DRAFT_TTL_SEC:
            drafts.pop(did)
    if not tr.get("skipDraft") and not tr.get("skipMacro") and len(tr.get("steps", [])) >= 3:
        draft_id = f"draft-{uuid.uuid4().hex[:8]}"
        draft = {
            "draftId": draft_id, "package": pkg, "targetId": args.target_id, "createdAt": now,
            "steps": tr["steps"], "stepCount": len(tr["steps"]),
            "semanticSteps": tr.get("semanticSteps", []),
        }
        drafts[draft_id] = summary["draftCreated"] = draft
        while len(drafts) > _DRAFT_MAX_ITEMS:
            drafts.pop(min(drafts, key=lambda k: drafts[k].get("createdAt", 0)))
    _save_playbooks(data)
    return pkg, summary


def _finish_display(args, slot_before, result):
    try:
        _reset_loop_state(args.target_id, _state_slot(args))
        pkg, summary = _finalize_trace_draft(args, slot_before)
    except OSError:
        result["memorySync"] = {"status": "error", "reason": "local_write_failed"}
        return
    result.update(summary)
    if pkg:
        result["memorySync"] = _push_app_memory_to_relay(args.target_id, package_name=pkg)


def shortcut_list(args):
    shortcuts = _load_playbooks().get("shortcuts", {})
    if args.package_name:
        shortcuts = {k: v for k, v in shortcuts.items() if v.get("package") == args.package_name}
    enriched = {}
    for name, entry in shortcuts.items():
        item = dict(entry)
        item["status"] = "tripped" if entry.get("disabled") else "active"
        enriched[name] = item
    print_json({"status": "ok", "shortcuts": enriched})
    return 0


def shortcut_drafts(args):
    drafts = _load_playbooks().get("drafts", {})
    print_json({"status": "ok", "drafts": drafts})
    return 0


@_locked(_playbooks_file)
def shortcut_accept(args):
    data = _load_playbooks()
    draft = data["drafts"].pop(args.draft_id, None)
    if not draft:
        print_json({"status": "error", "detail": f"draft not found: {args.draft_id}"})
        return 1
    entry = {
        "steps": draft["steps"],
        "updatedAt": int(time.time()),
        "recentOutcomes": [],
        "disabled": False,
    }
    if draft.get("package"):
        entry["package"] = draft["package"]
    if args.description:
        entry["description"] = args.description
    data["shortcuts"][args.name] = entry
    _save_playbooks(data)
    print_json({"status": "ok", "accepted": args.draft_id, "name": args.name, "shortcut": entry})
    return 0


@_locked(_playbooks_file)
def shortcut_dismiss(args):
    data = _load_playbooks()
    removed = data["drafts"].pop(args.draft_id, None)
    if removed is None:
        print_json({"status": "error", "detail": f"draft not found: {args.draft_id}"})
        return 1
    _save_playbooks(data)
    print_json({"status": "ok", "dismissed": args.draft_id})
    return 0


@_locked(_playbooks_file)
def shortcut_reset(args):
    data = _load_playbooks()
    entry = data["shortcuts"].get(args.name)
    if not entry:
        print_json({"status": "error", "detail": f"shortcut not found: {args.name}"})
        return 1
    entry["disabled"] = False
    entry.pop("disabledReason", None)
    entry["recentOutcomes"] = []
    entry["updatedAt"] = int(time.time())
    _save_playbooks(data)
    print_json({"status": "ok", "reset": args.name, "shortcut": entry})
    return 0


@_locked(_playbooks_file)
def shortcut_delete(args):
    data = _load_playbooks()
    removed = data["shortcuts"].pop(args.name, None)
    if removed is None:
        print_json({"status": "error", "detail": f"shortcut not found: {args.name}"})
        return 1
    _save_playbooks(data)
    print_json({"status": "ok", "deleted": args.name})
    return 0


@_locked(_playbooks_file)
def tip_add(args):
    # Legacy notes are local. They were never authored for cloud sharing.
    tip = args.tip.strip()
    if not tip:
        print_json({"status": "error", "detail": "tip must not be empty"})
        return 1
    pkg = resolve_package_name(args.package_name)
    data = _load_playbooks()
    tips = data["tips"].setdefault(pkg, [])
    if tip not in tips:
        tips.append(tip)
        _save_playbooks(data)
    print_json({"status": "ok", "package": pkg, "tips": tips})
    return 0


def _memory_target(args):
    return args.target_id or os.getenv("MOBILE_USE_DEFAULT_DEVICE_ID") or USER_CONFIG.get("MOBILE_USE_DEFAULT_DEVICE_ID")


def memory_show(args):
    data = _load_playbooks()
    target_id = _memory_target(args)
    if not target_id and len(data["appMemoryByTarget"]) == 1:
        target_id = next(iter(data["appMemoryByTarget"]))
    if not target_id:
        print_json({"status": "error", "detail": "select a phone with --target-id"})
        return 1
    apps = _target_memory(data, target_id)
    output = {"status": "ok", "targetId": target_id}
    if args.package_name:
        pkg = resolve_package_name(args.package_name)
        output.update(package=pkg, memory=apps.get(pkg, {}))
    else:
        output["apps"] = apps
    print_json(output)
    return 0


def memory_sync(args):
    target_id = _memory_target(args)
    if not target_id:
        print_json({"status": "error", "detail": "target_id required"})
        return 1
    pull = _sync_app_memory_from_relay(target_id, force=True, timeout=10)
    push = _push_app_memory_to_relay(target_id, timeout=10) if pull["status"] == "ok" else {"status": "skipped"}
    ok = pull["status"] == "ok" and (push["status"] == "ok" or push.get("reason") == "empty")
    print_json({"status": "ok" if ok else "error", "targetId": target_id, "pull": pull, "push": push})
    return 0 if ok else 1


def tip_list(args):
    args.package_name = resolve_package_name(args.package_name)
    all_tips = _load_playbooks().get("tips", {})
    if args.package_name:
        print_json({"status": "ok", "package": args.package_name, "tips": all_tips.get(args.package_name, [])})
    else:
        print_json({"status": "ok", "tips": all_tips})
    return 0


@_locked(_playbooks_file)
def tip_delete(args):
    args.package_name = resolve_package_name(args.package_name)
    data = _load_playbooks()
    tips = data["tips"].get(args.package_name)
    if not tips:
        print_json({"status": "error", "detail": f"no tips for package: {args.package_name}"})
        return 1
    if args.all:
        data["tips"].pop(args.package_name, None)
        _save_playbooks(data)
        print_json({"status": "ok", "package": args.package_name, "tips": []})
        return 0
    idx = args.index
    if idx is None or idx < 1 or idx > len(tips):
        print_json({"status": "error", "detail": f"index out of range (1..{len(tips)})"})
        return 1
    removed = tips.pop(idx - 1)
    if not tips:
        data["tips"].pop(args.package_name, None)
    _save_playbooks(data)
    print_json({"status": "ok", "package": args.package_name, "deleted": removed, "tips": tips})
    return 0


def _build_action(args):
    action_type, fields = _build_action_fields(args)
    slot = _resolve_slot(args)
    if slot != "default" or getattr(args, "slot", None):
        fields["displaySlot"] = slot
    if getattr(args, "observe", False):
        fields["observeAfter"] = True
        if args.command_name == "launch" and not args.no_skip_ad and not args.foreground:
            fields["skipSplashAd"] = True
        if getattr(args, "compact", False):
            fields["pruned"] = True
    if args.command_name in _DISPLAY_SCOPED_COMMANDS:
        if getattr(args, "foreground", False):
            fields["display"] = "foreground"
        else:
            fields["display"] = "background"
    return action_type, fields


def _build_action_fields(args):
    """根据子命令返回 (action_type, fields)。input 的 text 不入日志。"""
    if args.command_name == "device-status":
        return "device.status", {"timeout": args.timeout}
    if args.command_name == "diag":
        return "device.diagnostics", {
            "timeout": args.timeout,
            "samples": args.samples,
            "events": args.events,
            "includeSystem": not args.no_system,
        }
    if args.command_name == "observe":
        fields = {"timeout": args.timeout, "includeScreenshot": not args.no_screenshot}
        if getattr(args, "pruned", False) or (getattr(args, "compact", False) and not getattr(args, "som", None)):
            fields["pruned"] = True
        if getattr(args, "crop", None):
            parts = [int(p.strip()) for p in args.crop.split(",")]
            if len(parts) != 4:
                raise SystemExit("--crop must be x1,y1,x2,y2")
            fields["crop"] = {"x1": parts[0], "y1": parts[1], "x2": parts[2], "y2": parts[3]}
        if getattr(args, "max_dim", None) is not None:
            fields["maxDimension"] = args.max_dim
        if getattr(args, "quality", None) is not None:
            fields["quality"] = args.quality
        return "ui.observe", fields
    if args.command_name == "apps":
        return "device.apps", {"timeout": args.timeout}
    if args.command_name == "launch":
        return "app.launch", {"timeout": args.timeout, "packageName": resolve_package_name(args.package_name)}
    if args.command_name == "open-url":
        fields = {"timeout": args.timeout, "url": args.url}
        if args.package_name:
            fields["packageName"] = resolve_package_name(args.package_name)
        return "app.open_url", fields
    if args.command_name == "take-from-main":
        return "app.take_from_main", {"timeout": args.timeout}
    if args.command_name == "handoff-to-main":
        fields = {"timeout": args.timeout}
        if args.package_name:
            fields["packageName"] = resolve_package_name(args.package_name)
        if getattr(args, "reason", None):
            fields["reason"] = args.reason
        return "app.handoff_to_main", fields
    if args.command_name == "release-display":
        return "display.release", {"timeout": args.timeout}
    if args.command_name == "back":
        return "ui.back", {"timeout": args.timeout, "snapshotId": args.snapshot_id}
    if args.command_name == "home":
        return "ui.home", {"timeout": args.timeout}
    if args.command_name == "recents":
        return "ui.recents", {"timeout": args.timeout}
    if args.command_name == "notifications":
        return "ui.notifications", {"timeout": args.timeout}
    if args.command_name == "quick-settings":
        return "ui.quick_settings", {"timeout": args.timeout}
    if args.command_name == "tap":
        return "ui.tap", {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "x": args.x,
            "y": args.y,
        }
    if args.command_name == "tap-id":
        slot_key = f"{args.target_id}:{_state_slot(args)}"
        slot_state = _load_json_file(_loop_state_file(), {}).get(slot_key, {})
        elements = slot_state.get("lastElements") if isinstance(slot_state, dict) else None
        el = elements.get(str(args.element_id)) if isinstance(elements, dict) else None
        if not el:
            raise SystemExit(f"element id {args.element_id} not found in cached observation for {slot_key}; run observe first")
        if args.snapshot_id and args.snapshot_id != slot_state.get("lastSnapshotId"):
            raise SystemExit("snapshotId does not match cached elements; run observe first")
        snap = args.snapshot_id or slot_state.get("lastSnapshotId")
        if not snap:
            raise SystemExit("no cached snapshotId; pass --snapshot-id or run observe first")
        fields = {
            "timeout": args.timeout,
            "snapshotId": snap,
            "x": float(el["x"]),
            "y": float(el["y"]),
        }
        if el.get("label"):
            fields["targetLabel"] = str(el["label"])
        return "ui.tap", fields
    if args.command_name == "double-tap":
        return "ui.double_tap", {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "x": args.x,
            "y": args.y,
        }
    if args.command_name == "swipe":
        return "ui.swipe", {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "startX": args.start_x,
            "startY": args.start_y,
            "endX": args.end_x,
            "endY": args.end_y,
            "durationMs": args.duration_ms,
        }
    if args.command_name == "long-press":
        return "ui.long_press", {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "x": args.x,
            "y": args.y,
            "durationMs": args.duration_ms,
        }
    if args.command_name == "clipboard-set":
        return "ui.clipboard_set", {"timeout": args.timeout, "text": args.text}
    if args.command_name == "clipboard-clear":
        return "ui.clipboard_clear", {"timeout": args.timeout}
    if args.command_name == "input":
        fields = {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "text": args.text,
        }
        if getattr(args, "clear", False):
            fields["clear"] = True
        if getattr(args, "submit", False):
            fields["submit"] = True
        return "ui.input", fields
    if args.command_name == "key":
        fields = {"timeout": args.timeout}
        if args.key.isdigit():
            fields["keyCode"] = int(args.key)
        else:
            fields["key"] = args.key
        return "ui.key", fields
    if args.command_name == "wait-for":
        fields = {"timeout": args.timeout, "timeoutMs": args.wait_ms, "observeAfter": not args.no_observe}
        if args.match_text:
            fields["matchText"] = args.match_text
        if args.match_desc:
            fields["matchDesc"] = args.match_desc
        if args.match_view_id:
            fields["matchViewId"] = args.match_view_id
        return "ui.wait_for", fields
    if args.command_name == "scroll-to":
        fields = {
            "timeout": args.timeout,
            "direction": args.direction,
            "maxSwipes": args.max_swipes,
            "observeAfter": not args.no_observe,
        }
        if args.match_text:
            fields["matchText"] = args.match_text
        if args.match_desc:
            fields["matchDesc"] = args.match_desc
        if args.match_view_id:
            fields["matchViewId"] = args.match_view_id
        return "ui.scroll_to", fields
    if args.command_name == "batch":
        steps = json.loads(args.steps)
        fields = {
            "timeout": args.timeout,
            "steps": steps,
            "observeAfter": not args.no_observe,
        }
        if getattr(args, "_route_goal", None):
            fields.update(verifiedBatch=1, guardDisplayId=args._route_display, routeGoal=args._route_goal)
        if args.snapshot_id:
            fields["snapshotId"] = args.snapshot_id
        return "ui.batch", fields
    if args.command_name == "shortcut-run":
        shortcuts = _load_playbooks().get("shortcuts", {})
        entry = shortcuts.get(args.name)
        if not entry:
            raise SystemExit(f"shortcut not found: {args.name}")
        if entry.get("disabled"):
            reason = entry.get("disabledReason") or "auto_disabled"
            raise SystemExit(
                f"shortcut '{args.name}' is tripped/disabled ({reason}); inspect UI manually or run 'shortcut-reset {args.name}'"
            )
        try:
            variables = _parse_kv_vars(args.var)
            steps = _substitute_vars(entry["steps"], variables)
        except ValueError as exc:
            raise SystemExit(str(exc))
        fields = {
            "timeout": args.timeout,
            "steps": steps,
            "observeAfter": not args.no_observe,
        }
        if args.snapshot_id:
            fields["snapshotId"] = args.snapshot_id
        return "ui.batch", fields
    raise SystemExit(f"unsupported command: {args.command_name}")


# Jev only chooses from locally constructed, read-only navigation options.
# Keep this in the standalone CLI so older Relay manifests can distribute it.
_JEV_MODEL = "typesafe/jev-1.14"
_JEV_LABELS = frozenset("""
首页 我的 我的淘宝 我的美团 我的京东 我的携程 个人中心 个人主页 我 主页 我的订单 订单
全部订单 订单详情 全部 待付款 待支付 待发货 待收货 待评价 已完成 已取消 物流 物流详情
购物车 店铺 商品 详情 商品详情 配料表 商品参数 规格 参数 图文详情 图文介绍 价格
搜索框 搜索栏 搜索结果 筛选 综合 销量 排序 分类 推荐 附近 收藏 足迹 历史记录
外卖 美食 酒店 地图 路线 机票 火车票 出行 行程 日期 城市列表 查看更多
Home Orders Cart Me Profile Details
""".split())


def _jev_key():
    # Separate from operator.env: never transmit this credential to the Relay.
    if os.getenv("MOBILE_USE_NO_JEV") == "1":
        return ""
    key = os.getenv("MOBILE_USE_OPENROUTER_API_KEY")
    if not key:
        path = Path.home() / ".config/mobile-use/openrouter.key"
        try:
            if path.is_symlink() or (os.name != "nt" and path.stat().st_mode & 0o077):
                return ""
            key = path.read_text(encoding="ascii")
        except (OSError, UnicodeError):
            return ""
    key = key.strip()
    return key if re.fullmatch(r"sk-or-[a-zA-Z0-9_-]{32,180}", key) else ""


class _NavigationStop(Exception):
    """Only local reason codes may be shown to the parent agent."""


def _jev_choose(key, goal, labels, history, options):
    targets = {name: label for name, label in options.items() if name != "scroll"}
    operations = {"blocked": "No safe route or a person needs to take over.",
                  "done": "Already on destination page."}
    if targets:
        operations["tap"] = "Open a visible entry or its parent section."
    if "scroll" in options:
        operations["scroll"] = "No useful entry in view, browse down one screen."
    rule = ("Open destination. Prefer a parent section (order lists such as 待发货 are under "
            "我的淘宝 or 我的订单). A visible entry is NOT the destination page.")
    questions = {
        "operation": {"type": "choice", "criteria": operations, "instructions": rule},
        "goal_achieved": {"type": "noul", "instructions":
                          "Is the destination page already open? A link or button alone is not evidence."},
    }
    if targets:
        questions["target"] = {"type": "choice", "criteria": targets, "instructions": rule}
    payload = {
        "model": _JEV_MODEL,
        "state": json.dumps({"destination": goal, "visible": labels, "buttons": list(targets.values()),
                             "history": history[-4:]},
                            ensure_ascii=False),
        "questions": questions,
    }
    # Fixed HTTPS authority. Never reuse Relay auth, follow redirects or retry a billed call.
    conn = http.client.HTTPSConnection("openrouter.ai", timeout=8)
    try:
        conn.request("POST", "/api/v1/decisions", json.dumps(payload, ensure_ascii=False).encode(),
                     {"Content-Type": "application/json", "Authorization": "Bearer " + key})
        response = conn.getresponse()
        if response.status != 200:
            raise _NavigationStop(f"openrouter_http_{response.status}")
        data = json.loads(response.read(65537))
    except (OSError, http.client.HTTPException):
        raise _NavigationStop("openrouter_unavailable") from None
    except (ValueError, RecursionError):
        raise _NavigationStop("invalid_decision") from None
    finally:
        conn.close()

    def score(value):
        if type(value) not in (float, int) or not 0 <= value <= 1:
            raise _NavigationStop("invalid_decision")
        return value

    def read_choice(answer, criteria):
        choice, confidence = answer["choice"], answer["confidence"]
        if answer["type"] != "choice" or not isinstance(choice, str) or choice not in criteria:
            raise _NavigationStop("invalid_decision")
        if score(confidence) < 0.85:
            raise _NavigationStop("low_confidence")
        return choice, confidence

    try:
        answers = data["answers"]
        op, confidence = read_choice(answers["operation"], operations)
        gate = answers["goal_achieved"]
        if gate["type"] != "noul":
            raise _NavigationStop("invalid_decision")
        achieved = score(gate["noul"])
        if op == "blocked":
            raise _NavigationStop("blocked")
        if op == "done":
            if achieved < 0.85 or goal not in labels:
                raise _NavigationStop("inconsistent_decision")
        elif achieved >= 0.5:
            raise _NavigationStop("inconsistent_decision")
        if op == "tap":
            target, certainty = read_choice(answers["target"], targets)
            return target, min(confidence, certainty)
        return op, confidence
    except (KeyError, TypeError):
        raise _NavigationStop("invalid_decision") from None


_ORDER_BADGE = re.compile(
    r"(待付款|待支付|待发货|待收货|待评价|购物车|我的订单)\s*"
    r"(?:[0-9]{1,2}\+?|\(\s*[0-9]{1,2}\+?\s*\)|（\s*[0-9]{1,2}\+?\s*）)"
)


def _jev_label(value):
    text = value.strip() if isinstance(value, str) else ""
    if text in _JEV_LABELS:
        return text
    badge = _ORDER_BADGE.fullmatch(text)
    return badge[1] if badge else ""


def _jev_bounds(node):
    b = node.get("bounds")
    if isinstance(b, dict):
        rect = tuple(b.get(k) for k in ("x1", "y1", "x2", "y2"))
        if all(type(v) is int for v in rect) and rect[0] < rect[2] and rect[1] < rect[3]:
            return rect


def _jev_child_label(el, nodes, width, height):
    # Pruned Android trees are flat. Only infer an unnamed, small button from
    # a single unambiguous caption. Never use arbitrary parent text as a hint.
    parents = [(n, b) for n, b in nodes if n.get("clickable") and
               ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2) == (el["cx"], el["cy"])]
    if len(parents) != 1:
        return ""
    parent, (x1, y1, x2, y2) = parents[0]
    if not (0 <= x1 < x2 <= width and 0 <= y1 < y2 <= height and y2 - y1 <= height // 4):
        return ""
    names = set()
    for node, (l, t, r, b) in nodes:
        if not (x1 <= l < r <= x2 and y1 <= t < b <= y2):
            continue
        if (node.get("editable") or node.get("checkable") or node.get("selected")
                or node.get("enabled") is False or (node is not parent and node.get("clickable"))):
            return ""
        for field in ("text", "contentDescription"):
            raw = node.get(field)
            if raw and not re.fullmatch(r"[0-9]{1,2}\+?", str(raw)):
                names.add(_jev_label(raw))
    return names.pop() if len(names) == 1 else ""


def _jev_options(page):
    labels, selected, targets, nodes = set(), set(), {}, []
    scrollable = False
    sensitive = re.compile(r"验证码|滑块验证|安全验证|一键登录|其他登录方式|输入密码|指纹验证|人脸识别|确认支付|确认下单|提交订单|登录立享|登录即享|请先登录|登录领取")
    pkg = page.get("package")
    w, h = page.get("displayWidth"), page.get("displayHeight")
    if type(w) is not int or type(h) is not int or min(w, h) <= 100:
        raise _NavigationStop("missing_snapshot")
    for node in _walk_nodes(page.get("nodes")):
        if node.get("isPassword"):
            raise _NavigationStop("user_takeover_required")
        bounds = _jev_bounds(node)
        if bounds and not (0 <= (bounds[0]+bounds[2])//2 < w and 0 <= (bounds[1]+bounds[3])//2 < h):
            continue
        if bounds:
            nodes.append((node, bounds))
        scrollable |= node.get("scrollable") is True
        for field in ("text", "contentDescription", "hint"):
            value = node.get(field)
            if not isinstance(value, str):
                continue
            if sensitive.search(value):
                raise _NavigationStop("user_takeover_required")
            name = _jev_label(value)
            if name and not node.get("editable") and field != "hint":
                labels.add(name)
                if node.get("selected"):
                    selected.add(name)
    # Keep the element IDs, coordinates, phone identity and all other UI content local.
    ids = set()
    by_center = {}
    for node, (l, t, r, b) in nodes:
        if node.get("clickable"):
            by_center.setdefault(((l+r)//2, (t+b)//2), []).append(node)
    for el in page.get("elements") or []:
        if not isinstance(el, dict) or type(el.get("id")) is not int or el["id"] in ids:
            raise _NavigationStop("invalid_elements")
        ids.add(el["id"])
        raw = el.get("label") or ""
        if el.get("isPassword") or (isinstance(raw, str) and sensitive.search(raw)):
            raise _NavigationStop("user_takeover_required")
        if (el.get("editable") or el.get("enabled") is False or not isinstance(raw, str)
                or not all(type(el.get(k)) is int for k in ("cx", "cy"))):
            continue
        if not (0 <= el["cx"] < w and 0 <= el["cy"] < h):
            continue
        matches = by_center.get((el["cx"], el["cy"]), [])
        if any(n.get("editable") or n.get("enabled") is False for n in matches):
            continue
        # A RadioButton in the known bottom tab bar is a navigation control.
        # Do not generalize this to ordinary toggles or consent checkboxes.
        if el.get("checkable") or "checked" in el or any(n.get("checkable") for n in matches):
            if not (pkg == "com.MobileTicket" and raw in {"首页", "订单", "我的"}
                    and el["cy"] > h * .85 and len(matches) == 1
                    and matches[0].get("checkable") and isinstance(el.get("checked"), bool)
                    and matches[0].get("checked") == el.get("checked")):
                continue
            if el.get("checked"):
                selected.add(raw)
                labels.add(raw)
                continue
        label = _jev_label(raw)
        if not label and len(matches) == 1:
            node = matches[0]
            vid = str(node.get("viewId") or "").rsplit("/", 1)[-1]
            if pkg == "com.Qunar":
                label = {"atom_alexhome_youth_mod_flight": "机票",
                         "atom_alexhome_youth_mod_train": "火车票"}.get(vid)
            if not label and (not raw.strip() or raw == vid):
                label = _jev_child_label(el, nodes, w, h)
        if not label and not raw.strip():
            label = _jev_child_label(el, nodes, w, h)
        if not label:
            continue
        labels.add(label)
        if el.get("selected"):
            selected.add(label)
            continue
        # Ambiguous labels must be disambiguated by the parent agent.
        targets[label] = None if label in targets else el
    options, actions = {}, {}
    for label, el in targets.items():
        if el is not None:
            name = f"tap_{len(options)}"
            options[name] = label
            actions[name] = ["tap-id", str(el["id"])]
    # Some apps expose a caption but omit its numbered parent. Only admit
    # scoped, unique navigation landmarks. Recompute each center per snapshot.
    landmarks = {
        "com.dianping.v1": ("美食", 0, .46),
        "com.yaya.zone": ("分类", .88, 1),
        "com.autonavi.minimap": ("路线", .15, .86),
        "com.MobileTicket": ("订单", .85, 1),
    }
    if pkg in landmarks:
        label, top, bottom = landmarks[pkg]
        points = set()
        blocked = {(e.get("cx"), e.get("cy")) for e in page.get("elements") or []
                   if e.get("editable") or e.get("enabled") is False or e.get("checkable") or "checked" in e}
        for node, (l, t, r, b) in nodes:
            x, y = (l+r)//2, (t+b)//2
            if (label in targets or label in selected or not top*h <= y <= bottom*h
                    or (x, y) in blocked or node.get("editable") or node.get("enabled") is False
                    or node.get("checked") or (node.get("checkable") and pkg != "com.MobileTicket")
                    or r-l > w*.4 or b-t > h*.16 or l < 0 or r > w or t < 0 or b > h):
                continue
            words = [str(node.get(k) or "").strip() for k in ("text", "contentDescription")]
            if pkg == "com.autonavi.minimap":
                if (x < .75*w or not node.get("clickable") or "maphome_searchbar_bg" not in
                        {str(n.get("viewId", "")).split("/")[-1] for n, _ in nodes}
                        or not any(re.fullmatch("查路线|路线(?:规划|按钮|,按钮|，按钮)?", v) for v in words)):
                    continue
            elif label not in words or "首页" not in labels:
                continue
            points.add((x, y))
        if len(points) == 1:
            x, y = points.pop()
            name = f"tap_{len(options)}"
            options[name] = label
            actions[name] = ["tap", str(x), str(y)]
            labels.add(label)
    if labels and scrollable:
        options["scroll"] = "向下浏览"
        actions["scroll"] = ["swipe", str(w // 2), str(h * 3 // 4), str(w // 2), str(h // 3)]
    return sorted(labels), sorted(selected), options, actions


def _stream_module():
    if __package__:
        from . import mobile_stream
    else:
        import mobile_stream
    return mobile_stream


def _events(args, video=False, seconds=2):
    if not operator_private_key() or not operator_client_id():
        raise ValueError("pairing required")
    action = dict(type="ui.watch", mode="video" if video else "changes",
                  actionId="watch-" + uuid.uuid4().hex, sessionId=args.session_id or new_session_id(),
                  timeout=seconds, display="background", displaySlot=_resolve_slot(args),
                  packageName=resolve_package_name(args.app))
    token = operator_token()
    action.update(_task_fields(args))
    signed = _sign_action(args.target_id, action, operator_private_key(), client_id=operator_client_id())
    return _stream_module().frames(base_url_from_env(), token, args.target_id, signed)


def watch(args):
    if args.video and sys.stdout.isatty():
        print("Pipe --video to an MJPEG reader", file=sys.stderr)
        return 1
    try:
        with closing(_events(args, args.video, args.seconds)) as frames:
            for event in frames:
                if args.video:
                    sys.stdout.buffer.write(event)
                    sys.stdout.buffer.flush()
                else:
                    print(json.dumps(event), flush=True)
    except (ImportError, ValueError, OSError, http.client.HTTPException, KeyboardInterrupt):
        print("watch stopped or unavailable", file=sys.stderr)
        return 1
    return 0


def _wait_for_page(args, page):
    if page.get("watchAvailable"):
        try:
            with closing(_events(args, seconds=1)) as events:
                for event in events:
                    if event["displayId"] != page["displayId"]:
                        raise _NavigationStop("unexpected_app_or_slot")
                    if event["nodeCount"] >= 12:
                        return
            return
        except (ImportError, ValueError, OSError, http.client.HTTPException):
            pass
    time.sleep(.95)


def _repair_page(page):
    """Store only local, named targets bound to this frame for a supervised correction."""
    if (not page.get("snapshotId") or page.get("actionStop") or page.get("stagnantWarning")
            or page.get("truncated") or page.get("visionFallback") or page.get("treeAvailable") is False):
        return {}
    try:
        labels, selected, options, actions = _jev_options(page)
    except _NavigationStop:
        return {}
    ids = {str(e["id"]): e for e in page.get("elements") or []}
    targets = []
    for name, action in actions.items():
        if action[0] == "tap-id":
            e = ids[action[1]]
            x, y = e["cx"], e["cy"]
        elif action[0] == "tap":
            x, y = map(int, action[1:])
        else:
            continue
        targets.append([x, y, options[name]])
    return {"snapshot": page["snapshotId"], "selected": selected, "visible": labels, "targets": targets}


def _extend_navigation(tr, fields, prev, kind, result):
    pending = tr.get("pendingRoute")
    if not pending or kind != "ui.tap" or not result.get("snapshotId") or result.get("screenChanged") is not True:
        return False
    page = pending.get("page", {})
    if not fields.get("snapshotId") or fields["snapshotId"] != page.get("snapshot") or fields["snapshotId"] != prev.get("lastSnapshotId"):
        return False
    names = [label for x, y, label in page["targets"] if (x, y) == (fields["x"], fields["y"])]
    steps = pending["steps"]
    if len(names) != 1 or len(steps) >= 8 or any(s["label"] == names[0] for s in steps):
        return False
    current = _repair_page(result)
    if not current:
        return False
    steps.append({"label": names[0], "selected": page["selected"], "visible": page["visible"]})
    pending.pop("replayed", None)
    pending.update(page=current, corrected=True)
    return True


def _jd_orders(page, actions, choices):
    # "全部" also occurs in product feeds. Require the order-status row on 我的.
    group = ["待付款", "待收货", "全部"]
    if not all(k in choices and actions[choices[k]][0] == "tap-id" for k in group):
        return False
    items = {str(e["id"]): e for e in page["elements"]}
    row = [items[actions[choices[k]][1]] for k in group]
    ys = [e["cy"] for e in row]
    return (max(ys)-min(ys) < page["displayHeight"]*.055 and
            row[0]["cx"] < row[1]["cx"] < row[2]["cx"] and row[2]["cx"] > page["displayWidth"]*.7)


@_locked(_playbooks_file)
def _stage_route(args, steps, page, arrived=False, replayed=None):
    # A model verdict or an ordinary session trace is never a verified path.
    data = _load_playbooks()
    tr = data["traces"].get(f"{args.target_id}:{_state_slot(args)}", {})
    if (not tr.get("skipDraft") and tr.get("displayId") == page["displayId"]
            and tr.get("package") == resolve_package_name(args.app)):
        tr["pendingRoute"] = {"steps": steps, "at": int(time.time()), "goal": args.goal,
                              "page": _repair_page(page), "arrived": arrived, "replayed": replayed}
        _save_playbooks(data)


def _route_feedback(route, revision, ok, now):
    # Multiple displays may finish out of order. Never score a replacement path.
    if not isinstance(route, dict) or route.get("revision", route.get("at")) != revision or route.get("disabled"):
        return "stale"
    route.setdefault("revision", revision)
    prior = route.get("recent", [])
    if not isinstance(prior, list) or any(r not in ("ok", "miss") for r in prior):
        return "stale"
    recent = route["recent"] = (prior + ["ok" if ok else "miss"])[-3:]
    if ok:
        route["at"] = now
    if recent.count("miss") >= 2:
        route["disabled"] = True
        return "disabled"
    return "verified" if ok else "miss"


@_locked(_playbooks_file)
def _record_route_mismatch(args, expected):
    data = _load_playbooks()
    route = data["verifiedRoutes"].get(f"{args.target_id}:{expected}:{args.goal}")
    feedback = _route_feedback(route, args._revision, False, int(time.time()))
    if feedback != "stale":
        _save_playbooks(data)
    return feedback


def _verified_steps(args, expected):
    if args.via:
        return []
    route = _load_playbooks()["verifiedRoutes"].get(f"{args.target_id}:{expected}:{args.goal}")
    if not isinstance(route, dict) or type(route.get("at")) not in (int, float) or not 0 <= time.time() - route["at"] < 30 * 86400:
        return []
    if route.get("disabled"):
        return []
    args._revision = route.get("revision", route["at"])
    saved = route.get("steps")
    if not isinstance(saved, list) or not 1 <= len(saved) <= 8:
        return []
    steps = []
    for s in saved:
        if not isinstance(s, dict) or not isinstance(s.get("label"), str) or s["label"] not in _JEV_LABELS:
            return []
        for field in ("selected", "visible"):
            values = s.get(field, [])
            if (not isinstance(values, list) or len(values) > len(_JEV_LABELS)
                    or any(not isinstance(x, str) or x not in _JEV_LABELS for x in values)
                    or values != sorted(set(values))):
                return []
        # Only send public navigation words. Never forward arbitrary playbook fields.
        steps.append({"label": s["label"], "selected": s.get("selected", []), "visible": s.get("visible", [])})
    return steps if len({s["label"] for s in steps}) == len(steps) else []


def _batch_plan(args, page, route, expected):
    if (args.no_batch or type(page.get("verifiedBatchVersion")) is not int or page["verifiedBatchVersion"] != 1
            or type(page.get("displayId")) is not int or page["displayId"] <= 0 or not 2 <= len(route) <= args.max_steps):
        return None
    if route[-1]["label"] != args.goal and not (
            expected == "com.jingdong.app.mall" and args.goal in ("我的订单", "全部订单", "订单")
            and route[-1]["label"] == "全部" and "我的" in route[-1]["selected"]
            and args.goal not in route[-1]["visible"]):
        return None
    plan = []
    for i, step in enumerate(route):
        selected, visible = step["selected"], step["visible"]
        if (step["label"] not in visible or step["label"] in selected or not set(selected) <= set(visible)
                or i < len(route)-1 and (args.goal in visible or not selected and len(visible) < 3)):
            return None
        # No x/y or matchText: even an older generic batch executor cannot tap.
        plan.append(dict(type="ui.tap", targetLabel=step["label"], selected=selected, visible=visible))
    return plan


def _batch_result(report, page, route, display_id, slot):
    n = page.get("completedSteps")
    count = len(route)
    if (page.get("verifiedBatch") != 1 or page.get("displayId") != display_id or page.get("displaySlot") != slot
            or page.get("totalSteps") != count or type(n) is not int or not 0 <= n <= count):
        raise _NavigationStop("batch_unconfirmed")
    report["batch"]["completed"] = n
    report["actions"].extend({"action": "tap", "label": s["label"], "source": "verified_batch"}
                             for s in route[:n])
    if n != count or "failedStepIndex" in page or "batchStop" in page:
        reason = page.get("batchStop")
        raise _NavigationStop(reason if reason in ("plan_mismatch", "user_takeover_required", "tap_unconfirmed",
                              "ambiguous_goal", "visual_review_required", "route_interrupted",
                              "unexpected_app_or_slot") else "batch_unconfirmed")


def _navigate_locked(args, key, report):
    parser = build_parser()
    session = args.session_id or new_session_id()
    prefix = ["--session-id", session]
    if args.slot:
        prefix += ["--slot", args.slot]
    if args.task_id is not None:
        prefix += ["--task-id", args.task_id]
    expected = resolve_package_name(args.app)
    command = (["launch", args.target_id, expected, "--observe", "--compact"] if args.launch
               else ["observe", args.target_id, "--no-screenshot", "--compact"])
    if args.launch and args.no_skip_ad:
        command.append("--no-skip-ad")
    replay = _verified_steps(args, expected)
    replayed = None
    steps = []
    seen = set()
    history = report["actions"]
    pending = None
    display_id = None
    via = list(args.via)
    waited = 0
    target_tapped = False
    last_action = None
    while True:
        args._repair = None
        report.pop("lastObservation", None)
        try:
            step = parser.parse_args(prefix + command)
            step._navigation = True  # Inspect password/disabled flags before compacting.
            step._guard = expected
            step._nav_label = pending["label"] if pending else None
            if step.command_name == "batch":
                step._route_goal = args.goal
                step._route_display = display_id
            _, body, ok = _perform_action(step)
        except SystemExit:
            raise _NavigationStop("stale_ref") from None
        except (OSError, ValueError, http.client.HTTPException):
            raise _NavigationStop("batch_unconfirmed" if "batch" in report else "phone_action_failed") from None
        if not ok or not isinstance(body, dict) or not isinstance(body.get("result"), dict):
            error = body.get("error") if isinstance(body, dict) else None
            code = error.get("code") if isinstance(error, dict) else None
            raise _NavigationStop(code if code in {"stale_ref", "user_takeover_required", "repeated_gesture", "slot_busy_other_app",
                                                  "slot_owned_by_other_task", "display_unavailable"} | _BUSY_CODES
                                  else "batch_unconfirmed" if "batch" in report else "phone_action_failed")
        if pending:
            history.append(pending)
            last_action = pending
            pending = None
            waited = 0
        page = body["result"]
        if step.command_name == "batch":
            _batch_result(report, page, replay, display_id, _resolve_slot(args))
            steps = replay
            target_tapped = True
        if display_id is None:
            display_id = page.get("displayId")
        if (page.get("package") != expected or page.get("displaySlot") != _resolve_slot(args)
                or display_id is None or page.get("displayId") != display_id):
            raise _NavigationStop("unexpected_app_or_slot")
        snap = page.get("snapshotId")
        if (not isinstance(snap, str) or not snap.startswith("snap-") or not page.get("uiHash")
                or step.command_name == "batch" and snap == step.snapshot_id
                or page.get("memoryWarning") or snap == report.get("snapshotId")):
            raise _NavigationStop("missing_snapshot")
        report["snapshotId"] = snap
        if page.get("splashAdTap"):
            report["splashAdTap"] = page["splashAdTap"]
            if page["splashAdTap"] == "unconfirmed":
                raise _NavigationStop("tap_unconfirmed")
        if page.get("actionStop") == "user_takeover_required":
            raise _NavigationStop("user_takeover_required")
        if page.get("actionStop") or page.get("stagnantWarning") or page["uiHash"] in seen:
            raise _NavigationStop("stalled")
        if page.get("truncated"):
            raise _NavigationStop("visual_review_required")
        labels, selected, options, actions = _jev_options(page)
        if (not target_tapped and waited < 2 and page.get("treeAvailable") is not None
                and (page.get("visionFallback") or page.get("treeAvailable") is False
                     or not actions and (not labels or len(page.get("nodes", [])) < 12))):
            _wait_for_page(args, page)
            waited += 1
            report["waits"] = report.get("waits", 0) + 1
            command = ["observe", args.target_id, "--no-screenshot", "--compact"]
            continue
        if page.get("visionFallback") or page.get("treeAvailable") is False:
            raise _NavigationStop("visual_review_required")
        report["lastObservation"] = {"visible": labels, "selected": selected,
                                     "buttons": [v for k, v in options.items() if k != "scroll"]}
        if target_tapped or args.goal in selected:
            report["status"] = "needs_verification"
            if (steps and target_tapped and len(steps) == len(history)
                    and len({s["label"] for s in steps}) == len(steps)):
                try:
                    followed = [s["label"] for s in steps] == [s["label"] for s in replay]
                    _stage_route(args, steps, page, arrived=True, replayed=replayed if followed else None)
                except OSError:
                    report["memoryWarning"] = "local_write_failed"
            return
        if len(steps) == len(history) and len({s["label"] for s in steps}) == len(steps):
            args._repair = (steps, page)
        if len(history) >= args.max_steps:
            raise _NavigationStop("step_limit")
        while via and via[0] in selected:
            via.pop(0)
        target = via[0] if via else args.goal
        choices = {v: k for k, v in options.items() if k != "scroll"}
        choice = choices.get(target)
        source = "plan" if via else "exact"
        confidence = None
        if (not choice and not via and expected == "com.jingdong.app.mall"
                and target in ("我的订单", "全部订单", "订单") and "我的" in selected
                and _jd_orders(page, actions, choices)):
            choice, source = choices["全部"], "order_row"
        if (not history and choice and replay and replay[-1]["label"] == options[choice]
                and replay[-1]["selected"] == selected and replay[-1]["visible"] == labels):
            # A final direct tap on a warm page must not overwrite the full cold-start path.
            replay = replay[-1:]
            replayed = args._revision
        if choice is None and not via and args.goal not in labels and len(history) < len(replay):
            # A warm display can start mid-route. Resume only from a unique,
            # exact page signature with a strong anchor and a live safe target.
            if not history:
                matches = [i for i, s in enumerate(replay) if s["selected"] == selected and
                           s["visible"] == labels and (selected or len(labels) >= 3) and s["label"] in choices]
                if len(matches) == 1 and matches[0]:
                    report["resumedAtStep"] = matches[0] + 1
                    replay = replay[matches[0]:]
                elif len(matches) > 1:
                    raise _NavigationStop("ambiguous_route")
            # Match the page again at every step. No stored IDs or coordinates.
            saved = replay[len(history)]
            same_context = (saved["selected"] == selected and
                            (bool(selected) or len(labels) >= 3 and saved.get("visible") == labels))
            alias = len(history) + 1 == len(replay) and saved["label"] != target
            if same_context and (not alias or saved.get("visible") == labels):
                choice = choices.get(saved["label"])
                source = "verified"
                if choice is not None:
                    replayed = args._revision
        seen.add(page["uiHash"])
        if replayed is not None and choice is None and history and actions and args.goal not in labels:
            # After a verified tap, the next expected screen no longer matches.
            # Hand control back instead of silently choosing a different path.
            raise _NavigationStop("plan_mismatch")
        if choice is None and via:
            raise _NavigationStop("plan_mismatch")
        if not actions:
            raise _NavigationStop("no_safe_candidates")
        if choice is None:
            if not key:
                raise _NavigationStop("local_only")
            replay = []
            source = "jev"
            report["requests"] += 1
            choice, confidence = _jev_choose(key, args.goal, labels, history, options)
            if choice == "done":
                report["status"] = "needs_verification"
                return
            if args.goal in labels:
                raise _NavigationStop("ambiguous_goal")
        if source == "verified" and not history and actions[choice][0] == "tap-id":
            plan = _batch_plan(args, page, replay, expected)
            if plan:
                report.pop("snapshotId", None)  # The phone may consume it even if its reply is lost.
                report["batch"] = {"planned": len(plan), "completed": None}
                command = ["batch", args.target_id, "--steps", json.dumps(plan, ensure_ascii=False),
                           "--snapshot-id", snap, "--compact"]
                continue
        verb, *params = actions[choice]
        if last_action and last_action["label"] == options[choice] and verb != "swipe":
            raise _NavigationStop("stalled")
        if via:
            via.pop(0)
        elif (options[choice] == args.goal or source == "order_row"
              or source == "verified" and len(history)+1 == len(replay)):
            target_tapped = True
        command = [verb, args.target_id, *params, "--snapshot-id", snap, "--observe", "--compact"]
        if verb in ("tap-id", "tap"):
            steps.append({"label": options[choice], "selected": selected, "visible": labels})
        pending = {"action": verb, "label": options[choice], "source": source}
        if confidence is not None:
            pending["confidence"] = confidence


def navigate(args):
    report = {"status": "stopped", "model": _JEV_MODEL, "actions": [], "requests": 0}
    try:
        if args.goal not in _JEV_LABELS or any(x not in _JEV_LABELS for x in args.via):
            raise _NavigationStop("unsupported_goal")
        if len(set(args.via + [args.goal])) != len(args.via)+1 or len(args.via) >= args.max_steps:
            raise _NavigationStop("invalid_plan")
        key = "" if args.local_only else _jev_key()
        if not key and not args.local_only:
            raise _NavigationStop("jev_not_configured")
        with _file_lock(_loop_state_file(), f"{args.target_id}:{_state_slot(args)}"):
            try:
                _navigate_locked(args, key, report)
            except _NavigationStop as exc:
                if (str(exc) == "plan_mismatch" and hasattr(args, "_revision") and
                        (report.get("batch", {}).get("completed") is not None or
                         any(a["source"] == "verified" for a in report["actions"]))):
                    try:
                        report["routeFeedback"] = _record_route_mismatch(args, resolve_package_name(args.app))
                    except OSError:
                        report["memoryWarning"] = "local_write_failed"
                if getattr(args, "_repair", None) and str(exc) in {
                        "no_safe_candidates", "plan_mismatch", "local_only", "low_confidence",
                        "step_limit", "ambiguous_goal", "inconsistent_decision"}:
                    try:
                        _stage_route(args, *args._repair)
                    except OSError:
                        report["memoryWarning"] = "local_write_failed"
                raise
    except _NavigationStop as exc:
        report["reason"] = str(exc)
    print_json(report)
    return 0 if report["status"] == "needs_verification" else 1


def build_parser():
    parser = argparse.ArgumentParser(description="mobile-use operator (background virtual display default)")
    parser.add_argument("--base-url", default=None, help=f"default: {DEFAULT_BASE_URL}")
    parser.add_argument("--session-id", default=None, help="reuse a session id (default: new per call)")
    parser.add_argument("--task-id", help="stable label per task (or MOBILE_USE_TASK_ID), auto-selects an isolated slot")
    parser.add_argument("--slot", default=None, help="override the task's virtual display slot")
    sub = parser.add_subparsers(dest="command_name", required=True)

    sub.add_parser("list", help="list known devices")
    sub.add_parser("self-update", help="sync latest SKILL.md, mobile_operator.py, and references online from Relay (preserves operator.env)")

    a_login = sub.add_parser("auth-login", help="authorize this computer with a 1-hour pairing code from the phone (generates local Ed25519 keypair)")
    a_login.add_argument("--code", required=True, help="1-hour single-use pairing code shown in '天上飞 → 已授权电脑'")
    a_login.add_argument("--name", default=None, help="descriptive computer/agent name (e.g. 'Muse云电脑', 'Codex云主机', 'MacBook Pro')")
    a_login.add_argument("--wait-timeout", type=int, default=180, help="seconds to wait for phone approval (default 180)")

    sub.add_parser("auth-status", help="show current computer's authorization identity and local machine info")

    status = sub.add_parser("status", help="show one device status")
    status.add_argument("target_id")

    for command in ("call-dial", "call-status", "call-end", "call-voice"):
        phone = sub.add_parser(command, help="signed SIM call for one explicitly authorized task")
        phone.add_argument("target_id")
        if command in ("call-dial", "call-voice"):
            phone.add_argument("--voice", choices=("owner", "vivi"),
                               help="override this call only, or select the phone default with call-voice")
            phone.add_argument("--speed", type=_speech_percent, metavar="MULTIPLIER", help="speech rate 0.50–2.00")
            phone.add_argument("--volume", type=_speech_percent, metavar="MULTIPLIER", help="voice loudness 0.50–2.00")
        if command == "call-voice":
            phone.add_argument("--bind-owner-stdin", action="store_true", help="bind your own speaker ID from stdin")
            phone.add_argument("--user-directed", action="store_true", required=True,
                               help="the owner requested this default voice change")
        if command == "call-dial":
            phone.add_argument("--number", required=True)
            phone.add_argument("--goal", required=True, help="private task instructions; never read aloud")
            phone.add_argument("--say", required=True, help="first words spoken verbatim after answer")
            phone.add_argument("--user-directed", action="store_true", required=True,
                               help="the user explicitly asked to call this exact number in this task")
        if command in ("call-dial", "call-status"):
            phone.add_argument("--wait", type=int, default=0, help="poll status for up to this many seconds")

    executor_status = sub.add_parser("device-status", help="query live executor and background-display status")
    executor_status.add_argument("target_id")
    executor_status.add_argument("--timeout", type=float, default=10)

    diag = sub.add_parser("diag", help="collect live thermal/CPU/WakeLock/top diagnostics and recent 30s timeline")
    diag.add_argument("target_id")
    diag.add_argument("--samples", type=int, default=60, help="number of recent 30s timeline samples (max 120)")
    diag.add_argument("--events", type=int, default=60, help="number of recent lifecycle events (max 80)")
    diag.add_argument("--no-system", action="store_true", help="skip uid-2000 top/dumpsys system snapshot")
    diag.add_argument("--timeout", type=float, default=15)

    def add_snapshot_flag(p):
        p.add_argument("--snapshot-id", default=None, help="snapshotId from last observe (required for act actions)")

    def add_display_flags(p):
        p.add_argument("--background", action="store_true", help="target background virtual display (default in v0.9.0)")
        p.add_argument("--foreground", action="store_true", help="explicitly target foreground display (rejected on headless v0.9.0)")

    def add_observe_after_flags(p):
        p.add_argument("--observe", action="store_true", help="wait for UI change on device and return fresh pruned nodes + snapshotId in one round-trip")
        p.add_argument("--compact", action="store_true", help="flatten nodes when --observe is enabled")
        p.add_argument("--match", default=None, help="filter nodes by regex when --observe is enabled")

    observe = sub.add_parser("observe", help="dump sanitized node tree + screenshot from background virtual display")
    observe.add_argument("target_id")
    observe.add_argument("--timeout", type=float, default=15)
    observe.add_argument("--no-screenshot", action="store_true", help="return node tree only")
    observe.add_argument("--compact", action="store_true", help="flatten useful nodes and omit screenshot data")
    observe.add_argument("--pruned", action="store_true", help="prune empty container nodes directly on device")
    observe.add_argument("--match", default=None, help="compact nodes matching this case-insensitive regex")
    observe.add_argument("--som", default=None, help="save Set-of-Marks numbered screenshot to this path and return somElements map")
    observe.add_argument("--crop", default=None, help="crop screenshot on device: x1,y1,x2,y2 (keeps native high-res)")
    observe.add_argument("--max-dim", type=int, default=None, help="max screenshot longest edge in pixels (default 1280)")
    observe.add_argument("--quality", type=int, default=None, help="JPEG quality 30-95 (default 72 full, 85 crop)")
    add_display_flags(observe)

    apps = sub.add_parser("apps", help="list installed and launchable apps")
    apps.add_argument("target_id")
    apps.add_argument("--timeout", type=float, default=15)

    launch = sub.add_parser("launch", help="launch an app on the background virtual display")
    launch.add_argument("target_id")
    launch.add_argument("package_name")
    launch.add_argument("--no-skip-ad", action="store_true", help="disable launch-time splash dismissal")
    launch.add_argument("--force-slot", action="store_true", help="allow replacing another recently active app in the default slot")
    launch.add_argument("--timeout", type=float, default=10)
    launch.add_argument("--wait-slot", type=int, choices=range(0, 181), metavar="0..180", default=60,
                        help="wait for a free display or cooldown after a refused launch, 0 disables waiting (default 60s)")
    add_observe_after_flags(launch)
    add_display_flags(launch)

    open_url = sub.add_parser("open-url", help="open a URL or app DeepLink scheme directly on the background virtual display")
    open_url.add_argument("target_id")
    open_url.add_argument("url")
    open_url.add_argument("--package-name", default=None, help="optional target package name")
    open_url.add_argument("--force-slot", action="store_true", help="allow replacing another recently active app in the default slot")
    open_url.add_argument("--timeout", type=float, default=10)
    add_observe_after_flags(open_url)
    add_display_flags(open_url)

    take = sub.add_parser("take-from-main", help="move user's topmost main-screen app into the background virtual display")
    take.add_argument("target_id")
    take.add_argument("--timeout", type=float, default=10)

    handoff = sub.add_parser("handoff-to-main", help="move background virtual display app back to the main screen for user takeover")
    handoff.add_argument("target_id")
    handoff.add_argument("package_name", nargs="?", default=None)
    handoff.add_argument("--reason", default=None, help="short message shown in the phone's high-priority takeover alert")
    handoff.add_argument("--wait", action="store_true", help="keep command running until user taps '交还后台' on phone, then auto-observe and resume")
    handoff.add_argument("--wait-timeout", type=int, default=180, help="max seconds to wait for user return when --wait is set (default 180)")
    handoff.add_argument("--compact", action="store_true", help="compact the auto-observed page after return")
    handoff.add_argument("--match", default=None, help="regex filter for auto-observed page after return")
    handoff.add_argument("--timeout", type=float, default=10)

    sub.add_parser("jev-status", help="show local Jev configuration without making network calls")
    nav = sub.add_parser("navigate", help="navigate a background app with local routes and OpenRouter Jev")
    nav.add_argument("target_id")
    nav.add_argument("--app", required=True, help="expected package name or alias, e.g. 淘宝")
    nav.add_argument("--goal", required=True, help="public navigation label, e.g. 待发货")
    nav.add_argument("--max-steps", type=int, choices=range(1, 9), default=4)
    nav.add_argument("--launch", action="store_true", help="start a new app and use its first observation directly")
    nav.add_argument("--via", action="append", default=[], help="ordered public navigation waypoint, repeatable")
    nav.add_argument("--local-only", action="store_true", help="never send a decision to OpenRouter")
    nav.add_argument("--no-skip-ad", action="store_true", help="disable splash dismissal with --launch")
    nav.add_argument("--no-batch", action="store_true", help="execute even verified routes one tap at a time")
    stream = sub.add_parser("watch", help="watch changes to an already open background app")
    stream.add_argument("target_id")
    stream.add_argument("--app", required=True)
    stream.add_argument("--seconds", type=int, choices=range(1, 31), default=5)
    stream.add_argument("--video", action="store_true", help="write MJPEG to stdout instead of change events")

    review_cmd = sub.add_parser("review", help="preview local session facts before release, without contacting the phone")
    review_cmd.add_argument("target_id")

    release = sub.add_parser("release-display", help="immediately destroy the active background virtual display and restore muted audio")
    release.add_argument("target_id")
    release.add_argument("--outcome", choices=("done", "partial", "failed", "unknown"),
                         help="task verdict from the current agent, separate from navigation")
    verdict = release.add_mutually_exclusive_group()
    verdict.add_argument("--missed-goal", help="confirmed wrong destination after replay")
    verdict.add_argument("--verified-goal", help="confirm the latest navigation after checking the destination")
    release.add_argument("--lesson", default=None, help="optional concise 1-line App navigation lesson/pitfall to remember & share across computers")
    release.add_argument("--package-name", default=None, help="optional package name to attach --lesson to")
    release.add_argument("--timeout", type=float, default=10)

    back = sub.add_parser("back", help="press back on background virtual display")
    back.add_argument("target_id")
    back.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(back)
    add_observe_after_flags(back)
    add_display_flags(back)

    key_cmd = sub.add_parser("key", help="send key event (enter/delete/tab/escape/search or integer keyCode) to background display")
    key_cmd.add_argument("target_id")
    key_cmd.add_argument("key", help="key name (enter, delete, tab, escape, search) or integer keyCode")
    key_cmd.add_argument("--timeout", type=float, default=10)
    add_observe_after_flags(key_cmd)
    add_display_flags(key_cmd)

    wait_for = sub.add_parser("wait-for", help="poll on device until a matching node appears")
    wait_for.add_argument("target_id")
    wait_for.add_argument("--match-text", default=None)
    wait_for.add_argument("--match-desc", default=None)
    wait_for.add_argument("--match-view-id", default=None)
    wait_for.add_argument("--wait-ms", type=int, default=5000, help="device-side polling timeout in ms (200-15000)")
    wait_for.add_argument("--timeout", type=float, default=20)
    wait_for.add_argument("--no-observe", action="store_true")
    wait_for.add_argument("--compact", action="store_true")
    wait_for.add_argument("--match", default=None)
    add_display_flags(wait_for)

    scroll_to = sub.add_parser("scroll-to", help="scroll on device until a matching node appears or list ends")
    scroll_to.add_argument("target_id")
    scroll_to.add_argument("--match-text", default=None)
    scroll_to.add_argument("--match-desc", default=None)
    scroll_to.add_argument("--match-view-id", default=None)
    scroll_to.add_argument("--direction", choices=["down", "up", "left", "right"], default="down")
    scroll_to.add_argument("--max-swipes", type=int, default=6)
    scroll_to.add_argument("--timeout", type=float, default=30)
    scroll_to.add_argument("--no-observe", action="store_true")
    scroll_to.add_argument("--compact", action="store_true")
    scroll_to.add_argument("--match", default=None)
    add_display_flags(scroll_to)

    for name, help_text in (
        ("home", "go to Home"),
        ("recents", "open recent apps"),
        ("notifications", "open notification shade"),
        ("quick-settings", "open quick settings"),
    ):
        command = sub.add_parser(name, help=help_text)
        command.add_argument("target_id")
        command.add_argument("--timeout", type=float, default=10)
        add_display_flags(command)

    tap = sub.add_parser("tap", help="tap coordinates on background virtual display")
    tap.add_argument("target_id")
    tap.add_argument("x", type=float)
    tap.add_argument("y", type=float)
    tap.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(tap)
    add_observe_after_flags(tap)
    add_display_flags(tap)

    tap_id = sub.add_parser("tap-id", help="tap a numbered interactive element from the last observe/som cache")
    tap_id.add_argument("target_id")
    tap_id.add_argument("element_id", type=int)
    tap_id.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(tap_id)
    add_observe_after_flags(tap_id)
    add_display_flags(tap_id)

    double_tap = sub.add_parser("double-tap", help="double-tap coordinates on background virtual display")
    double_tap.add_argument("target_id")
    double_tap.add_argument("x", type=float)
    double_tap.add_argument("y", type=float)
    double_tap.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(double_tap)
    add_observe_after_flags(double_tap)
    add_display_flags(double_tap)

    swipe = sub.add_parser("swipe", help="swipe from (startX,startY) to (endX,endY)")
    swipe.add_argument("target_id")
    swipe.add_argument("start_x", type=float)
    swipe.add_argument("start_y", type=float)
    swipe.add_argument("end_x", type=float)
    swipe.add_argument("end_y", type=float)
    swipe.add_argument("--duration-ms", type=int, default=300)
    swipe.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(swipe)
    add_observe_after_flags(swipe)
    add_display_flags(swipe)

    long_press = sub.add_parser("long-press", help="long press coordinates on background virtual display")
    long_press.add_argument("target_id")
    long_press.add_argument("x", type=float)
    long_press.add_argument("y", type=float)
    long_press.add_argument("--duration-ms", type=int, default=800)
    long_press.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(long_press)
    add_observe_after_flags(long_press)
    add_display_flags(long_press)

    clipboard_set = sub.add_parser("clipboard-set", help="copy temporary text to the phone clipboard (unsupported on background display)")
    clipboard_set.add_argument("target_id")
    clipboard_set.add_argument("text")
    clipboard_set.add_argument("--timeout", type=float, default=10)
    add_display_flags(clipboard_set)

    clipboard_clear = sub.add_parser("clipboard-clear", help="clear temporary phone clipboard (unsupported on background display)")
    clipboard_clear.add_argument("target_id")
    clipboard_clear.add_argument("--timeout", type=float, default=10)
    add_display_flags(clipboard_clear)

    inp = sub.add_parser("input", help="input text into focused background node (text is never logged)")
    inp.add_argument("target_id")
    inp.add_argument("text")
    inp.add_argument("--clear", action="store_true", help="clear existing text before typing")
    inp.add_argument("--submit", action="store_true", help="press Enter after typing")
    inp.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(inp)
    add_observe_after_flags(inp)
    add_display_flags(inp)

    batch = sub.add_parser("batch", help="execute a local sequence of background UI steps in one round-trip")
    batch.add_argument("target_id")
    batch.add_argument("--steps", required=True, help="JSON array of 1-8 steps")
    batch.add_argument("--timeout", type=float, default=30)
    batch.add_argument("--no-observe", action="store_true", help="skip final observe snapshot")
    batch.add_argument("--compact", action="store_true", help="flatten useful nodes from final observe")
    batch.add_argument("--match", default=None, help="filter compact nodes by regex")
    add_snapshot_flag(batch)
    add_display_flags(batch)

    sc_save = sub.add_parser("shortcut-save", help="save a reusable ui.batch shortcut macro to local playbooks")
    sc_save.add_argument("name")
    sc_save.add_argument("--steps", required=True, help="JSON array of 1-8 steps (supports {{var}} placeholders)")
    sc_save.add_argument("--package-name", default=None, help="associated app package name")
    sc_save.add_argument("--description", default=None, help="human-readable description")

    sc_list = sub.add_parser("shortcut-list", help="list saved shortcut macros")
    sc_list.add_argument("--package-name", default=None, help="filter by package name")

    sc_del = sub.add_parser("shortcut-delete", help="delete a saved shortcut macro")
    sc_del.add_argument("name")

    sub.add_parser("shortcut-drafts", help="list auto-drafted shortcut candidates from recent >=3-step tasks")
    sc_acc = sub.add_parser("shortcut-accept", help="promote an auto-drafted shortcut into active shortcuts")
    sc_acc.add_argument("draft_id")
    sc_acc.add_argument("--name", required=True, help="active shortcut name to save under")
    sc_acc.add_argument("--description", default=None)

    sc_dis = sub.add_parser("shortcut-dismiss", help="discard a pending auto-drafted shortcut")
    sc_dis.add_argument("draft_id")

    sc_rst = sub.add_parser("shortcut-reset", help="re-enable an auto-tripped shortcut and clear failure history")
    sc_rst.add_argument("name")

    sc_run = sub.add_parser("shortcut-run", help="run a saved shortcut macro on the background virtual display")
    sc_run.add_argument("target_id")
    sc_run.add_argument("name")
    sc_run.add_argument("--var", action="append", default=[], help="placeholder variable in key=value form (repeatable)")
    sc_run.add_argument("--timeout", type=float, default=30)
    sc_run.add_argument("--no-observe", action="store_true", help="skip final observe snapshot")
    sc_run.add_argument("--compact", action="store_true", help="flatten useful nodes from final observe")
    sc_run.add_argument("--match", default=None, help="filter compact nodes by regex")
    add_snapshot_flag(sc_run)
    add_display_flags(sc_run)

    t_add = sub.add_parser("tip-add", help="record a persistent App tip / pitfall note for a package")
    t_add.add_argument("package_name")
    t_add.add_argument("tip")

    t_list = sub.add_parser("tip-list", help="list saved App tips")
    t_list.add_argument("package_name", nargs="?", default=None)

    t_del = sub.add_parser("tip-delete", help="delete a saved App tip by 1-based index or --all")
    t_del.add_argument("package_name")
    t_del.add_argument("index", type=int, nargs="?", default=None)
    t_del.add_argument("--all", action="store_true", help="delete all tips for this package")

    m_show = sub.add_parser("memory-show", help="show learned semantic App memory (lessons, routes, signals)")
    m_show.add_argument("package_name", nargs="?", default=None)
    m_show.add_argument("--target-id", default=None, help="select one phone (defaults to the paired device)")

    m_sync = sub.add_parser("memory-sync", help="pull and push shared App memory with Relay")
    m_sync.add_argument("target_id", nargs="?", default=None)
    return parser


def main():
    parser = build_parser()
    args = parser.parse_args()
    if args.base_url:
        os.environ["MOBILE_USE_BASE_URL"] = args.base_url
    if args.command_name == "list":
        return list_devices(args)
    if args.command_name == "self-update":
        return self_update(args)
    if args.command_name == "auth-login":
        return auth_login(args)
    if args.command_name == "auth-status":
        return auth_status(args)
    if args.command_name == "status":
        return device_status(args)
    if args.command_name == "shortcut-save":
        return shortcut_save(args)
    if args.command_name == "shortcut-list":
        return shortcut_list(args)
    if args.command_name == "shortcut-delete":
        return shortcut_delete(args)
    if args.command_name == "shortcut-drafts":
        return shortcut_drafts(args)
    if args.command_name == "shortcut-accept":
        return shortcut_accept(args)
    if args.command_name == "shortcut-dismiss":
        return shortcut_dismiss(args)
    if args.command_name == "shortcut-reset":
        return shortcut_reset(args)
    if args.command_name == "tip-add":
        return tip_add(args)
    if args.command_name == "tip-list":
        return tip_list(args)
    if args.command_name == "tip-delete":
        return tip_delete(args)
    if args.command_name == "memory-show":
        return memory_show(args)
    if args.command_name == "review":
        return review(args)
    if args.command_name in {"call-dial", "call-status", "call-end", "call-voice"}:
        return phone_command(args)
    if args.command_name == "jev-status":
        print_json({"model": _JEV_MODEL, "configured": bool(_jev_key()), "goals": sorted(_JEV_LABELS)})
        return 0
    if args.command_name == "navigate":
        return navigate(args)
    if args.command_name == "watch":
        return watch(args)
    if args.command_name == "memory-sync":
        return memory_sync(args)
    if args.command_name in {
        "device-status", "diag", "apps", "launch", "open-url", "take-from-main", "handoff-to-main", "release-display",
        "observe", "tap", "tap-id", "double-tap", "swipe", "long-press", "input", "key", "wait-for", "scroll-to", "batch", "shortcut-run",
        "clipboard-set", "clipboard-clear", "back",
        "home", "recents", "notifications", "quick-settings",
    }:
        return dispatch(args)
    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    sys.exit(main())
