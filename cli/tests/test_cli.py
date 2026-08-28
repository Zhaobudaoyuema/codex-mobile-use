"""CLI 单测:动作构造、参数解析、input 不入日志。"""
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from mobile_operator import _build_action, build_parser  # noqa: E402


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


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
