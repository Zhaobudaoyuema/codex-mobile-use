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


def test_background_actions_are_opt_in_and_legacy_shape_is_unchanged(monkeypatch):
    sent = []

    def request(method, path, body, **kwargs):
        sent.append(body["action"])
        return 200, {"status": "ok", "result": {}}

    monkeypatch.setattr(mobile_operator, "request_json", request)
    monkeypatch.setattr(mobile_operator, "print_json", lambda value: None)
    mobile_operator.dispatch(_parse(["observe", "dev-1"]))
    assert "display" not in sent[-1]
    for argv in (
        ["observe", "dev-1", "--background"],
        ["launch", "dev-1", "com.example", "--background"],
        ["tap", "dev-1", "1", "2", "--snapshot-id", "s", "--background"],
        ["home", "dev-1", "--background"],
    ):
        mobile_operator.dispatch(_parse(argv))
        assert sent[-1]["display"] == "background"


def test_device_status_uses_live_executor_action():
    at, fields = _build_action(_parse(["device-status", "dev-1"]))
    assert at == "device.status"
    assert fields["timeout"] == 10


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))


def test_sms_wait_captures_cursor_and_uses_token(monkeypatch, capsys):
    calls = []
    def request(method, path, **kwargs):
        calls.append((path, kwargs))
        return (200, {'cursor':'epoch:7'}) if path.endswith('/status') else (200, {'events':[], 'next_cursor':'epoch:7'})
    monkeypatch.setattr(mobile_operator, 'operator_token', lambda: 'test-only')
    monkeypatch.setattr(mobile_operator, 'request_json', request)
    assert mobile_operator.sms_command(_parse(['sms-wait', 'dev-1', '--timeout', '2'])) == 0
    assert len(calls) == 2
    assert 'after=epoch%3A7' in calls[1][0]
    assert 'include_test=false' in calls[1][0]
    assert all(call[1]['token'] == 'test-only' for call in calls)
    assert 'test-only' not in capsys.readouterr().out


def test_sms_wait_explicit_cursor_does_not_skip_events(monkeypatch):
    calls = []
    monkeypatch.setattr(mobile_operator, 'operator_token', lambda: 'test-only')
    def request(method, path, **kwargs):
        calls.append(path)
        return 200, {'events':[]}
    monkeypatch.setattr(mobile_operator, 'request_json', request)
    assert mobile_operator.sms_command(_parse(['sms-wait','dev-1','--after','epoch:1','--sender','10690'])) == 0
    assert len(calls) == 1
    assert 'after=epoch%3A1' in calls[0] and 'sender=10690' in calls[0]


def test_live_sms_diagnostic_is_read_only_and_not_cached_server_status():
    args = _parse(['sms-diagnostics', 'dev-1'])
    at, fields = _build_action(args)
    assert at == 'device.status'
    assert 'snapshotId' not in fields


def test_live_sms_diagnostic_requires_instrumented_app(monkeypatch, capsys):
    monkeypatch.setattr(mobile_operator, 'request_json', lambda *a, **k: (200, {'status':'ok','result':{'connected':True}}))
    assert mobile_operator.dispatch(_parse(['sms-diagnostics','dev-1'])) == 1
    assert 'live_sms_diagnostics_unavailable' in capsys.readouterr().out


def test_live_sms_diagnostic_outputs_only_diagnostics(monkeypatch, capsys):
    monkeypatch.setattr(mobile_operator, 'request_json', lambda *a, **k: (200, {'status':'ok','result':{'currentPackage':'unrelated-package', 'smsDiagnostics':{'captured_at':1, 'broadcast_count':0}}}))
    assert mobile_operator.dispatch(_parse(['sms-diagnostics','dev-1'])) == 0
    out=capsys.readouterr().out
    assert 'broadcast_count' in out and 'unrelated-package' not in out
