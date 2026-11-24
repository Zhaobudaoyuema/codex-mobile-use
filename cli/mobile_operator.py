"""nami-mobile-use 操作者 CLI。

通过 Relay 向 Android 执行器下发 status/observe/tap/swipe/input/back 单步动作。
参考 remote-command-operator 的 remote_operator.py 形态,但负载是动作协议而非 shell 命令。
"""
import argparse
import json
import os
import re
import sys
import uuid
from pathlib import Path
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError

USER_CONFIG_PATH = Path(
    os.environ.get(
        "NAMI_MOBILE_CONFIG",
        "~/.config/nami-mobile-use/operator.env",
    )
).expanduser()


def _load_user_config():
    """Read the local operator endpoint/token without changing process-wide environment."""
    try:
        lines = USER_CONFIG_PATH.read_text(encoding="utf-8").splitlines()
    except (FileNotFoundError, OSError):
        return {}
    config = {}
    for line in lines:
        key, separator, value = line.strip().partition("=")
        if separator and key in {"NAMI_MOBILE_BASE_URL", "NAMI_MOBILE_OPERATOR_TOKEN"}:
            config[key] = value
    return config


USER_CONFIG = _load_user_config()
DEFAULT_BASE_URL = os.environ.get(
    "NAMI_MOBILE_BASE_URL",
    USER_CONFIG.get("NAMI_MOBILE_BASE_URL", "http://127.0.0.1:8788"),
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
    try:
        with urlopen(req, timeout=timeout) as resp:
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
    return (os.environ.get("NAMI_MOBILE_BASE_URL") or DEFAULT_BASE_URL).rstrip("/")


def operator_token():
    return os.environ.get("NAMI_MOBILE_OPERATOR_TOKEN") or USER_CONFIG.get("NAMI_MOBILE_OPERATOR_TOKEN")


def print_json(value):
    print(json.dumps(value, ensure_ascii=False, indent=2))


def new_session_id():
    return f"sess-{uuid.uuid4().hex[:12]}"


def list_devices(args):
    status, body = request_json("GET", "/api/mobile/targets")
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def device_status(args):
    status, body = request_json("GET", f"/api/mobile/targets/{quote(args.target_id)}")
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def sms_command(args):
    path = f"/api/mobile/targets/{quote(args.target_id, safe='')}/sms"
    token = operator_token()
    if not token:
        print_json({"error": "operator_token_required"})
        return 1
    if args.command_name == "sms-status":
        status, body = request_json("GET", path + "/status", token=token)
    else:
        after = args.after
        if args.command_name == "sms-wait" and after is None:
            status, body = request_json("GET", path + "/status", token=token)
            if status != 200:
                print_json({"status": status, "body": body})
                return 1
            after = body["cursor"]
        params = {"wait": args.timeout if args.command_name == "sms-wait" else 0,
                  "sender": args.sender or "", "include_test": str(args.include_test).lower()}
        if after is not None:
            params["after"] = after
        status, body = request_json("GET", path + "?" + urlencode(params),
                                    timeout=getattr(args, "timeout", 0) + 10, token=token)
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def dispatch(args):
    action_type, action_fields = _build_action(args)
    session_id = args.session_id or new_session_id()
    action = {"type": action_type, "actionId": f"act-{uuid.uuid4().hex[:12]}", "sessionId": session_id}
    action.update(action_fields)
    status, body = request_json(
        "POST",
        "/api/mobile/dispatch",
        {"target_id": args.target_id, "action": action},
        timeout=args.timeout + 10,
        token=operator_token(),
    )
    if args.command_name == "sms-diagnostics" and status == 200:
        diagnostics = body.get("result", {}).get("smsDiagnostics")
        if not isinstance(diagnostics, dict):
            print_json({"status": status, "error": "live_sms_diagnostics_unavailable", "required_app_version": "0.6.1"})
            return 1
        body = {"status": body.get("status"), "result": diagnostics}
    if args.command_name == "observe" and (args.compact or args.match):
        body = _compact_observation(body, args.match)
    if args.command_name in {"clipboard-set", "clipboard-clear"}:
        # Never display a server/device response that could echo clipboard contents.
        body = _safe_clipboard_response(body)
    print_json({"status": status, "body": body})
    if args.command_name == "clipboard-clear":
        return 0 if status == 200 and body.get("result", {}).get("changed") is True else 1
    return 0 if status == 200 else 1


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
                    "clickable", "editable", "scrollable", "enabled", "checked", "selected",
                )
                if key in node and node[key] not in (None, "", False)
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


def _build_action(args):
    action_type, fields = _build_action_fields(args)
    if getattr(args, "background", False):
        fields["display"] = "background"
    return action_type, fields


def _build_action_fields(args):
    """根据子命令返回 (action_type, fields)。input 的 text 不入日志。"""
    if args.command_name in {"sms-diagnostics", "device-status"}:
        return "device.status", {"timeout": args.timeout}
    if args.command_name == "observe":
        return "ui.observe", {"timeout": args.timeout, "includeScreenshot": not args.no_screenshot}
    if args.command_name == "apps":
        return "device.apps", {"timeout": args.timeout}
    if args.command_name == "launch":
        return "app.launch", {"timeout": args.timeout, "packageName": args.package_name}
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
        return "ui.input", {
            "timeout": args.timeout,
            "snapshotId": args.snapshot_id,
            "text": args.text,
        }
    raise SystemExit(f"unsupported command: {args.command_name}")


def build_parser():
    parser = argparse.ArgumentParser(description="nami-mobile-use operator")
    parser.add_argument("--base-url", default=None, help=f"default: {DEFAULT_BASE_URL}")
    parser.add_argument("--session-id", default=None, help="reuse a session id (default: new per call)")
    sub = parser.add_subparsers(dest="command_name", required=True)

    sub.add_parser("list", help="list known devices")

    status = sub.add_parser("status", help="show one device status")
    status.add_argument("target_id")

    diagnostic = sub.add_parser("sms-diagnostics", help="live on-device SMS diagnostics (0.6.1+, no UI navigation)")
    diagnostic.add_argument("target_id")
    diagnostic.add_argument("--timeout", type=float, default=10)

    executor_status = sub.add_parser("device-status", help="query live executor and background-display status")
    executor_status.add_argument("target_id")
    executor_status.add_argument("--timeout", type=float, default=10)

    for name in ("sms-status", "sms-list", "sms-wait"):
        command = sub.add_parser(name, help="authorized global SMS channel")
        command.add_argument("target_id")
        if name != "sms-status":
            command.add_argument("--after", help="cursor from sms-status BEFORE requesting a code")
            command.add_argument("--sender", help="exact sender address filter")
            command.add_argument("--include-test", action="store_true")
        if name == "sms-wait":
            command.add_argument("--timeout", type=int, choices=range(1, 51), default=45)

    def add_snapshot_flag(p):
        p.add_argument("--snapshot-id", default=None, help="snapshotId from last observe (required for act actions)")

    def add_display_flag(p):
        p.add_argument("--background", action="store_true", help="target the user-enabled background virtual display (Android 14+)")

    observe = sub.add_parser("observe", help="dump sanitized node tree + screenshot")
    observe.add_argument("target_id")
    observe.add_argument("--timeout", type=float, default=15)
    observe.add_argument("--no-screenshot", action="store_true", help="return node tree only")
    observe.add_argument("--compact", action="store_true", help="flatten useful nodes and omit screenshot data")
    observe.add_argument("--match", default=None, help="compact nodes matching this case-insensitive regex")
    add_display_flag(observe)

    apps = sub.add_parser("apps", help="list installed and launchable apps")
    apps.add_argument("target_id")
    apps.add_argument("--timeout", type=float, default=15)

    launch = sub.add_parser("launch", help="launch an app by package name")
    launch.add_argument("target_id")
    launch.add_argument("package_name")
    launch.add_argument("--timeout", type=float, default=10)
    add_display_flag(launch)

    back = sub.add_parser("back", help="press back")
    back.add_argument("target_id")
    back.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(back)
    add_display_flag(back)

    for name, help_text in (
        ("home", "go to Home"),
        ("recents", "open recent apps"),
        ("notifications", "open notification shade"),
        ("quick-settings", "open quick settings"),
    ):
        command = sub.add_parser(name, help=help_text)
        command.add_argument("target_id")
        command.add_argument("--timeout", type=float, default=10)
        add_display_flag(command)

    tap = sub.add_parser("tap", help="tap at screen coordinates")
    tap.add_argument("target_id")
    tap.add_argument("x", type=float)
    tap.add_argument("y", type=float)
    tap.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(tap)
    add_display_flag(tap)

    swipe = sub.add_parser("swipe", help="swipe from (startX,startY) to (endX,endY)")
    swipe.add_argument("target_id")
    swipe.add_argument("start_x", type=float)
    swipe.add_argument("start_y", type=float)
    swipe.add_argument("end_x", type=float)
    swipe.add_argument("end_y", type=float)
    swipe.add_argument("--duration-ms", type=int, default=300)
    swipe.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(swipe)
    add_display_flag(swipe)

    long_press = sub.add_parser("long-press", help="long press current screen coordinates")
    long_press.add_argument("target_id")
    long_press.add_argument("x", type=float)
    long_press.add_argument("y", type=float)
    long_press.add_argument("--duration-ms", type=int, default=800)
    long_press.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(long_press)
    add_display_flag(long_press)

    clipboard_set = sub.add_parser("clipboard-set", help="copy temporary text to the phone clipboard (never echoed)")
    clipboard_set.add_argument("target_id")
    clipboard_set.add_argument("text")
    clipboard_set.add_argument("--timeout", type=float, default=10)
    add_display_flag(clipboard_set)

    clipboard_clear = sub.add_parser("clipboard-clear", help="clear this session's temporary phone clipboard")
    clipboard_clear.add_argument("target_id")
    clipboard_clear.add_argument("--timeout", type=float, default=10)
    add_display_flag(clipboard_clear)

    inp = sub.add_parser("input", help="input text (text is never logged)")
    inp.add_argument("target_id")
    inp.add_argument("text")
    inp.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(inp)
    add_display_flag(inp)
    return parser


def main():
    parser = build_parser()
    args = parser.parse_args()
    if args.base_url:
        os.environ["NAMI_MOBILE_BASE_URL"] = args.base_url
    if args.command_name in {"sms-diagnostics", "device-status"}:
        return dispatch(args)
    if args.command_name.startswith("sms-"):
        return sms_command(args)
    if args.command_name == "list":
        return list_devices(args)
    if args.command_name == "status":
        return device_status(args)
    if args.command_name in {
        "apps", "launch", "observe", "tap", "swipe", "long-press", "input",
        "clipboard-set", "clipboard-clear", "back",
        "home", "recents", "notifications", "quick-settings",
    }:
        return dispatch(args)
    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    sys.exit(main())
