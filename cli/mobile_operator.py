"""nami-mobile-use 操作者 CLI。

通过 Relay 向 Android 执行器下发 status/observe/tap/swipe/input/back 单步动作。
参考 remote-command-operator 的 remote_operator.py 形态,但负载是动作协议而非 shell 命令。
"""
import argparse
import json
import os
import sys
import uuid
from pathlib import Path
from urllib.parse import quote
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
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def _build_action(args):
    """根据子命令返回 (action_type, fields)。input 的 text 不入日志。"""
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

    def add_snapshot_flag(p):
        p.add_argument("--snapshot-id", default=None, help="snapshotId from last observe (required for act actions)")

    observe = sub.add_parser("observe", help="dump sanitized node tree + screenshot")
    observe.add_argument("target_id")
    observe.add_argument("--timeout", type=float, default=15)
    observe.add_argument("--no-screenshot", action="store_true", help="return node tree only")

    apps = sub.add_parser("apps", help="list installed and launchable apps")
    apps.add_argument("target_id")
    apps.add_argument("--timeout", type=float, default=15)

    launch = sub.add_parser("launch", help="launch an app by package name")
    launch.add_argument("target_id")
    launch.add_argument("package_name")
    launch.add_argument("--timeout", type=float, default=10)

    back = sub.add_parser("back", help="press back")
    back.add_argument("target_id")
    back.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(back)

    for name, help_text in (
        ("home", "go to Home"),
        ("recents", "open recent apps"),
        ("notifications", "open notification shade"),
        ("quick-settings", "open quick settings"),
    ):
        command = sub.add_parser(name, help=help_text)
        command.add_argument("target_id")
        command.add_argument("--timeout", type=float, default=10)

    tap = sub.add_parser("tap", help="tap at screen coordinates")
    tap.add_argument("target_id")
    tap.add_argument("x", type=float)
    tap.add_argument("y", type=float)
    tap.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(tap)

    swipe = sub.add_parser("swipe", help="swipe from (startX,startY) to (endX,endY)")
    swipe.add_argument("target_id")
    swipe.add_argument("start_x", type=float)
    swipe.add_argument("start_y", type=float)
    swipe.add_argument("end_x", type=float)
    swipe.add_argument("end_y", type=float)
    swipe.add_argument("--duration-ms", type=int, default=300)
    swipe.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(swipe)

    inp = sub.add_parser("input", help="input text (text is never logged)")
    inp.add_argument("target_id")
    inp.add_argument("text")
    inp.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(inp)
    return parser


def main():
    parser = build_parser()
    args = parser.parse_args()
    if args.base_url:
        os.environ["NAMI_MOBILE_BASE_URL"] = args.base_url
    if args.command_name == "list":
        return list_devices(args)
    if args.command_name == "status":
        return device_status(args)
    if args.command_name in {
        "apps", "launch", "observe", "tap", "swipe", "input", "back",
        "home", "recents", "notifications", "quick-settings",
    }:
        return dispatch(args)
    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    sys.exit(main())
