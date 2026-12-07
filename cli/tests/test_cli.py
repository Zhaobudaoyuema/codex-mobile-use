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


def test_shortcut_save_list_run_and_delete(tmp_path, monkeypatch, capsys):
    playbooks = tmp_path / "playbooks.json"
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(playbooks))

    steps_json = '[{"action":"launch","packageName":"com.example"},{"action":"input","text":"{{query}}"}]'
    assert mobile_operator.shortcut_save(
        _parse(["shortcut-save", "search_demo", "--steps", steps_json, "--package-name", "com.example", "--description", "Demo search"])
    ) == 0
    capsys.readouterr()

    assert mobile_operator.shortcut_list(_parse(["shortcut-list", "--package-name", "com.example"])) == 0
    assert "search_demo" in capsys.readouterr().out

    at, fields = _build_action(_parse(["shortcut-run", "dev-1", "search_demo", "--var", "query=hello"]))
    assert at == "ui.batch"
    assert fields["display"] == "background"
    assert fields["steps"][1]["text"] == "hello"

    with pytest.raises(SystemExit):
        _build_action(_parse(["shortcut-run", "dev-1", "search_demo"]))

    assert mobile_operator.shortcut_delete(_parse(["shortcut-delete", "search_demo"])) == 0


def test_tips_crud_and_auto_surface_on_observe(tmp_path, monkeypatch, capsys):
    playbooks = tmp_path / "playbooks.json"
    state_file = tmp_path / "loop_state.json"
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(playbooks))
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(state_file))

    assert mobile_operator.tip_add(_parse(["tip-add", "com.demo.app", "首页先关开屏广告"])) == 0
    assert mobile_operator.tip_add(_parse(["tip-add", "com.demo.app", "首页先关开屏广告"])) == 0  # dedup
    capsys.readouterr()

    monkeypatch.setattr(
        mobile_operator,
        "request_json",
        lambda *a, **k: (200, {"status": "ok", "result": {"package": "com.demo.app", "nodes": [{"text": "首页"}]}}),
    )
    assert mobile_operator.dispatch(_parse(["observe", "dev-1", "--no-screenshot"])) == 0
    out = capsys.readouterr().out
    assert "首页先关开屏广告" in out

    assert mobile_operator.tip_delete(_parse(["tip-delete", "com.demo.app", "1"])) == 0
    assert mobile_operator.tip_delete(_parse(["tip-delete", "com.demo.app", "1"])) == 1


def test_loop_guard_detects_stagnant_screen_and_resets_per_slot(tmp_path, monkeypatch, capsys):
    import json
    state_file = tmp_path / "loop_state.json"
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(state_file))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))

    same_page = lambda *a, **k: (
        200,
        {"status": "ok", "result": {"package": "com.demo", "nodes": [{"text": "静止页", "clickable": True, "bounds": {"x1": 0, "y1": 0, "x2": 100, "y2": 50}}]}},
    )
    monkeypatch.setattr(mobile_operator, "request_json", same_page)

    # Turn 1: initial observe
    mobile_operator.dispatch(_parse(["--slot", "alpha", "observe", "dev-1", "--no-screenshot"]))
    r1 = json.loads(capsys.readouterr().out)["body"]["result"]
    assert r1["unchangedStreak"] == 0
    assert "screenChanged" not in r1
    assert "stagnantWarning" not in r1

    # Turn 2: unchanged once
    mobile_operator.dispatch(_parse(["--slot", "alpha", "observe", "dev-1", "--no-screenshot"]))
    r2 = json.loads(capsys.readouterr().out)["body"]["result"]
    assert r2["screenChanged"] is False
    assert r2["unchangedStreak"] == 1
    assert "stagnantWarning" not in r2

    # Turn 3: unchanged twice -> stagnantWarning fires
    mobile_operator.dispatch(_parse(["--slot", "alpha", "observe", "dev-1", "--no-screenshot"]))
    r3 = json.loads(capsys.readouterr().out)["body"]["result"]
    assert r3["screenChanged"] is False
    assert r3["unchangedStreak"] == 2
    assert "stagnantWarning" in r3

    # Different slot is isolated
    mobile_operator.dispatch(_parse(["--slot", "beta", "observe", "dev-1", "--no-screenshot"]))
    rb = json.loads(capsys.readouterr().out)["body"]["result"]
    assert rb["unchangedStreak"] == 0
    assert "stagnantWarning" not in rb

    # release-display resets alpha
    mobile_operator.dispatch(_parse(["--slot", "alpha", "release-display", "dev-1"]))
    capsys.readouterr()
    mobile_operator.dispatch(_parse(["--slot", "alpha", "observe", "dev-1", "--no-screenshot"]))
    r4 = json.loads(capsys.readouterr().out)["body"]["result"]
    assert r4["unchangedStreak"] == 0


def test_v012_action_builders_observe_after_key_wait_scroll_crop():
    # --observe on tap + --compact
    at, fields = _build_action(_parse(["tap", "dev-1", "10", "20", "--snapshot-id", "s1", "--observe", "--compact"]))
    assert at == "ui.tap"
    assert fields["observeAfter"] is True
    assert fields["pruned"] is True

    # input --clear --submit --observe
    at, fields = _build_action(_parse(["input", "dev-1", "手机", "--clear", "--submit", "--observe", "--snapshot-id", "s1"]))
    assert at == "ui.input"
    assert fields["clear"] is True
    assert fields["submit"] is True
    assert fields["observeAfter"] is True

    # key name & keyCode
    at, fields = _build_action(_parse(["key", "dev-1", "enter", "--observe"]))
    assert at == "ui.key"
    assert fields["key"] == "enter"
    assert fields["observeAfter"] is True
    at, fields = _build_action(_parse(["key", "dev-1", "66"]))
    assert fields["keyCode"] == 66

    # wait-for & scroll-to
    at, fields = _build_action(_parse(["wait-for", "dev-1", "--match-text", "账单", "--wait-ms", "6000"]))
    assert at == "ui.wait_for"
    assert fields["matchText"] == "账单"
    assert fields["timeoutMs"] == 6000
    assert fields["observeAfter"] is True

    at, fields = _build_action(_parse(["scroll-to", "dev-1", "--match-text", "关于本机", "--direction", "up", "--max-swipes", "4"]))
    assert at == "ui.scroll_to"
    assert fields["direction"] == "up"
    assert fields["maxSwipes"] == 4

    # observe --crop --max-dim --quality --compact
    at, fields = _build_action(_parse(["observe", "dev-1", "--crop", "10,20,300,400", "--max-dim", "960", "--quality", "80", "--compact"]))
    assert at == "ui.observe"
    assert fields["pruned"] is True
    assert fields["crop"] == {"x1": 10, "y1": 20, "x2": 300, "y2": 400}
    assert fields["maxDimension"] == 960
    assert fields["quality"] == 80


def test_tap_id_double_tap_and_app_alias(tmp_path, monkeypatch, capsys):
    state_file = tmp_path / "loop_state.json"
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(state_file))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))

    # Chinese App alias resolution
    at, fields = _build_action(_parse(["launch", "dev-1", "闲鱼"]))
    assert at == "app.launch"
    assert fields["packageName"] == "com.taobao.idlefish"

    at, fields = _build_action(_parse(["launch", "dev-1", "NekoBox"]))
    assert fields["packageName"] == "moe.nb4a"

    # double-tap
    at, fields = _build_action(_parse(["double-tap", "dev-1", "500", "800", "--snapshot-id", "s2", "--observe"]))
    assert at == "ui.double_tap"
    assert fields["x"] == 500
    assert fields["y"] == 800
    assert fields["observeAfter"] is True

    # observe caches elements & snapshotId -> tap-id resolves directly
    monkeypatch.setattr(
        mobile_operator,
        "request_json",
        lambda *a, **k: (
            200,
            {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-cached-9",
                    "package": "com.taobao.idlefish",
                    "nodes": [{"text": "搜索"}],
                    "elements": [{"id": 7, "cx": 333, "cy": 444, "label": "搜索"}],
                },
            },
        ),
    )
    assert mobile_operator.dispatch(_parse(["observe", "dev-1", "--no-screenshot"])) == 0
    capsys.readouterr()

    at, fields = _build_action(_parse(["tap-id", "dev-1", "7", "--observe"]))
    assert at == "ui.tap"
    assert fields["snapshotId"] == "snap-cached-9"
    assert fields["x"] == 333.0
    assert fields["y"] == 444.0
    assert fields["targetLabel"] == "搜索"
    assert fields["observeAfter"] is True


def test_shortcut_auto_draft_and_circuit_breaker(tmp_path, monkeypatch, capsys):
    import json
    pb = tmp_path / "playbooks.json"
    st = tmp_path / "loop_state.json"
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(pb))
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(st))

    ok_resp = lambda *a, **k: (200, {"status": "ok", "result": {"package": "com.sankuai.meituan", "changed": True}})
    monkeypatch.setattr(mobile_operator, "request_json", ok_resp)

    mobile_operator.dispatch(_parse(["launch", "dev-1", "美团"]))
    mobile_operator.dispatch(_parse(["tap", "dev-1", "100", "200", "--snapshot-id", "s1"]))
    mobile_operator.dispatch(_parse(["input", "dev-1", "奶茶", "--snapshot-id", "s2", "--submit"]))
    mobile_operator.dispatch(_parse(["tap", "dev-1", "300", "400", "--snapshot-id", "s3"]))
    capsys.readouterr()

    mobile_operator.dispatch(_parse(["release-display", "dev-1"]))
    rel_out = json.loads(capsys.readouterr().out)["body"]["result"]
    draft = rel_out.get("draftCreated")
    assert draft is not None
    assert draft["stepCount"] == 3
    assert draft["steps"][1]["text"] == "{{input_1}}"

    assert mobile_operator.shortcut_accept(_parse(["shortcut-accept", draft["draftId"], "--name", "order-tea"])) == 0
    capsys.readouterr()

    fail_resp = lambda *a, **k: (200, {"status": "error", "error": {"code": "exec_failed", "message": "not found"}})
    monkeypatch.setattr(mobile_operator, "request_json", fail_resp)
    for _ in range(3):
        capsys.readouterr()
        mobile_operator.dispatch(_parse(["shortcut-run", "dev-1", "order-tea", "--var", "input_1=瑞幸"]))
    last_out = json.loads(capsys.readouterr().out)["body"]
    assert last_out["error"].get("shortcutTripped") is True

    try:
        _build_action(_parse(["shortcut-run", "dev-1", "order-tea", "--var", "input_1=瑞幸"]))
        assert False, "expected SystemExit for tripped shortcut"
    except SystemExit as exc:
        assert "tripped/disabled" in str(exc)

    assert mobile_operator.shortcut_reset(_parse(["shortcut-reset", "order-tea"])) == 0
    capsys.readouterr()
    at, _ = _build_action(_parse(["shortcut-run", "dev-1", "order-tea", "--var", "input_1=瑞幸"]))
    assert at == "ui.batch"


def test_handoff_wait_auto_resumes_and_vision_fallback_saves_file(tmp_path, monkeypatch, capsys):
    import base64
    import json
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(tmp_path / "loop_state.json"))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: None)

    calls = []

    def fake_request(method, path, body=None, **kwargs):
        act = body["action"]
        calls.append(act["type"])
        if act["type"] == "app.handoff_to_main":
            assert act["reason"] == "请完成滑块"
            return 200, {"status": "ok", "result": {"changed": True, "takeoverId": "tk-abc123", "displaySlot": "cloud"}}
        if act["type"] == "device.status":
            return 200, {"status": "ok", "result": {"background": {"lastReturnedTakeoverId": "tk-abc123"}}}
        if act["type"] == "ui.observe":
            return 200, {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-after-tk",
                    "package": "com.ct.client",
                    "nodes": [{"text": "本月账单 88.00 元"}],
                    "visionFallback": True,
                    "screenshot": {"base64": base64.b64encode(b"fakejpg").decode("ascii")},
                },
            }
        raise AssertionError(f"unexpected action: {act}")

    monkeypatch.setattr(mobile_operator, "request_json", fake_request)
    rc = mobile_operator.dispatch(
        _parse(["--slot", "cloud", "handoff-to-main", "dev-1", "--wait", "--reason", "请完成滑块", "--compact"])
    )
    assert rc == 0
    assert calls == ["app.handoff_to_main", "device.status", "ui.observe"]
    out = json.loads(capsys.readouterr().out)["body"]["result"]
    assert out["takeoverReturned"] is True
    assert out["snapshotId"] == "snap-after-tk"
    assert "screenshot" not in out
    assert out["screenshotPath"].endswith("mobile-use-vision-cloud.jpg")
    assert "visionHint" in out


def test_request_authed_json_retries_on_invalid_access_token_after_relay_restart(monkeypatch):
    """When Relay restarts and clears old access tokens, CLI should force-refresh and retry transparently."""
    seen_tokens = []
    refresh_calls = []

    monkeypatch.setattr(
        mobile_operator,
        "USER_CONFIG",
        {
            "MOBILE_USE_CLIENT_ID": "cli-muse-1",
            "MOBILE_USE_OPERATOR_TOKEN": "mba_stale_token",
            "MOBILE_USE_REFRESH_TOKEN": "mbr_keep_token",
            "MOBILE_USE_OPERATOR_PRIVATE_KEY": "a" * 64,
            "MOBILE_USE_ACCESS_EXPIRES_AT": str(int(mobile_operator.time.time()) + 3600),
        },
    )

    def fake_refresh(force=False):
        refresh_calls.append(force)
        if force:
            mobile_operator.USER_CONFIG["MOBILE_USE_OPERATOR_TOKEN"] = "mba_healed_token"
            return True
        return False

    def fake_request(method, path, body=None, timeout=30, token=None):
        seen_tokens.append((method, path, token))
        if token == "mba_stale_token":
            return 401, {"detail": {"code": "invalid_access_token", "message": "not recognized"}}
        return 200, {"targets": [{"id": "dev-1"}]}

    monkeypatch.setattr(mobile_operator, "_maybe_refresh_access_token", fake_refresh)
    monkeypatch.setattr(mobile_operator, "request_json", fake_request)

    status, body = mobile_operator._request_authed_json("GET", "/api/mobile/targets")
    assert status == 200
    assert body == {"targets": [{"id": "dev-1"}]}
    assert True in refresh_calls
    assert seen_tokens == [
        ("GET", "/api/mobile/targets", "mba_stale_token"),
        ("GET", "/api/mobile/targets", "mba_healed_token"),
    ]


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
