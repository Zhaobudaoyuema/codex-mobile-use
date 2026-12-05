"""mobile-use 操作者 CLI（v0.9.0 纯后台虚拟屏默认模式）。

通过 Relay 向 Android 执行器下发 status/observe/launch/tap/swipe/input/back 及主屏交接单步动作。
默认所有界面动作均发往后台虚拟屏，不抢占用户主屏。
"""
import argparse
import json
import os
import re
import sys
import uuid
from pathlib import Path
from urllib.parse import quote
from urllib.request import ProxyHandler, Request, build_opener
from urllib.error import HTTPError, URLError

_DIRECT_OPENER = build_opener(ProxyHandler({}))
_PROXY_OPENER = build_opener()

try:
    from .e2e_signer import sign_action as _sign_action
except ImportError:
    from e2e_signer import sign_action as _sign_action

USER_CONFIG_PATH = Path(
    os.environ.get(
        "MOBILE_USE_CONFIG",
        "~/.config/mobile-use/operator.env",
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
        if separator and key in {
            "MOBILE_USE_BASE_URL",
            "MOBILE_USE_OPERATOR_TOKEN",
            "MOBILE_USE_OPERATOR_PRIVATE_KEY",
        }:
            config[key] = value
    return config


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
    return os.environ.get("MOBILE_USE_OPERATOR_TOKEN") or USER_CONFIG.get("MOBILE_USE_OPERATOR_TOKEN")


def operator_private_key():
    return os.environ.get("MOBILE_USE_OPERATOR_PRIVATE_KEY") or USER_CONFIG.get("MOBILE_USE_OPERATOR_PRIVATE_KEY")


def print_json(value):
    print(json.dumps(value, ensure_ascii=False, indent=2))


def new_session_id():
    return f"sess-{uuid.uuid4().hex[:12]}"


def list_devices(args):
    status, body = request_json("GET", "/api/mobile/targets", token=operator_token())
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def device_status(args):
    status, body = request_json("GET", f"/api/mobile/targets/{quote(args.target_id)}", token=operator_token())
    print_json({"status": status, "body": body})
    return 0 if status == 200 else 1


def dispatch(args):
    action_type, action_fields = _build_action(args)
    session_id = args.session_id or new_session_id()
    action = {"type": action_type, "actionId": f"act-{uuid.uuid4().hex[:12]}", "sessionId": session_id}
    action.update(action_fields)
    priv_key = operator_private_key()
    if priv_key:
        action = _sign_action(args.target_id, action, priv_key)
    status, body = request_json(
        "POST",
        "/api/mobile/dispatch",
        {"target_id": args.target_id, "action": action},
        timeout=args.timeout + 10,
        token=operator_token(),
    )
    if args.command_name == "observe" and getattr(args, "som", None):
        body = _render_som_overlay(body, args.som)
    if args.command_name in {"observe", "batch"} and (args.compact or args.match):
        body = _compact_observation(body, args.match)
    if args.command_name in {"clipboard-set", "clipboard-clear"}:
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
    "observe", "launch", "open-url", "tap", "swipe", "long-press", "input", "back", "batch",
    "home", "recents", "notifications", "quick-settings",
    "clipboard-set", "clipboard-clear",
}


def _build_action(args):
    action_type, fields = _build_action_fields(args)
    slot = getattr(args, "slot", None) or os.environ.get("MOBILE_USE_SLOT")
    if slot:
        fields["displaySlot"] = slot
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
    if args.command_name == "observe":
        return "ui.observe", {"timeout": args.timeout, "includeScreenshot": not args.no_screenshot}
    if args.command_name == "apps":
        return "device.apps", {"timeout": args.timeout}
    if args.command_name == "launch":
        return "app.launch", {"timeout": args.timeout, "packageName": args.package_name}
    if args.command_name == "open-url":
        fields = {"timeout": args.timeout, "url": args.url}
        if args.package_name:
            fields["packageName"] = args.package_name
        return "app.open_url", fields
    if args.command_name == "take-from-main":
        return "app.take_from_main", {"timeout": args.timeout}
    if args.command_name == "handoff-to-main":
        fields = {"timeout": args.timeout}
        if args.package_name:
            fields["packageName"] = args.package_name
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
    if args.command_name == "batch":
        steps = json.loads(args.steps)
        fields = {
            "timeout": args.timeout,
            "steps": steps,
            "observeAfter": not args.no_observe,
        }
        if args.snapshot_id:
            fields["snapshotId"] = args.snapshot_id
        return "ui.batch", fields
    raise SystemExit(f"unsupported command: {args.command_name}")


def build_parser():
    parser = argparse.ArgumentParser(description="mobile-use operator (background virtual display default)")
    parser.add_argument("--base-url", default=None, help=f"default: {DEFAULT_BASE_URL}")
    parser.add_argument("--session-id", default=None, help="reuse a session id (default: new per call)")
    parser.add_argument("--slot", default=None, help="virtual display slot name for multi-AI concurrency (e.g. codex, muse; default: default)")
    sub = parser.add_subparsers(dest="command_name", required=True)

    sub.add_parser("list", help="list known devices")

    status = sub.add_parser("status", help="show one device status")
    status.add_argument("target_id")

    executor_status = sub.add_parser("device-status", help="query live executor and background-display status")
    executor_status.add_argument("target_id")
    executor_status.add_argument("--timeout", type=float, default=10)

    def add_snapshot_flag(p):
        p.add_argument("--snapshot-id", default=None, help="snapshotId from last observe (required for act actions)")

    def add_display_flags(p):
        p.add_argument("--background", action="store_true", help="target background virtual display (default in v0.9.0)")
        p.add_argument("--foreground", action="store_true", help="explicitly target foreground display (rejected on headless v0.9.0)")

    observe = sub.add_parser("observe", help="dump sanitized node tree + screenshot from background virtual display")
    observe.add_argument("target_id")
    observe.add_argument("--timeout", type=float, default=15)
    observe.add_argument("--no-screenshot", action="store_true", help="return node tree only")
    observe.add_argument("--compact", action="store_true", help="flatten useful nodes and omit screenshot data")
    observe.add_argument("--match", default=None, help="compact nodes matching this case-insensitive regex")
    observe.add_argument("--som", default=None, help="save Set-of-Marks numbered screenshot to this path and return somElements map")
    add_display_flags(observe)

    apps = sub.add_parser("apps", help="list installed and launchable apps")
    apps.add_argument("target_id")
    apps.add_argument("--timeout", type=float, default=15)

    launch = sub.add_parser("launch", help="launch an app on the background virtual display")
    launch.add_argument("target_id")
    launch.add_argument("package_name")
    launch.add_argument("--timeout", type=float, default=10)
    add_display_flags(launch)

    open_url = sub.add_parser("open-url", help="open a URL or app DeepLink scheme directly on the background virtual display")
    open_url.add_argument("target_id")
    open_url.add_argument("url")
    open_url.add_argument("--package-name", default=None, help="optional target package name")
    open_url.add_argument("--timeout", type=float, default=10)
    add_display_flags(open_url)

    take = sub.add_parser("take-from-main", help="move user's topmost main-screen app into the background virtual display")
    take.add_argument("target_id")
    take.add_argument("--timeout", type=float, default=10)

    handoff = sub.add_parser("handoff-to-main", help="move background virtual display app back to the main screen for user takeover")
    handoff.add_argument("target_id")
    handoff.add_argument("package_name", nargs="?", default=None)
    handoff.add_argument("--timeout", type=float, default=10)

    release = sub.add_parser("release-display", help="immediately destroy the active background virtual display and restore muted audio")
    release.add_argument("target_id")
    release.add_argument("--timeout", type=float, default=10)

    back = sub.add_parser("back", help="press back on background virtual display")
    back.add_argument("target_id")
    back.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(back)
    add_display_flags(back)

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
    add_display_flags(tap)

    swipe = sub.add_parser("swipe", help="swipe from (startX,startY) to (endX,endY)")
    swipe.add_argument("target_id")
    swipe.add_argument("start_x", type=float)
    swipe.add_argument("start_y", type=float)
    swipe.add_argument("end_x", type=float)
    swipe.add_argument("end_y", type=float)
    swipe.add_argument("--duration-ms", type=int, default=300)
    swipe.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(swipe)
    add_display_flags(swipe)

    long_press = sub.add_parser("long-press", help="long press coordinates on background virtual display")
    long_press.add_argument("target_id")
    long_press.add_argument("x", type=float)
    long_press.add_argument("y", type=float)
    long_press.add_argument("--duration-ms", type=int, default=800)
    long_press.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(long_press)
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
    inp.add_argument("--timeout", type=float, default=10)
    add_snapshot_flag(inp)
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
    return parser


def main():
    parser = build_parser()
    args = parser.parse_args()
    if args.base_url:
        os.environ["MOBILE_USE_BASE_URL"] = args.base_url
    if args.command_name == "list":
        return list_devices(args)
    if args.command_name == "status":
        return device_status(args)
    if args.command_name in {
        "device-status", "apps", "launch", "open-url", "take-from-main", "handoff-to-main", "release-display",
        "observe", "tap", "swipe", "long-press", "input", "batch",
        "clipboard-set", "clipboard-clear", "back",
        "home", "recents", "notifications", "quick-settings",
    }:
        return dispatch(args)
    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    sys.exit(main())
