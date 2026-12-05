"""CLI 单测:动作构造、参数解析、input 不入日志。"""
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import mobile_operator  # noqa: E402
from mobile_operator import _build_action, _compact_observation, _safe_clipboard_response, build_parser  # noqa: E402


def _parse(argv):
    return build_parser().parse_args(argv)


def test_build_action_observe():
    args = _parse(["observe", "dev-1", "--timeout", "20"])
    assert args.command_name == "observe"
    at, fields = _build_action(args)
    assert at == "ui.observe"
    assert fields["timeout"] == 20
    assert fields["includeScreenshot"] is True


def test_build_action_observe_without_screenshot():
    args = _parse(["observe", "dev-1", "--no-screenshot"])
    at, fields = _build_action(args)
    assert at == "ui.observe"
    assert fields["includeScreenshot"] is False


def test_compact_observation_flattens_and_filters_nodes():
    body = {
        "status": "ok",
        "snapshot": {"base64": "large"},
        "result": {
            "snapshotId": "snap-1",
            "package": "com.example",
            "nodes": {
                "className": "root",
                "children": [
                    {"text": "搜索", "viewId": "id/search", "clickable": True, "bounds": {"x1": 1}},
                    {"text": "个人姓名", "viewId": "id/passenger", "bounds": {"x1": 2}},
                    {"text": "", "viewId": "", "children": []},
                ],
            },
        },
    }

    compact = _compact_observation(body, "搜索|search")

    assert compact["result"]["snapshotId"] == "snap-1"
    assert compact["result"]["nodes"] == [
        {"text": "搜索", "viewId": "id/search", "bounds": {"x1": 1}, "clickable": True}
    ]
    assert "snapshot" not in compact


def test_observe_match_implies_compact_output_mode():
    args = _parse(["observe", "dev-1", "--no-screenshot", "--match", "date|city"])
    assert args.compact is False
    assert args.match == "date|city"


def test_build_device_apps_and_launch():
    at, fields = _build_action(_parse(["apps", "dev-1"]))
    assert at == "device.apps"
    at, fields = _build_action(_parse(["launch", "dev-1", "com.tencent.mm"]))
    assert at == "app.launch"
    assert fields["packageName"] == "com.tencent.mm"


def test_build_system_navigation_actions():
    for command, expected in (
        ("home", "ui.home"),
        ("recents", "ui.recents"),
        ("notifications", "ui.notifications"),
        ("quick-settings", "ui.quick_settings"),
    ):
        at, fields = _build_action(_parse([command, "dev-1"]))
        assert at == expected
        assert "snapshotId" not in fields


def test_build_action_tap_requires_snapshot():
    args = _parse(["tap", "dev-1", "100", "200", "--snapshot-id", "snap-1"])
    at, fields = _build_action(args)
    assert at == "ui.tap"
    assert fields["x"] == 100
    assert fields["y"] == 200
    assert fields["snapshotId"] == "snap-1"


def test_build_action_swipe():
    args = _parse(["swipe", "dev-1", "0", "500", "0", "100", "--duration-ms", "250", "--snapshot-id", "s"])
    at, fields = _build_action(args)
    assert at == "ui.swipe"
    assert fields["durationMs"] == 250
    assert fields["endY"] == 100


def test_build_action_input_keeps_text_in_payload():
    args = _parse(["input", "dev-1", "secret-123", "--snapshot-id", "s"])
    at, fields = _build_action(args)
    assert at == "ui.input"
    assert fields["text"] == "secret-123"


def test_clipboard_commands_and_redacted_response():
    at, fields = _build_action(_parse(["clipboard-set", "dev-1", "中文，标点！"]))
    assert at == "ui.clipboard_set" and fields["text"] == "中文，标点！"
    at, fields = _build_action(_parse(["clipboard-clear", "dev-1"]))
    assert at == "ui.clipboard_clear" and "text" not in fields
    redacted = _safe_clipboard_response({"status": "ok", "result": {"changed": True, "text": "中文，标点！"}})
    assert "中文，标点！" not in str(redacted)


def test_clipboard_clear_reports_unchanged_as_failure(monkeypatch, capsys):
    monkeypatch.setattr(mobile_operator, "request_json", lambda *a, **k: (
        200, {"status": "ok", "result": {"changed": False, "text": "secret"}},
    ))
    assert mobile_operator.dispatch(_parse(["clipboard-clear", "dev-1"])) == 1
    assert "secret" not in capsys.readouterr().out


def test_long_press_defaults_and_snapshot():
    at, fields = _build_action(_parse(["long-press", "dev-1", "100", "200", "--snapshot-id", "s"]))
    assert at == "ui.long_press"
    assert fields["durationMs"] == 800
    assert fields["snapshotId"] == "s"


def test_background_is_default_and_foreground_is_opt_in(monkeypatch):
    sent = []

    def request(method, path, body, **kwargs):
        sent.append(body["action"])
        return 200, {"status": "ok", "result": {}}

    monkeypatch.setattr(mobile_operator, "request_json", request)
    monkeypatch.setattr(mobile_operator, "print_json", lambda value: None)
    mobile_operator.dispatch(_parse(["observe", "dev-1"]))
    assert sent[-1]["display"] == "background"
    mobile_operator.dispatch(_parse(["observe", "dev-1", "--foreground"]))
    assert sent[-1]["display"] == "foreground"
    for argv in (
        ["observe", "dev-1", "--background"],
        ["launch", "dev-1", "com.example", "--background"],
        ["tap", "dev-1", "1", "2", "--snapshot-id", "s", "--background"],
        ["home", "dev-1", "--background"],
    ):
        mobile_operator.dispatch(_parse(argv))
        assert sent[-1]["display"] == "background"


def test_handoff_and_release_display_commands():
    at, fields = _build_action(_parse(["take-from-main", "dev-1"]))
    assert at == "app.take_from_main"
    assert "display" not in fields

    at, fields = _build_action(_parse(["handoff-to-main", "dev-1", "com.example"]))
    assert at == "app.handoff_to_main"
    assert fields["packageName"] == "com.example"

    at, fields = _build_action(_parse(["handoff-to-main", "dev-1"]))
    assert at == "app.handoff_to_main"
    assert "packageName" not in fields

    at, fields = _build_action(_parse(["release-display", "dev-1"]))
    assert at == "display.release"


def test_device_status_uses_live_executor_action():
    at, fields = _build_action(_parse(["device-status", "dev-1"]))
    assert at == "device.status"
    assert fields["timeout"] == 10


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
