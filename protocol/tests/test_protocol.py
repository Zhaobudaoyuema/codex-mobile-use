"""protocol 单测:序列化往返、动作校验、错误模型、脱敏。"""
import pytest

from protocol import ActionType, ErrorCode, build_action, build_error, build_result
from protocol.protocol import (
    redact_input_text,
    redact_node_tree,
    validate_action,
)


def _base(action_type, **fields):
    a = {
        "type": action_type,
        "actionId": "act-1",
        "sessionId": "sess-1",
        "timeout": 10,
    }
    a.update(fields)
    return a


def test_device_status_valid():
    assert validate_action(_base(ActionType.DEVICE_STATUS)) == {}


def test_observe_does_not_require_snapshot():
    assert validate_action(_base(ActionType.UI_OBSERVE)) == {}
    assert validate_action(_base(ActionType.UI_OBSERVE, includeScreenshot=False)) == {}


def test_device_apps_and_system_actions_are_valid_without_snapshot():
    assert validate_action(_base(ActionType.DEVICE_APPS)) == {}
    assert validate_action(_base(ActionType.APP_TAKE_FROM_MAIN)) == {}
    assert validate_action(_base(ActionType.APP_HANDOFF_TO_MAIN)) == {}
    assert validate_action(_base(ActionType.APP_HANDOFF_TO_MAIN, packageName="com.example")) == {}
    assert validate_action(_base(ActionType.DISPLAY_RELEASE)) == {}
    assert validate_action(_base(ActionType.UI_HOME)) == {}
    assert validate_action(_base(ActionType.UI_RECENTS)) == {}
    assert validate_action(_base(ActionType.UI_NOTIFICATIONS)) == {}
    assert validate_action(_base(ActionType.UI_QUICK_SETTINGS)) == {}


def test_app_launch_requires_package_name():
    assert validate_action(_base(ActionType.APP_LAUNCH, packageName="com.tencent.mm")) == {}
    assert validate_action(_base(ActionType.APP_LAUNCH))["code"] == ErrorCode.INVALID_ACTION


def test_tap_requires_snapshot_and_coords():
    err = validate_action(_base(ActionType.UI_TAP, x=100, y=200))
    assert err["code"] == ErrorCode.MISSING_SNAPSHOT
    ok = validate_action(_base(ActionType.UI_TAP, x=100, y=200, snapshotId="snap-1"))
    assert ok == {}


def test_swipe_requires_coords():
    err = validate_action(
        _base(ActionType.UI_SWIPE, startX=0, startY=0, endX=0, endY=100, snapshotId="s")
    )
    assert err == {}


def test_input_requires_text():
    err = validate_action(_base(ActionType.UI_INPUT, snapshotId="s"))
    assert err["code"] == ErrorCode.INVALID_ACTION


def test_clipboard_and_long_press_validation_never_echoes_text():
    secret = "中文，标点！"
    assert validate_action(_base(ActionType.UI_CLIPBOARD_SET, text=secret)) == {}
    assert validate_action(_base(ActionType.UI_CLIPBOARD_CLEAR)) == {}
    assert secret not in str(validate_action(_base(ActionType.UI_CLIPBOARD_SET, text=secret * 10000)))
    assert validate_action(_base(ActionType.UI_LONG_PRESS, x=1, y=2))["code"] == ErrorCode.MISSING_SNAPSHOT
    assert validate_action(_base(ActionType.UI_LONG_PRESS, x=1, y=2, snapshotId="s", durationMs=800)) == {}
    assert validate_action(_base(ActionType.UI_LONG_PRESS, x=1, y=2, snapshotId="s", durationMs=2001))["code"] == ErrorCode.INVALID_ACTION


def test_display_target_is_optional_and_strict():
    assert "display" not in _base(ActionType.UI_OBSERVE)
    assert validate_action(_base(ActionType.UI_OBSERVE, display="background")) == {}
    assert validate_action(_base(ActionType.UI_OBSERVE, display="main"))["code"] == ErrorCode.INVALID_ACTION
    assert validate_action(_base(ActionType.UI_OBSERVE, display=None))["code"] == ErrorCode.INVALID_ACTION


def test_unknown_action():
    err = validate_action(_base("ui.launch"))
    assert err["code"] == ErrorCode.UNKNOWN_ACTION


def test_missing_action_id():
    err = validate_action({"type": ActionType.DEVICE_STATUS, "sessionId": "s", "timeout": 10})
    assert err["code"] == ErrorCode.INVALID_ACTION


def test_timeout_range():
    err = validate_action(_base(ActionType.DEVICE_STATUS, timeout=0.5))
    assert err["code"] == ErrorCode.INVALID_ACTION
    err = validate_action(_base(ActionType.DEVICE_STATUS, timeout=9999))
    assert err["code"] == ErrorCode.INVALID_ACTION


def test_build_action_roundtrip():
    a = build_action(
        ActionType.UI_TAP,
        "act-9",
        "sess-9",
        timeout=15,
        snapshot_id="snap-9",
        x=10,
        y=20,
    )
    assert a["type"] == ActionType.UI_TAP
    assert a["snapshotId"] == "snap-9"
    assert validate_action(a) == {}


def test_build_result_and_error():
    r = build_result("a", "s", result={"code": "x"})
    assert r["status"] == ErrorCode.OK
    e = build_error("a", "s", ErrorCode.STALE_REF, "node gone")
    assert e["status"] == "error"
    assert e["error"]["code"] == ErrorCode.STALE_REF


def test_redact_password_node():
    tree = {
        "package": "com.x",
        "text": "root",
        "children": [
            {
                "className": "EditText",
                "isPassword": True,
                "text": "hunter2",
                "hint": "enter password",
                "viewId": "com.x:id/pwd",
                "children": [{"text": "SECRET", "children": []}],
            }
        ],
    }
    out = redact_node_tree(tree)
    child = out["children"][0]
    assert child["text"] == "[REDACTED]"
    assert child["hint"] == "[REDACTED]"
    assert child["children"][0]["text"] == "[REDACTED]"
    # 原始入参未被修改
    assert tree["children"][0]["text"] == "hunter2"


def test_redact_otp_keyword():
    tree = {"text": "root", "children": [{"text": "短信验证码：123456", "children": []}]}
    out = redact_node_tree(tree)
    assert out["children"][0]["text"] == "[REDACTED]"


def test_redact_non_sensitive_untouched():
    tree = {"text": "root", "viewId": "com.x:id/nav", "children": [{"text": "首页", "children": []}]}
    out = redact_node_tree(tree)
    assert out["children"][0]["text"] == "首页"


def test_redact_input_text_no_plaintext():
    fingerprint = redact_input_text("my-secret-password-123")
    assert "my-secret-password-123" not in fingerprint
    assert fingerprint.startswith("input[len=")


if __name__ == "__main__":
    import sys

    sys.exit(pytest.main([__file__, "-v"]))


@pytest.mark.parametrize("number", ["110", "119", "120", "10086", "95555", "4008888888", "8000000000",
                                    "+12125550123", "16812345678", "008613800000000", "13800000000,1",
                                    "*21*13800000000#", "13800000000\n", "01016812345", 13800000000])
def test_reject_nonordinary_calls(number):
    assert validate_action(_base("call.dial", taskKey="a"*32, userDirected=True, goal="test", number=number))


def test_call_payload():
    a = _base("call.dial", taskKey="a"*32, userDirected=True, goal="test", number="01088880000")
    assert not validate_action(a)
    for k, v in (("taskKey", None), ("userDirected", 1), ("goal", " "), ("goal", "😄"*251)):
        assert validate_action(dict(a, **{k: v}))
    assert not validate_action(_base("call.status", taskKey="0"*32))
    assert validate_action(_base("call.end"))


def test_voice_is_a_separate_directed_change():
    change = _base("call.voice", taskKey="a"*32, userDirected=True, voice="owner", ownerVoice="S_example")
    assert not validate_action(change)
    for extra in (dict(number="13800000000"), dict(goal="test"), dict(userDirected=False), dict(voice="vivi"),
                  dict(ownerVoice="S_bad\n"), dict(ownerVoice=12), dict(voice=None)):
        assert validate_action(dict(change, **extra))
    dial = _base("call.dial", taskKey="a"*32, userDirected=True, number="13800000000", goal="test")
    for voice in ("vivi", "owner"):
        assert not validate_action(dict(dial, voice=voice))
    assert validate_action(dict(dial, ownerVoice="S_example"))
    assert validate_action(dict(dial, voice="S_example"))
    assert validate_action(_base("call.status", taskKey="a"*32, voice="owner"))


def test_voice_tuning_is_bounded_and_task_scoped():
    change = _base("call.voice", taskKey="a"*32, userDirected=True)
    assert validate_action(change)
    for field in ("speedPct", "volumePct"):
        for value in (50, 100, 150, 200):
            assert not validate_action(dict(change, **{field: value}))
        for value in (None, 49, 201, True, 100.0, "150", {}, []):
            assert validate_action(dict(change, **{field: value}))
        tuned = dict(change, **{field: 150})
        assert validate_action(dict(tuned, userDirected=False))
        for kind in ("call.status", "call.end"):
            assert validate_action(dict(tuned, type=kind))
        assert not validate_action(dict(tuned, type="call.dial", number="13800000000", goal="聊天"))
