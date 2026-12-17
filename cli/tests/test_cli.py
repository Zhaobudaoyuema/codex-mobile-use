"""CLI 单测:动作构造、参数解析、input 不入日志。"""
import os
import sys

import pytest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import mobile_operator  # noqa: E402
from mobile_operator import _build_action, _compact_observation, _safe_clipboard_response, build_parser  # noqa: E402


@pytest.fixture(autouse=True)
def isolated_mobile_config(monkeypatch, tmp_path):
    monkeypatch.setattr(mobile_operator, "USER_CONFIG", {})
    monkeypatch.setenv("MOBILE_USE_NO_AUTO_UPDATE", "1")
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(tmp_path / "state.json"))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))
    for key in (*mobile_operator._THREAD_KEYS, "MOBILE_USE_TASK_ID", "MOBILE_USE_SLOT", "MOBILE_USE_OPERATOR_TOKEN", "MOBILE_USE_OPERATOR_PRIVATE_KEY",
                "MOBILE_USE_CLIENT_ID", "MOBILE_USE_DEFAULT_DEVICE_ID", "MOBILE_USE_NO_MEMORY_SYNC"):
        monkeypatch.delenv(key, raising=False)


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

    mobile_operator.dispatch(_parse(["release-display", "dev-1", "--outcome", "done"]))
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


def test_slot_collision_guard_blocks_clobbering_other_active_app(tmp_path, monkeypatch, capsys):
    import json
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(tmp_path / "loop_state.json"))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")
    monkeypatch.setattr(mobile_operator, "USER_CONFIG", {"MOBILE_USE_SLOT": "cloud"})

    dispatched = []

    def fake_request(method, path, body=None, **kwargs):
        act = body["action"]
        dispatched.append((act.get("displaySlot"), act["type"], act.get("packageName")))
        return 200, {
            "status": "ok",
            "result": {
                "snapshotId": "snap-1",
                "package": act.get("packageName", "com.sankuai.meituan"),
                "nodes": [{"text": "美团外卖"}],
            },
        }

    monkeypatch.setattr(mobile_operator, "request_json", fake_request)

    # 1. Task 1 launches Meituan in default slot 'cloud'
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "美团", "--observe", "--compact"])) == 0
    capsys.readouterr()

    # 2. Concurrent Task 2 launches Taobao without --slot -> blocked with clear suggestion!
    rc = mobile_operator.dispatch(_parse(["launch", "dev-1", "淘宝", "--observe", "--compact"]))
    assert rc == 1
    err_out = json.loads(capsys.readouterr().out)
    assert err_out["status"] == 409
    assert err_out["body"]["error"]["code"] == "slot_busy_other_app"
    assert err_out["body"]["error"]["suggestedSlot"] == "taobao"
    assert len(dispatched) == 1  # never touched phone!

    # 3. Same app in default slot is still allowed (hot-switch reuse)
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "美团", "--observe", "--compact"])) == 0
    capsys.readouterr()

    # 4. Task 2 with explicit --slot taobao succeeds on a parallel display
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "launch", "dev-1", "淘宝", "--observe", "--compact"])) == 0
    capsys.readouterr()
    assert dispatched[-1] == ("taobao", "app.launch", "com.taobao.taobao")

    # 5. Explicit --force-slot allows intentionally replacing default slot
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "淘宝", "--force-slot", "--observe", "--compact"])) == 0
    assert dispatched[-1] == ("cloud", "app.launch", "com.taobao.taobao")


def test_semantic_route_denoise_lesson_and_relay_memory_sync(tmp_path, monkeypatch, capsys):
    import json
    monkeypatch.setenv("MOBILE_USE_STATE_FILE", str(tmp_path / "loop_state.json"))
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "playbooks.json"))
    monkeypatch.delenv("MOBILE_USE_NO_MEMORY_SYNC", raising=False)
    monkeypatch.setattr(
        mobile_operator,
        "USER_CONFIG",
        {"MOBILE_USE_OPERATOR_TOKEN": "mba_test", "MOBILE_USE_SLOT": "taobao"},
    )

    remote_memory = {"apps": {}}

    def fake_request(method, path, body=None, **kwargs):
        if path == "/api/mobile/memory/dev-1":
            if method == "GET":
                return 200, {"target_id": "dev-1", "updatedAt": 100, "apps": remote_memory["apps"]}
            if method == "POST":
                remote_memory["apps"].update(body.get("apps") or {})
                return 200, {"status": "ok", "target_id": "dev-1", "updatedAt": 200, "apps": remote_memory["apps"]}
        act = body["action"]
        if act["type"] == "app.launch":
            return 200, {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-home",
                    "package": "com.taobao.taobao",
                    "nodes": [
                        {"text": "我的淘宝", "clickable": True, "bounds": {"x1": 650, "y1": 1620, "x2": 800, "y2": 1750}},
                        {"text": "广告弹窗", "clickable": True, "bounds": {"x1": 100, "y1": 400, "x2": 500, "y2": 700}},
                    ],
                },
            }
        if act["type"] == "ui.tap" and act["x"] == 720:
            return 200, {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-mine",
                    "package": "com.taobao.taobao",
                    "nodes": [
                        {"text": "待发货", "clickable": True, "bounds": {"x1": 200, "y1": 880, "x2": 320, "y2": 980}},
                        {"text": "广告弹窗", "clickable": True, "bounds": {"x1": 100, "y1": 400, "x2": 500, "y2": 700}},
                    ],
                },
            }
        if act["type"] == "ui.tap" and act["x"] == 250 and act["y"] == 500:
            return 200, {
                "status": "ok",
                "result": {"snapshotId": "snap-ad", "package": "com.taobao.taobao", "nodes": [{"text": "广告页"}]},
            }
        if act["type"] == "ui.back":
            return 200, {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-mine2",
                    "package": "com.taobao.taobao",
                    "nodes": [{"text": "待发货", "clickable": True, "bounds": {"x1": 200, "y1": 880, "x2": 320, "y2": 980}}],
                },
            }
        if act["type"] == "ui.tap" and act["x"] == 260 and act["y"] == 930:
            return 200, {
                "status": "ok",
                "result": {
                    "snapshotId": "snap-orders",
                    "package": "com.taobao.taobao",
                    "nodes": [{"text": "配料表详情"}],
                    "visionFallback": True,
                },
            }
        if act["type"] == "display.release":
            return 200, {"status": "ok", "result": {"released": True}}
        raise AssertionError(f"unexpected request: {method} {path} {body}")

    monkeypatch.setattr(mobile_operator, "request_json", fake_request)

    # Execute: launch -> tap 我的淘宝 -> misclick 广告弹窗 -> back (denoised!) -> tap 待发货 (triggers visionFallback) -> release with --lesson
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "launch", "dev-1", "淘宝", "--observe", "--compact"])) == 0
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "tap", "dev-1", "720", "1680", "--snapshot-id", "snap-home", "--observe", "--compact"])) == 0
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "tap", "dev-1", "250", "500", "--snapshot-id", "snap-mine", "--observe", "--compact"])) == 0
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "back", "dev-1", "--snapshot-id", "snap-ad", "--observe", "--compact"])) == 0
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "tap", "dev-1", "260", "930", "--snapshot-id", "snap-mine2", "--observe", "--compact"])) == 0
    capsys.readouterr()

    rc = mobile_operator.dispatch(
        _parse(["--slot", "taobao", "release-display", "dev-1", "--outcome", "done", "--lesson", "查待发货：点底部「我的淘宝」→「待发货」；详情页配料表需看视觉图"])
    )
    assert rc == 0
    rel_out = json.loads(capsys.readouterr().out)["body"]["result"]
    assert rel_out["lessonSaved"]["package"] == "com.taobao.taobao"
    assert rel_out["routeLearned"]["summary"] == "点「我的淘宝」 → 点「待发货」 → 截视觉图"
    assert "com.taobao.taobao" in remote_memory["apps"]

    # Simulate a second computer (fresh local playbooks.json) launching Taobao -> pulls from Relay & injects appMemory!
    monkeypatch.setenv("MOBILE_USE_PLAYBOOKS", str(tmp_path / "other_pc_playbooks.json"))
    capsys.readouterr()
    assert mobile_operator.dispatch(_parse(["--slot", "taobao", "launch", "dev-1", "淘宝", "--observe", "--compact"])) == 0
    launch_out = json.loads(capsys.readouterr().out)["body"]["result"]
    mem = launch_out["appMemory"]
    assert "查待发货：点底部「我的淘宝」→「待发货」；详情页配料表需看视觉图" in mem["lessons"]
    assert any("点「我的淘宝」 → 点「待发货」 → 截视觉图" in r for r in mem["routes"])
    assert "我的淘宝" in mem["commonElements"]



def test_plain_launch_open_url_and_batch_respect_busy_slot(monkeypatch, capsys):
    import json

    sent = []

    def fake_dispatch(_, action, timeout):
        sent.append(action["type"])
        if action["type"] == "display.release":
            return 200, {"status": "error", "error": {"code": "paused"}}
        return 200, {"status": "ok", "result": {"packageName": action.get("packageName")}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", fake_dispatch)
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "美团"])) == 0
    assert mobile_operator.dispatch(_parse(["release-display", "dev-1", "--lesson", "不能保存"])) == 1
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "淘宝", "--foreground"])) == 0
    capsys.readouterr()
    for args in (
        ["launch", "dev-1", "淘宝"],
        ["open-url", "dev-1", "https://example.com/private"],
        ["batch", "dev-1", "--steps", '[{"type":"app.launch","packageName":"com.taobao.taobao"}]'],
    ):
        assert mobile_operator.dispatch(_parse(args)) == 1
        error = json.loads(capsys.readouterr().out)["body"]["error"]
        assert error["code"] == "slot_busy_other_app"
        assert "private" not in str(error)
    assert sent == ["app.launch", "display.release", "app.launch"]
    assert not mobile_operator._load_playbooks()["appMemoryByTarget"]
    with pytest.raises(SystemExit):
        mobile_operator.dispatch(_parse(["--slot", "非法名", "launch", "dev-1", "淘宝"]))


def test_same_computer_keeps_memory_separate_by_phone_and_never_shares_tips(monkeypatch, capsys):
    import json

    monkeypatch.setattr(mobile_operator, "USER_CONFIG", {"MOBILE_USE_OPERATOR_TOKEN": "mba_test"})
    posts = {}

    def request(method, path, body=None, **_):
        if path.endswith("/dispatch"):
            return 200, {"status": "ok", "result": {"packageName": "com.demo"}}
        target = path.rsplit("/", 1)[-1]
        if method == "POST":
            posts[target] = body
        return 200, {"target_id": target, "apps": {}}

    monkeypatch.setattr(mobile_operator, "request_json", request)
    mobile_operator.tip_add(_parse(["tip-add", "com.demo", "旧版本地私有笔记"]))
    for target, lesson in (("dev-a", "甲手机路径"), ("dev-b", "乙手机路径")):
        capsys.readouterr()
        assert mobile_operator.dispatch(_parse(["launch", target, "com.demo"])) == 0
        assert "appMemory" not in json.loads(capsys.readouterr().out)["body"]["result"]
        assert mobile_operator.dispatch(_parse(["release-display", target, "--lesson", lesson])) == 0
        assert lesson in str(posts[target])
    assert "甲手机路径" not in str(posts["dev-b"])
    assert "旧版本地私有笔记" not in str(posts)
    capsys.readouterr()
    assert mobile_operator.memory_show(_parse(["memory-show", "--target-id", "dev-b"])) == 0
    show = capsys.readouterr().out
    assert "乙手机路径" in show and "甲手机路径" not in show


def test_phone_element_shape_edge_taps_and_private_data(monkeypatch, capsys):
    import json

    monkeypatch.setattr(mobile_operator, "USER_CONFIG", {"MOBILE_USE_OPERATOR_TOKEN": "mba_test"})
    posts = []

    def request(method, path, body=None, **_):
        if path.endswith("/dispatch"):
            action = body["action"]
            return 200, {"status": "ok", "result": {
                "package": "com.demo", "snapshotId": "snap", "changed": True,
                "elements": [
                    {"id": 1, "cx": 400, "cy": 100, "label": "搜索"},
                    {"id": 2, "cx": 100, "cy": 600, "label": "用户私密搜索词", "editable": True},
                    {"id": 3, "cx": 100, "cy": 800, "label": "张三"},
                ],
                "nodes": [{"text": action["type"]}, {"text": "搜索", "clickable": True,
                           "bounds": {"x1": 50, "x2": 750, "y1": 0, "y2": 200}}],
            }}
        if method == "POST":
            posts.append(body)
        return 200, {"target_id": "dev-1", "apps": {}}

    monkeypatch.setattr(mobile_operator, "request_json", request)
    for argv in (
        ["open-url", "dev-1", "https://x.invalid/private-log?api=secret", "--package-name", "com.demo", "--observe"],
        ["tap", "dev-1", "80", "100", "--snapshot-id", "snap", "--observe"],
        ["input", "dev-1", "用户私密搜索词", "--snapshot-id", "snap", "--observe"],
        ["tap-id", "dev-1", "3", "--observe"],
        ["wait-for", "dev-1", "--match-text", "张三"],
        ["release-display", "dev-1", "--outcome", "done", "--lesson", "手机号 13800000000"],
    ):
        capsys.readouterr()
        assert mobile_operator.dispatch(_parse(argv)) == 0
    res = json.loads(capsys.readouterr().out)["body"]["result"]
    assert "lessonSkipped" in res and "lessonSaved" not in res
    assert len(posts) == 1
    assert "点「搜索」" in str(posts) and "{{input_1}}" in str(posts)
    for text in ("private-log", "secret", "用户私密搜索词", "张三", "13800000000"):
        assert text not in str(posts)
        assert text not in str(mobile_operator._load_playbooks())


def test_manual_memory_sync_reports_failure_and_respects_opt_out(monkeypatch, capsys):
    monkeypatch.setattr(mobile_operator, "USER_CONFIG", {"MOBILE_USE_OPERATOR_TOKEN": "mba_test"})
    calls = []

    def request(method, path, **_):
        calls.append(method)
        return 503, {"detail": "memory unavailable"}

    monkeypatch.setattr(mobile_operator, "request_json", request)
    assert mobile_operator.memory_sync(_parse(["memory-sync", "dev-a"])) == 1
    assert "503" in capsys.readouterr().out
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")
    assert mobile_operator.memory_sync(_parse(["memory-sync", "dev-a"])) == 1
    assert calls == ["GET"]


def test_successful_action_extends_slot_and_release_clears_it(monkeypatch, capsys):
    now = [1000]
    monkeypatch.setattr(mobile_operator.time, "time", lambda: now[0])

    def respond(_, action, timeout):
        result = {"changed": True}
        if action["type"] == "device.status":
            result = {"background": {"displays": [
                {"slot": "default", "package": "com.sankuai.meituan", "displayId": 11},
            ]}}
        return 200, {"status": "ok", "result": result}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    assert mobile_operator.dispatch(_parse(["device-status", "dev-1"])) == 0
    now[0] += 179
    assert mobile_operator.dispatch(_parse(["tap", "dev-1", "80", "20", "--snapshot-id", "s1"])) == 0
    now[0] += 2
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "淘宝"])) == 1
    now[0] += 178
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "淘宝"])) == 0
    assert mobile_operator.dispatch(_parse(["release-display", "dev-1"])) == 0
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", "美团"])) == 0


def test_auto_hints_and_stale_element_eviction(monkeypatch, capsys):
    import json

    pkg = "com.demo"
    response = {
        "package": pkg, "snapshotId": "snap-1", "nodes": [], "visionFallback": True,
        "elements": [{"cx": 100, "cy": 50, "id": 7, "label": "我的"}],
    }

    def respond(_, action, timeout):
        return 200, {"status": "ok", "result": dict(response)}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    for i in range(4):
        assert mobile_operator.dispatch(_parse(["observe", "dev-1"])) == 0
    response.update(snapshotId="snap-2", elements=[])
    assert mobile_operator.dispatch(_parse(["observe", "dev-1"])) == 0
    with pytest.raises(SystemExit):
        _build_action(_parse(["tap-id", "dev-1", "7"]))
    assert mobile_operator.dispatch(_parse(["release-display", "dev-1"])) == 0
    capsys.readouterr()
    assert mobile_operator.dispatch(_parse(["launch", "dev-1", pkg])) == 0
    mem = json.loads(capsys.readouterr().out)["body"]["result"]["appMemory"]
    assert len(mem["hints"]) == 2


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))


@pytest.fixture
def review_cli(monkeypatch, capsys):
    """Each command reads the previous command's persisted state."""
    import json

    calls = []
    page = [{"text": "商品详情"}]

    def dispatch(target, action, **kwargs):
        kind = action["type"]
        calls.append(kind)
        result = {"package": "com.taobao.taobao", "displayId": 11}
        if kind == "ui.observe" or action.get("observeAfter"):
            result.update(nodes=page, snapshotId="snap")
        if kind == "app.handoff_to_main":
            result["takeoverId"] = "t"
        if kind == "device.status":
            result["background"] = {"lastReturnedTakeoverId": "t"}
        if kind == "display.release":
            result["released"] = True
        return 200, {"status": "ok", "result": result}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: None)

    def run(command, *args, slot="shop", phone="phone", rc=0):
        monkeypatch.setattr(sys, "argv", ["cli", "--slot", slot, command, phone, *args])
        assert mobile_operator.main() == rc
        out = json.loads(capsys.readouterr().out)
        if command == "review":
            return out
        return out["body"]["error" if rc else "result"]

    return run, page, calls


def test_review_taobao_handoff_replay_and_automatic_lesson(review_cli):
    run, page, calls = review_cli
    swipe = ("swipe", "405", "1400", "405", "450", "--snapshot-id", "snap")
    run("launch", "淘宝", "--observe")
    run("handoff-to-main", "--wait", "--reason", "拖放图片验证，私密信息13800000000")
    run(*swipe)
    page[:] = [{"text": "图文详情"}]
    run("observe")
    run(*swipe)
    page[:] = [{"text": "本机号码一键登录"}, {"text": "其他登录方式"}]
    assert run("observe", "--compact", "--match", "商品")["actionStop"] == "user_takeover_required"
    before = len(calls)
    for _ in range(10):
        assert run(*swipe, rc=1)["code"] == "user_takeover_required"
    assert len(calls) == before
    page[:] = [{"text": "详情"}]
    assert run("handoff-to-main", "--wait", "--reason", "请接管")["takeoverReturned"]
    before = len(calls)
    report = run("review")["review"]
    assert run("review")["review"] == report
    assert run("review", slot="other")["status"] == run("review", phone="other")["status"] == "empty"
    assert len(calls) == before
    assert report["recentHandoffs"] == [
        {"category": "verification", "precedingSwipes": 0, "returned": True},
        {"category": "login", "precedingSwipes": 2, "returned": True},
    ]
    assert report["swipes"] == report["maxSwipeRun"] == 2
    assert "连续滑动" in report["suggestedLesson"]
    assert "私密信息" not in str(mobile_operator._load_playbooks())
    run(*swipe)
    release = run("release-display")
    assert "draftCreated" not in release and "routeLearned" not in release
    assert release["lessonSource"] == "automatic"
    assert run("review")["status"] == "empty"
    assert run("launch", "淘宝")["appMemory"]["lessons"] == [report["suggestedLesson"]]


def test_review_gesture_guard_ignores_reads_and_resets_on_change(review_cli):
    run, page, calls = review_cli
    page[:] = [{"text": "登录"}, {"text": "商品详情"}]
    for _ in range(4):
        assert "actionStop" not in run("observe")
    tap = ("tap", "40", "50", "--snapshot-id", "snap", "--observe")
    assert "actionStop" not in run(*tap)
    assert run(*tap)["actionStop"] == "repeated_gesture"
    run("observe")
    before = len(calls)
    assert run(*tap, rc=1)["code"] == "repeated_gesture"
    assert len(calls) == before
    run(*tap, slot="second")
    page[:] = [{"text": "购物车"}]
    run("observe")
    assert "actionStop" not in run(*tap)
    assert "重复手势" in run("review")["review"]["suggestedLesson"]
    release = run("release-display", "--lesson", "点击无效时先检查遮挡")
    assert release["lessonSource"] == "agent"
    assert release["lessonSaved"]["text"] == "点击无效时先检查遮挡"


def test_swipe_guard_across_commands_and_invalid_lesson(review_cli):
    run, page, calls = review_cli
    run("observe")
    swipe = ("swipe", "45", "600", "45", "90", "--snapshot-id", "snap")
    for _ in range(2):
        run(*swipe)
        run("observe")
    assert run(*swipe, rc=1)["code"] == "repeated_gesture"
    run("swipe", "45", "90", "45", "600", "--snapshot-id", "snap")
    release = run("release-display", "--lesson", "验证码 123456")
    assert "lessonSkipped" in release and "lessonSaved" not in release
    run(*swipe)


def test_review_expiration_and_no_unverified_success(review_cli, monkeypatch):
    run, page, calls = review_cli
    page[:] = [{"text": "请拖动滑块完成验证"}]
    assert run("observe")["actionStop"] == "user_takeover_required"
    run("handoff-to-main", "--reason", "请完成验证")
    report = run("review")["review"]
    assert report["recentHandoffs"][0]["returned"] is False
    assert "验证通过" not in report["suggestedLesson"]
    future = mobile_operator.time.time() + 181
    monkeypatch.setattr(mobile_operator.time, "time", lambda: future)
    assert run("review")["status"] == "empty"
    assert "lessonSaved" not in run("release-display")


def test_review_preserves_history_while_handoff_waits(review_cli, monkeypatch):
    run, _, _ = review_cli
    run("observe")
    run("swipe", "45", "600", "45", "90", "--snapshot-id", "snap")
    clock = [mobile_operator.time.time()]
    monkeypatch.setattr(mobile_operator.time, "time", lambda: clock[0])
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: clock.__setitem__(0, clock[0] + 185))
    run("handoff-to-main", "--reason", "请登录", "--wait", "--wait-timeout", "200")
    assert run("review")["review"]["recentHandoffs"] == [
        {"category": "login", "precedingSwipes": 1, "returned": True}
    ]


@pytest.mark.parametrize("pkg", ["com.taobao.taobao", "com.example.other"])
def test_replaced_display_drops_old_review(review_cli, pkg):
    run, _, _ = review_cli
    run("observe")
    run("handoff-to-main", "--reason", "登录")
    assert run("review")["review"]["authHandoff"]
    mobile_operator._remember_active_displays("phone", {"background": {
        "displays": [{"slot": "shop", "displayId": 42, "package": pkg}],
    }})
    assert run("review")["status"] == "empty"
    assert "lessonSaved" not in run("release-display")


@pytest.fixture
def jev_cli(monkeypatch, capsys):
    import json
    from types import SimpleNamespace

    ctx = SimpleNamespace(sent=[], actions=[], responses=[], status=200, pages=[], key="sk-or-" + "x" * 60)
    monkeypatch.setenv("MOBILE_USE_OPENROUTER_API_KEY", ctx.key)
    monkeypatch.delenv("MOBILE_USE_NO_JEV", raising=False)
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")

    def page(*labels, **extras):
        num = len(ctx.pages) + 1
        ctx.pages.append(dict({
            "package": "com.taobao.taobao", "displaySlot": "shop", "displayId": 42,
            "displayWidth": 800, "displayHeight": 1600, "snapshotId": f"snap-{num}",
            "nodes": [{"text": label} for label in labels],
            "elements": [{"id": i, "cx": 100 * i, "cy": 300, "label": label}
                         for i, label in enumerate(labels, 1)],
        }, **extras))

    def dispatch(target, action, timeout):
        assert target == "phone" and action["displaySlot"] == "shop"
        assert action["type"] in {"ui.observe", "ui.tap", "ui.swipe", "app.launch", "ui.batch"}
        assert ctx.key not in str(action)
        ctx.actions.append(action)
        if action["type"] == "ui.batch" and getattr(ctx, "lose_reply", False):
            raise TimeoutError()
        return 200, {"status": "ok", "result": ctx.pages.pop(0)}

    class FakeOpenRouter:
        def __init__(self, host, timeout):
            assert host == "openrouter.ai" and 0 < timeout <= 10

        def request(self, method, path, body, headers):
            assert (method, path) == ("POST", "/api/v1/decisions")
            assert headers["Authorization"] == "Bearer " + ctx.key
            data = json.loads(body)
            assert data["model"] == "typesafe/jev-1.14"
            assert data["questions"]["operation"]["type"] == "choice"
            assert data["questions"]["goal_achieved"]["type"] == "noul"
            ctx.sent.append(data)

        def getresponse(self):
            if ctx.status == 0:
                raise TimeoutError(ctx.key)
            def read(n):
                response = ctx.responses.pop(0)
                if isinstance(response, bytes):
                    return response
                choice, confidence, *gate = response
                op = "tap" if choice.startswith("tap_") else choice
                return json.dumps({"answers": {
                    "operation": {"type": "choice", "choice": op, "confidence": .98 if op == "tap" else confidence},
                    "target": {"type": "choice", "choice": choice, "confidence": confidence},
                    "goal_achieved": {"type": "noul", "noul": gate[0] if gate else .01},
                }}).encode()
            return SimpleNamespace(status=ctx.status, read=read)

        def close(self):
            pass

    def run(goal="待发货", limit=4, rc=1, launch=False, app="淘宝", flags=()):
        monkeypatch.setattr(sys, "argv", ["cli", "--slot", "shop", "navigate", "phone", "--app", app,
                                          "--goal", goal, "--max-steps", str(limit)] + (["--launch"] if launch else []) + list(flags))
        assert mobile_operator.main() == rc
        out = capsys.readouterr()
        assert ctx.key not in out.out + out.err
        assert ctx.key not in str(mobile_operator._load_playbooks())
        return json.loads(out.out)

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator.http.client, "HTTPSConnection", FakeOpenRouter)
    ctx.page, ctx.run = page, run
    return ctx


def test_jev_navigation_uses_private_snapshots_and_local_match(jev_cli):
    j = jev_cli
    j.page("首页", "我的淘宝", "购物车", "用户名字", "13800000000", "确认", screenshot={"base64": "private-jpeg"})
    j.page("待发货", "全部订单")
    j.page("物流详情")
    j.responses.append(("tap_1", 0.97))
    result = j.run(limit=2, rc=0)
    assert result["status"] == "needs_verification" and result["requests"] == 1
    assert [a["source"] for a in result["actions"]] == ["jev", "exact"]
    assert [a.get("snapshotId") for a in j.actions] == [None, "snap-1", "snap-2"]
    assert j.actions[1]["x"] == 200 and j.actions[2]["x"] == 100
    assert all(a["observeAfter"] for a in j.actions[1:])
    assert len({a["sessionId"] for a in j.actions}) == 1
    assert not j.actions[0]["includeScreenshot"]
    for private in ("用户名字", "13800000000", "确认", "private-jpeg", "snap-1", "com.taobao", "phone"):
        assert private not in str(j.sent)
    assert mobile_operator._load_playbooks()["traces"]["phone:shop"]["semanticSteps"] == ["点「我的淘宝」", "点「待发货」"]


@pytest.mark.parametrize("response,reason", [
    (("tap_0", .70), "low_confidence"), (("tap_0", True), "invalid_decision"),
    (("tap_0", 1.1), "invalid_decision"), (("tap_0", float("nan")), "invalid_decision"),
    (("input", 1), "invalid_decision"), (("tap_999", 1), "invalid_decision"),
    (("blocked", .97), "blocked"), (b"not json", "invalid_decision"),
    (b"{}", "invalid_decision"),
])
def test_jev_never_acts_on_untrusted_decisions(jev_cli, response, reason):
    j = jev_cli
    j.page("我的淘宝")
    j.responses.append(response)
    assert j.run()["reason"] == reason
    assert len(j.actions) == len(j.sent) == 1


@pytest.mark.parametrize("status", [0, 302, 401, 402, 429, 500])
def test_jev_network_errors_never_retry_or_redirect(jev_cli, status):
    j = jev_cli
    j.page("我的淘宝")
    j.status = status
    assert j.run()["reason"] == (f"openrouter_http_{status}" if status else "openrouter_unavailable")
    assert len(j.actions) == len(j.sent) == 1


@pytest.mark.parametrize("label,extras,reason", [
    ("请拖动滑块完成验证", {}, "user_takeover_required"),
    ("输入验证码", {}, "user_takeover_required"),
    ("提交订单", {}, "user_takeover_required"),
    ("我的淘宝", {"visionFallback": True}, "visual_review_required"),
    ("我的淘宝", {"package": "com.other"}, "unexpected_app_or_slot"),
    ("我的淘宝", {"displaySlot": "other"}, "unexpected_app_or_slot"),
    ("我的淘宝", {"snapshotId": None}, "missing_snapshot"),
    ("未知", {}, "no_safe_candidates"),
])
def test_jev_stops_before_contacting_model(jev_cli, label, extras, reason):
    j = jev_cli
    j.page(label, **extras)
    assert j.run()["reason"] == reason
    assert not j.sent and len(j.actions) == 1


def test_jev_single_scroll_budget_and_stagnation(jev_cli):
    j = jev_cli
    j.page("首页", nodes=[{"text": "首页", "scrollable": True}])
    j.page("我的淘宝")
    j.responses.append(("scroll", .98))
    assert j.run(limit=1)["reason"] == "step_limit"
    assert j.actions[-1]["type"] == "ui.swipe"
    assert j.actions[-1]["startY"] > j.actions[-1]["endY"]
    assert len(j.sent) == 1


def test_jev_repeated_page_stops(jev_cli):
    j = jev_cli
    j.page("我的淘宝")
    j.page("我的淘宝")
    j.responses.append(("tap_0", .95))
    assert j.run()["reason"] == "stalled"
    assert len(j.sent) == 1


def test_jev_config_is_opt_in_and_separate_from_operator(jev_cli, monkeypatch, tmp_path):
    j = jev_cli
    assert j.run("搜索张三手机号")["reason"] == "unsupported_goal"
    monkeypatch.delenv("MOBILE_USE_OPENROUTER_API_KEY")
    monkeypatch.setenv("HOME", str(tmp_path))
    assert j.run()["reason"] == "jev_not_configured"
    path = tmp_path / ".config/mobile-use/openrouter.key"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(j.key)
    if os.name != "nt":
        path.chmod(0o644)
        assert not mobile_operator._jev_key()
    path.chmod(0o600)
    assert mobile_operator._jev_key() == j.key
    monkeypatch.setenv("MOBILE_USE_NO_JEV", "1")
    assert j.run()["reason"] == "jev_not_configured"
    assert not j.sent and not j.actions


def test_jev_exact_match_skips_billing(jev_cli):
    j = jev_cli
    j.page("待发货")
    j.page("暂无订单")
    assert j.run(rc=0)["requests"] == 0
    assert not j.sent and len(j.actions) == 2


def test_jev_duplicate_or_disabled_targets_not_tapped(jev_cli):
    j = jev_cli
    j.page("待发货", "待发货", "我的淘宝")
    j.pages[0]["elements"][-1]["enabled"] = False
    assert j.run()["reason"] == "no_safe_candidates"
    assert not j.sent and len(j.actions) == 1


def test_jev_login_after_one_tap_takes_precedence_over_done(jev_cli):
    j = jev_cli
    j.page("待发货")
    j.page("本机号码一键登录", "支付宝登录")
    result = j.run()
    assert result["reason"] == "user_takeover_required"
    assert len(result["actions"]) == 1 and not j.sent


def test_jev_stop_on_display_or_snapshot_replacement(jev_cli):
    j = jev_cli
    j.page("我的淘宝")
    j.page("待发货", displayId=88)
    j.responses.append(("tap_0", .98))
    assert j.run()["reason"] == "unexpected_app_or_slot"
    assert len(j.actions) == 2


@pytest.mark.parametrize("badge", ["待发货2", "待发货 ( 99+ )", "待发货（5）", "待发货\n9"])
def test_jev_order_badges_stay_local(jev_cli, badge):
    j = jev_cli
    j.page("首页", "我的淘宝")
    j.page(badge, "我的订单")
    j.page("全部", "筛选", "待发货", "敏感内容", elements=[])
    j.responses.append(("tap_1", .96))
    report = j.run(rc=0, launch=True)
    assert [a["type"] for a in j.actions] == ["app.launch", "ui.tap", "ui.tap"]
    assert all(a["observeAfter"] for a in j.actions)
    assert j.actions[-1]["targetLabel"] == badge
    assert set(j.sent[0]["questions"]) == {"operation", "target", "goal_achieved"}
    assert report["lastObservation"]["visible"] == sorted(["全部", "待发货", "筛选"])
    assert report["requests"] == 1 and report["actions"][-1]["source"] == "exact"
    assert badge not in str(j.sent) + str(report)
    trace = mobile_operator._load_playbooks()["traces"]["phone:shop"]
    assert trace["semanticSteps"] == ["点「我的淘宝」", "点「待发货」"]


@pytest.mark.parametrize("label", ["待发货13800000000", "待发货（张某）", "待发货2 修改地址",
                                   "待发货123", "价格2", "去待发货", "订单号12"])
def test_jev_rejects_partial_labels(jev_cli, label):
    j = jev_cli
    j.page(label)
    assert j.run()["reason"] == "no_safe_candidates"
    assert not j.sent and len(j.actions) == 1


@pytest.mark.parametrize("extra", [None, "我的订单", "领取优惠", "确认支付"])
def test_jev_caption_under_clickable_parent(jev_cli, extra):
    j = jev_cli
    box = dict(x1=50, x2=150, y1=250, y2=350)
    caption = dict(x1=60, x2=140, y1=313, y2=340)
    nodes = [{"bounds": box, "clickable": True}, {"text": "待发货", "bounds": caption}]
    if extra:
        nodes.append({"text": extra, "bounds": caption})
    j.page("", nodes=nodes)
    if extra:
        assert j.run()["reason"] == ("user_takeover_required" if extra == "确认支付" else "no_safe_candidates")
        assert len(j.actions) == 1
    else:
        j.page("订单详情")
        assert j.run(rc=0)["actions"][0]["label"] == "待发货"
        assert j.actions[-1]["x"] == 100 and j.actions[-1]["y"] == 300
    assert not j.sent


@pytest.mark.parametrize("response,reason", [
    (("tap_0", .99, .95), "inconsistent_decision"),
    (("done", .99, .95), "inconsistent_decision"),
    (("tap_0", .99, False), "invalid_decision"),
    (("tap_0", .99, float("nan")), "invalid_decision"),
    (("tap_0", .99, -1), "invalid_decision"),
])
def test_jev_requires_agreement_before_acting(jev_cli, response, reason):
    j = jev_cli
    j.page("我的淘宝")
    j.responses.append(response)
    assert j.run()["reason"] == reason
    assert len(j.sent) == len(j.actions) == 1


def test_jev_done_is_not_route_verification(jev_cli):
    j = jev_cli
    j.page("筛选", nodes=[{"text": "待发货"}, {"text": "筛选"}])
    j.responses.append(("done", .99, .97))
    assert j.run(rc=0)["status"] == "needs_verification"
    assert "pendingRoute" not in mobile_operator._load_playbooks()["traces"]["phone:shop"]
    assert len(j.actions) == 1


@pytest.mark.parametrize("confirmed,same_page", [(True, True), (False, True), (True, False)])
def test_jev_replays_only_verified_fresh_targets(jev_cli, confirmed, same_page):
    j = jev_cli
    j.page("首页", "我的淘宝")
    j.pages[0]["elements"][0]["selected"] = True
    j.page("待发货2")
    j.page("订单详情")
    j.responses.append(("tap_0", .99))
    assert j.run(rc=0)["requests"] == 1
    args = _parse(["--slot", "shop", "release-display", "phone"] +
                  (["--verified-goal", "待发货"] if confirmed else []))
    summary = {}
    mobile_operator._finish_display(args, mobile_operator._get_loop_slot_state("phone", "shop"), summary)
    assert ("verifiedRoute" in summary) == confirmed
    assert "verifiedRoutes" not in str(mobile_operator._load_playbooks()["appMemoryByTarget"])
    j.page("我的淘宝", "首页" if same_page else "分类")
    j.pages[0]["elements"][1]["selected"] = True
    j.page("待发货（9）")
    j.page("订单详情")
    if not (confirmed and same_page):
        j.responses.append(("tap_0", .99))
    result = j.run(rc=0)
    assert result["requests"] == (0 if confirmed and same_page else 1)
    assert result["actions"][0]["source"] == ("verified" if confirmed and same_page else "jev")
    assert j.actions[-2]["x"] == 100  # the previous ID and coordinate belonged to a different button


def test_jev_password_flag_survives_pruning(jev_cli):
    j = jev_cli
    j.page("我的淘宝", nodes=[{"text": "我的淘宝"}, {"isPassword": True}])
    assert j.run()["reason"] == "user_takeover_required"
    assert not j.sent


def test_navigation_plan_is_local_and_uses_latest_frame(jev_cli):
    j = jev_cli
    j.page("我的淘宝")
    j.page("首页", "待发货2")
    j.page("订单详情")
    result = j.run(flags=["--via", "我的淘宝", "--local-only"], rc=0)
    assert not j.sent
    assert [a["source"] for a in result["actions"]] == ["plan", "exact"]
    assert j.actions[-1]["snapshotId"] == "snap-2" and j.actions[-1]["x"] == 200
    assert j.actions[-1]["guardPackage"] == "com.taobao.taobao"


def test_plan_drift_no_blind_replay(jev_cli):
    j = jev_cli
    j.page("我的淘宝")
    j.page("首页", "订单")
    assert j.run(flags=["--via", "我的淘宝", "--via", "我的订单"])["reason"] == "plan_mismatch"
    assert not j.sent and len(j.actions) == 2


def test_sparse_page_gets_one_bounded_refresh(jev_cli, monkeypatch):
    j = jev_cli
    j.page("加载中", treeAvailable=True, watchAvailable=True)
    j.page("待发货")
    j.page("订单详情")
    def changes(*a, **kw):
        yield {"displayId":42, "nodeCount":25}
    monkeypatch.setattr(mobile_operator, "_events", changes)
    assert j.run(rc=0)["waits"] == 1
    assert j.actions[2]["snapshotId"] == "snap-2" and not j.sent


def test_repair_requires_confirmed_fresh_snapshot(jev_cli):
    j = jev_cli
    j.page("首页", "我的淘宝")
    j.pages[0]["elements"][0]["selected"] = True
    j.page("全部", "待收货")
    j.page("订单详情")
    j.responses.extend([("tap_0", .96), ("tap_1", .50)])
    assert j.run()["reason"] == "low_confidence"
    args = _parse(["--slot", "shop", "tap-id", "phone", "1", "--snapshot-id", "snap-2", "--observe"])
    assert mobile_operator._perform_action(args)[2]
    args = _parse(["--slot", "shop", "release-display", "phone", "--verified-goal", "待发货"])
    result = {}
    mobile_operator._finish_display(args, mobile_operator._get_loop_slot_state("phone", "shop"), result)
    assert result["verifiedRoute"] == ["我的淘宝", "全部"]
    routes = mobile_operator._load_playbooks()["verifiedRoutes"]
    assert "snapshot" not in str(routes) and "targets" not in str(routes)


def test_known_modules_and_rail_tabs(jev_cli):
    j = jev_cli
    box = dict(x1=40,y1=240,x2=160,y2=360)
    vid = "atom_alexhome_youth_mod_flight"
    j.page(vid, package="com.Qunar", nodes=[{"viewId":"com.Qunar:id/"+vid,"clickable":True,"bounds":box}])
    j.page("单程", "往返", package="com.Qunar")
    assert j.run(goal="机票", app="去哪儿", rc=0)["actions"][0]["label"] == "机票"
    assert not j.sent


@pytest.mark.parametrize("app,allowed", [("com.MobileTicket", True), ("com.other", False)])
def test_only_known_order_tab_accepts_checked(jev_cli, app, allowed):
    j = jev_cli
    box = dict(x1=40,y1=1440,x2=160,y2=1560)
    j.page("订单", package=app, nodes=[{"text":"首页"},{"text":"订单","checkable":True,"checked":False,
        "clickable": True,"bounds":box}])
    j.pages[0]["elements"][0].update(cy=1500, checked=False)
    j.page("订单详情",package=app)
    result = j.run("订单", app=app, rc=0 if allowed else 1)
    assert bool(result["actions"]) == allowed and not j.sent


@pytest.mark.parametrize("unsafe", [{"enabled": False}, {"checked": False}, {"editable": True}])
def test_landmark_cannot_override_excluded_element(jev_cli, unsafe):
    j = jev_cli
    j.page("分类", package="com.yaya.zone", nodes=[{"text": "首页"},
        {"text": "分类", "bounds": dict(x1=40, y1=1440, x2=160, y2=1560)}])
    j.pages[0]["elements"][0].update(cy=1500, **unsafe)
    result = j.run("分类", app="com.yaya.zone", flags=["--local-only"])
    assert result["reason"] == "no_safe_candidates" and not result["actions"]


def test_order_alias_requires_same_row(jev_cli):
    j = jev_cli
    pkg = "com.jingdong.app.mall"
    j.page("我的","待付款","待收货","全部",package=pkg)
    j.pages[0]["elements"][0]["selected"] = True
    j.pages[0]["elements"][-1]["cx"] = 740
    j.page("订单详情",package=pkg)
    assert j.run("我的订单",app=pkg,rc=0)["actions"][0]["source"] == "order_row"
    assert not j.sent


def test_plan_waits_for_loading_but_not_after_final_target(jev_cli, monkeypatch):
    j = jev_cli
    j.page(*(["加载"]*13),treeAvailable=True)
    j.page("待发货", treeAvailable=True)
    j.page("空白", treeAvailable=True)
    monkeypatch.setattr(mobile_operator, "_wait_for_page",lambda *a:None)
    result = j.run(rc=0)
    assert result["waits"] == 1 and len(j.actions) == 3


def test_verified_route_does_not_accept_private_repair(jev_cli):
    j = jev_cli
    j.page("我的淘宝", "联系人姓名")
    j.page("订单详情")
    j.responses.append(("tap_0", .12))
    assert j.run()["reason"] == "low_confidence"
    args = _parse(["--slot","shop","tap-id","phone","2","--snapshot-id","snap-1","--observe"])
    assert mobile_operator._perform_action(args)[2]
    assert "pendingRoute" not in mobile_operator._load_playbooks()["traces"]["phone:shop"]


@pytest.fixture
def verified_shop(jev_cli):
    j = jev_cli
    j.page("首页", "我的淘宝")
    j.pages[0]["elements"][0]["selected"] = True
    j.page("我的淘宝", "待发货2", "我的订单")
    j.pages[1]["elements"][0]["selected"] = True
    j.page("订单详情")
    assert j.run(flags=["--via", "我的淘宝", "--local-only"], rc=0)["requests"] == 0
    args = _parse(["--slot", "shop", "release-display", "phone", "--verified-goal", "待发货"])
    summary = {}
    mobile_operator._finish_display(args, mobile_operator._get_loop_slot_state("phone", "shop"), summary)
    assert summary["verifiedRoute"] == ["我的淘宝", "待发货"]
    j.actions.clear()
    j.page("我的淘宝", "首页", "联系人姓名", verifiedBatchVersion=1)
    j.pages[0]["elements"][1]["selected"] = True
    return j


def test_verified_batch_rejects_reused_snapshot(verified_shop):
    j = verified_shop
    j.page("订单详情", snapshotId="snap-1", verifiedBatch=1, completedSteps=2, totalSteps=2)
    assert j.run()["reason"] == "missing_snapshot"
    assert len(j.actions) == 2 and not j.sent


def test_verified_batch_sends_one_guarded_command_and_requires_confirmation(verified_shop):
    from protocol import validate_action
    j = verified_shop
    j.page("订单详情", verifiedBatch=1, completedSteps=2, totalSteps=2)
    report = j.run(rc=0, flags=["--local-only"])
    assert not j.sent and [a["type"] for a in j.actions] == ["ui.observe", "ui.batch"]
    batch = j.actions[1]
    assert not validate_action(batch)
    assert batch["verifiedBatch"] == 1 and batch["guardPackage"] == "com.taobao.taobao"
    assert batch["snapshotId"] == "snap-1" and batch["guardDisplayId"] == 42
    assert all(set(s) == {"type", "targetLabel", "selected", "visible"} for s in batch["steps"])
    assert "联系人姓名" not in str(batch) and "待发货2" not in str(batch)
    assert report["status"] == "needs_verification" and report["batch"] == {"planned": 2, "completed": 2}
    assert [a["source"] for a in report["actions"]] == ["verified_batch"] * 2
    assert report["lastObservation"]["visible"] == ["订单详情"]
    trace = mobile_operator._load_playbooks()["traces"]["phone:shop"]
    assert trace["pendingRoute"]["arrived"]
    assert trace["semanticSteps"] == ["点「我的淘宝」", "点「待发货」"]


@pytest.mark.parametrize("stop", ["plan_mismatch", "user_takeover_required", "tap_unconfirmed",
                                  "unexpected_app_or_slot", "route_interrupted", "ambiguous_goal"])
def test_partial_batch_never_replays_or_learns(verified_shop, stop):
    j = verified_shop
    j.page(verifiedBatch=1, completedSteps=1, totalSteps=2, failedStepIndex=1, batchStop=stop)
    report = j.run()
    assert report["reason"] == stop and report["batch"]["completed"] == 1
    assert "snapshotId" not in report and len(report["actions"]) == 1
    assert not j.sent and len(j.actions) == 2
    trace = mobile_operator._load_playbooks()["traces"]["phone:shop"]
    assert "pendingRoute" not in trace and trace["skipDraft"]
    if stop == "user_takeover_required":
        assert mobile_operator._get_loop_slot_state("phone", "shop")["authScreen"]


@pytest.mark.parametrize("bad", [dict(verifiedBatch=0), dict(completedSteps=True), dict(completedSteps=3),
                                dict(displayId=99), dict(totalSteps=3), dict(failedStepIndex=1), None])
def test_verified_batch_uncertain_result_never_retries(verified_shop, bad):
    j = verified_shop
    j.lose_reply = bad is None
    j.page("订单详情", **{**dict(verifiedBatch=1, completedSteps=2, totalSteps=2), **(bad or {})})
    result = j.run()
    assert result["reason"] == "batch_unconfirmed" and len(j.actions) == 2 and not j.sent
    assert "pendingRoute" not in mobile_operator._load_playbooks()["traces"]["phone:shop"]


@pytest.mark.parametrize("mode", ["old", "via", "no_batch", "limit", "expired", "malformed"])
def test_verified_batch_fallback(verified_shop, mode):
    j = verified_shop
    if mode in ("expired", "malformed"):
        data = mobile_operator._load_playbooks()
        route = next(iter(data["verifiedRoutes"].values()))
        if mode == "expired":
            route["at"] -= 31 * 86400
        else:
            route["steps"][1]["visible"].append("私人字段")
        mobile_operator._save_playbooks(data)
        assert j.run(flags=["--local-only"])["reason"] == "local_only"
        assert len(j.actions) == 1
        return
    if mode == "old":
        j.pages[0].pop("verifiedBatchVersion")
    flags = {"via": ["--via", "我的淘宝"], "no_batch": ["--no-batch"]}.get(mode, [])
    j.page("待发货")
    j.page("订单详情")
    if mode == "limit":
        assert j.run(limit=1)["reason"] == "step_limit"
        assert len(j.actions) == 2
    else:
        assert j.run(rc=0, flags=flags)["status"] == "needs_verification"
        assert len(j.actions) == 3
    assert all(a["type"] != "ui.batch" for a in j.actions) and not j.sent


def test_task_identity_separates_threads_and_scopes_local_cache(monkeypatch):
    monkeypatch.setenv("T3CODE_THREAD_ID", "thread-a")
    a = _parse(["--task-id", "orders", "launch", "phone", "淘宝"])
    b = _parse(["--task-id", "items", "observe", "phone"])
    key = mobile_operator._task_key(a)
    slot = mobile_operator._resolve_slot(a)
    assert slot != mobile_operator._resolve_slot(b)
    assert "orders" not in slot and len(key) == 32
    monkeypatch.setenv("MOBILE_USE_TASK_ID", "orders")
    assert mobile_operator._resolve_slot(_parse(["release-display", "phone"])) == slot
    assert mobile_operator._task_key(_parse(["--session-id", "other", "device-status", "phone"])) == key
    a.slot = b.slot = "shop"
    assert mobile_operator._state_slot(a) != mobile_operator._state_slot(b)
    mobile_operator._remember_active_displays("phone", {"background": {"displays": [
        {"slot": "shop", "package": "com.demo", "displayId": 7, "ownedByTask": False}]}}, key)
    assert not mobile_operator._get_loop_slot_state("phone", mobile_operator._state_slot(a))
    monkeypatch.setenv("T3CODE_THREAD_ID", "thread-b")
    assert mobile_operator._task_key(a) != key


@pytest.mark.parametrize("code, retry", [
    ("app_instance_unavailable", True), ("app_instance_limit", True),
    ("app_busy_on_other_display", True), ("slot_owned_by_other_task", False),
    ("timeout", False), ("display_unavailable", False), ("stale_ref", False),
])
def test_task_launch_waits_only_after_clean_refusal(monkeypatch, code, retry):
    sent = []
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda delay: None)
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")

    def respond(_, action, timeout):
        sent.append(action)
        if action["type"] == "device.status":
            peers = [{"slot": name, "tasks": ["com.taobao.taobao"]} for name in ("a", "b")]
            return 200, {"status": "ok", "result": {"background": {"displays": peers if len(sent) == 2 else []}}}
        if len(sent) == 1:
            return 200, {"status": "error", "error": {"code": code}}
        return 200, {"status": "ok", "result": {"packageName": "com.taobao.taobao", "displayId": 8}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "shop", "launch", "phone", "淘宝"])
    assert mobile_operator._perform_action(args)[2] == retry
    assert [a["type"] for a in sent] == ["app.launch"] + (
        ["device.status", "device.status", "app.launch"] if retry else [])
    assert len({a["actionId"] for a in sent}) == len(sent)
    assert len({(a["taskKey"], a["displaySlot"]) for a in sent}) == 1


@pytest.mark.parametrize("owner, expected", [(False, False), (True, True), (None, False)])
def test_task_release_checks_owner_even_with_explicit_slot(monkeypatch, owner, expected):
    sent = []
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")

    def respond(_, action, timeout):
        sent.append(action)
        d = {"slot": "shop", "displayId": 5}
        if owner is not None:
            d["ownedByTask"] = owner
        result = {"background": {"displays": [d]}} if action["type"] == "device.status" else {"released": True}
        return 200, {"status": "ok", "result": result}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "other", "--slot", "shop", "release-display", "phone"])
    assert mobile_operator._perform_action(args)[2] == expected
    assert [a["type"] for a in sent] == ["device.status"] + (["display.release"] if expected else [])


def test_task_wait_timeout_never_relaunches_while_busy(monkeypatch):
    clock = [0]
    sent = []
    monkeypatch.setattr(mobile_operator.time, "monotonic", lambda: clock[0])
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda sec: clock.__setitem__(0, clock[0] + sec))

    def respond(_, action, timeout):
        sent.append(action["type"])
        if action["type"] == "app.launch":
            return 200, {"status": "error", "error": {"code": "app_instance_unavailable"}}
        return 200, {"status": "ok", "result": {"background": {"displays": [
            {"slot": "peer", "package": "com.taobao.taobao"}]}}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "second", "launch", "phone", "淘宝", "--wait-slot", "10"])
    assert not mobile_operator._perform_action(args)[2]
    assert sent == ["app.launch", "device.status", "device.status"]


def test_task_key_signed_in_handoff_wait_and_resume(monkeypatch):
    import json
    from e2e_signer import generate_keypair_hex, ed25519_verify
    private, public = generate_keypair_hex()
    monkeypatch.setenv("MOBILE_USE_OPERATOR_PRIVATE_KEY", private)
    monkeypatch.setenv("MOBILE_USE_CLIENT_ID", "vm")
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: None)
    args = _parse(["--task-id", "private-label", "handoff-to-main", "phone", "--wait"])
    sent = []

    def request(method, path, body, timeout):
        act = body["action"]
        env = act["_e2e"]
        payload = json.loads(env["payload"])
        data = f"v2|phone|vm|{env['ts']}|{env['nonce']}|{env['payload']}".encode()
        assert ed25519_verify(bytes.fromhex(public), data, bytes.fromhex(env["sig"]))
        assert "private-label" not in str(body)
        assert payload["taskKey"] == mobile_operator._task_key(args)
        assert payload["displaySlot"] == mobile_operator._resolve_slot(args)
        sent.append(payload["type"])
        results = [{"takeoverId": "tk"}, {"background": {"lastReturnedTakeoverId": "tk"}}, {"package": "com.demo"}]
        return 200, {"status": "ok", "result": results[len(sent) - 1]}

    monkeypatch.setattr(mobile_operator, "_request_authed_json", request)
    assert mobile_operator._perform_action(args)[2]
    assert sent == ["app.handoff_to_main", "device.status", "ui.observe"]


def test_task_navigation_preserves_identity(jev_cli):
    j = jev_cli
    j.page("首页", "我的淘宝")
    j.page("待发货", "我的订单")
    j.page("全部", "筛选", "待发货", elements=[])
    args = _parse(["--task-id", "orders", "--slot", "shop", "navigate", "phone", "--app", "淘宝",
                   "--launch", "--goal", "待发货", "--via", "我的淘宝", "--local-only"])
    assert mobile_operator.navigate(args) == 0
    assert [a["type"] for a in j.actions] == ["app.launch", "ui.tap", "ui.tap"]
    assert {a["taskKey"] for a in j.actions} == {mobile_operator._task_key(args)}


@pytest.mark.parametrize("displays", [[], [{"slot": "shop", "ownedByTask": True, "routeUncertain": True}]])
def test_missing_or_unconfirmed_display_is_never_closed(monkeypatch, displays):
    def respond(_, action, timeout):
        assert action["type"] == "device.status"
        return 200, {"status": "ok", "result": {"background": {"displays": displays}}}
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "a", "--slot", "shop", "release-display", "phone"])
    assert mobile_operator._perform_action(args)[2] == (not displays)


@pytest.mark.parametrize("outcome", ["cool", "locked", "missing", "hot", "busy", "no_wait", "disabled", "takeover"])
def test_heat_gate_waits_for_confirmed_cooldown_without_replaying_tasks(monkeypatch, outcome):
    clock = [0]
    sent = []
    monkeypatch.setattr(mobile_operator.time, "monotonic", lambda: clock[0])
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda delay: clock.__setitem__(0, clock[0] + delay))
    monkeypatch.setenv("MOBILE_USE_NO_MEMORY_SYNC", "1")

    def respond(_, action, timeout):
        sent.append(action)
        if action["type"] == "app.launch":
            if len(sent) == 1:
                code = "display_pool_full" if outcome == "busy" else "thermal_paused"
                return 200, {"status": "error", "error": {"code": code}}
            assert outcome == "cool" and clock[0] == 22
            return 200, {"status": "ok", "result": {"packageName": "com.taobao.taobao", "displayId": 12}}
        assert action["type"] == "device.status"
        hot = len(sent) == 2 or outcome in {"hot", "busy"}
        bg = dict(displays=[], state="ready", helperReady=True, paused=False,
                  heatMode="hot" if hot else "warm", newTasksPaused=hot)
        if not hot:
            if outcome == "locked":
                bg["state"] = "locked"
            if outcome == "missing":
                del bg["heatMode"]
            if outcome == "disabled":
                bg["helperReady"] = False
            if outcome == "takeover":
                bg["activeTakeoverId"] = "tk"
        return 200, {"status": "ok", "result": {"background": bg}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "shopping", "launch", "phone", "淘宝",
                   "--wait-slot", "0" if outcome == "no_wait" else "30"])
    _, body, ok = mobile_operator._perform_action(args)
    assert ok == (outcome == "cool")
    assert sum(a["type"] == "app.launch" for a in sent) == (2 if ok else 1)
    assert len({a["taskKey"] for a in sent}) == 1
    assert len({a["actionId"] for a in sent}) == len(sent)
    if not ok:
        assert body["error"]["code"] == ("display_pool_full" if outcome == "busy" else "thermal_paused")
    if outcome == "no_wait":
        assert len(sent) == 1
    assert clock[0] <= 30


def test_heat_gate_never_retries_batch(monkeypatch):
    sent = []

    def respond(_, action, timeout):
        sent.append(action["type"])
        return 200, {"status": "error", "error": {"code": "thermal_paused"}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", respond)
    args = _parse(["--task-id", "shopping", "batch", "phone", "--steps",
                   '[{"type":"app.launch","packageName":"com.taobao.taobao"}]'])
    assert not mobile_operator._perform_action(args)[2]
    assert sent == ["ui.batch"]


@pytest.mark.parametrize("verdict", [None, "failed", "partial", "unknown", "done"])
def test_release_task_verdict_gates_learning(review_cli, verdict):
    run, page, _ = review_cli
    run("launch", "淘宝", "--observe")
    for label in ("订单", "商品", "详情"):
        page[:] = [{"text": label}]
        run("wait-for", "--match-text", label)
    result = run("release-display", *(["--outcome", verdict] if verdict else []))
    assert result["review"]["outcome"] == (verdict or "unknown")
    assert result["review"]["learnable"] == (verdict == "done")
    assert ("draftCreated" in result) == (verdict == "done")
    assert ("routeLearned" in result) == (verdict == "done")


def _review_shop(*flags):
    args = _parse(["--slot", "shop", "release-display", "phone", *flags])
    result = {}
    mobile_operator._finish_display(args, mobile_operator._get_loop_slot_state("phone", "shop"), result)
    return result


def _shop_route():
    return next(iter(mobile_operator._load_playbooks()["verifiedRoutes"].values()))


def _shop_start(j):
    j.page("我的淘宝", "首页", verifiedBatchVersion=1)
    j.pages[0]["elements"][1]["selected"] = True


def test_confirmed_miss_and_plan_mismatch_disable_until_relearned(verified_shop):
    j = verified_shop
    j.page("订单详情", verifiedBatch=1, completedSteps=2, totalSteps=2)
    j.run(rc=0)
    r = _review_shop("--missed-goal", "待发货", "--outcome", "failed")
    assert r["routeFeedback"] == "miss" and "routeLearned" not in r
    _shop_start(j)
    j.page(verifiedBatch=1, completedSteps=1, totalSteps=2, failedStepIndex=1, batchStop="plan_mismatch")
    assert j.run()["routeFeedback"] == "disabled"
    _review_shop()
    _shop_start(j)
    assert j.run(flags=["--local-only"])["reason"] == "local_only"
    assert _shop_route()["recent"] == ["ok", "miss", "miss"]
    _review_shop()
    _shop_start(j)
    j.page("我的淘宝", "待发货")
    j.page("订单详情")
    j.run(rc=0, flags=["--via", "我的淘宝", "--local-only"])
    assert _review_shop("--verified-goal", "待发货", "--outcome", "done")["verifiedRoute"]
    assert not _shop_route().get("disabled")


@pytest.mark.parametrize("stop", ["connection", "route_interrupted", "user_takeover_required", "tap_unconfirmed"])
def test_transient_navigation_stops_do_not_penalize(verified_shop, stop):
    j = verified_shop
    before = _shop_route()
    j.lose_reply = stop == "connection"
    j.page(verifiedBatch=1, completedSteps=1, totalSteps=2, failedStepIndex=1, batchStop=stop)
    assert "routeFeedback" not in j.run()
    _review_shop("--outcome", "failed")
    assert _shop_route() == before


def test_late_feedback_cannot_penalize_replacement(verified_shop):
    j = verified_shop
    j.page("订单详情", verifiedBatch=1, completedSteps=2, totalSteps=2)
    j.run(rc=0)
    data = mobile_operator._load_playbooks()
    current = next(iter(data["verifiedRoutes"].values()))
    current["revision"] = "replacement"
    mobile_operator._save_playbooks(data)
    assert _review_shop("--missed-goal", "待发货")["routeFeedback"] == "stale"
    assert _shop_route() == current


def test_warm_page_resumes_unique_verified_suffix_and_keeps_original(jev_cli):
    j = jev_cli
    for tab, label in [("首页", "我的淘宝"), ("我的淘宝", "我的订单"), ("我的订单", "待发货")]:
        j.page(tab, label)
        j.pages[-1]["elements"][0]["selected"] = True
    j.page("订单详情")
    j.run(rc=0, flags=["--via", "我的淘宝", "--via", "我的订单", "--local-only"])
    before = _review_shop("--verified-goal", "待发货")["verifiedRoute"]
    j.page("我的淘宝", "我的订单", verifiedBatchVersion=1)
    j.pages[0]["elements"][0]["selected"] = True
    j.page("订单详情", verifiedBatch=1, completedSteps=2, totalSteps=2)
    report = j.run(rc=0, flags=["--local-only"])
    assert report["resumedAtStep"] == 2 and report["requests"] == 0
    assert [s["targetLabel"] for s in j.actions[-1]["steps"]] == before[1:]
    result = _review_shop("--verified-goal", "待发货", "--outcome", "done")
    assert result["routeFeedback"] == "verified"
    assert [s["label"] for s in _shop_route()["steps"]] == before


def test_splash_only_on_observed_launch_and_uncertain_tap_stops(jev_cli):
    j = jev_cli
    assert "skipSplashAd" not in _build_action(_parse(["launch", "phone", "淘宝"]))[1]
    assert "skipSplashAd" not in _build_action(_parse(["launch", "phone", "淘宝", "--observe", "--no-skip-ad"]))[1]
    j.page("待发货", splashAdTap="unconfirmed")
    assert j.run(launch=True)["reason"] == "tap_unconfirmed"
    assert j.actions[0]["skipSplashAd"] is True and len(j.actions) == 1
    assert not _review_shop("--outcome", "done")["review"]["learnable"]


@pytest.mark.parametrize("state", ["selected", "visible", "other", "partial"])
def test_automatic_route_confirmation_requires_task_success_and_selected_goal(jev_cli, state):
    j = jev_cli
    j.page("待发货")
    j.page("我的订单", "待发货", "订单详情")
    if state != "visible":
        j.pages[-1]["elements"][1]["selected"] = True
    if state == "other":
        j.pages[-1]["elements"][0]["selected"] = True
    j.run(rc=0, flags=["--local-only"])
    r = _review_shop("--outcome", "partial" if state == "partial" else "done")
    assert ("verifiedRoute" in r) == (state == "selected")
    assert r["review"]["navigationEvidence"]["needsVerification"] == (state != "selected")


def test_batch_interruption_automatically_records_partial_progress(verified_shop):
    j = verified_shop
    j.page(verifiedBatch=1, completedSteps=1, totalSteps=2, failedStepIndex=1, batchStop="route_interrupted")
    j.run()
    r = _review_shop()
    assert r["review"]["outcome"] == "partial" and r["review"]["source"] == "automatic"
    assert not r["review"]["learnable"] and "routeLearned" not in r


def test_failed_task_cannot_promote_verified_goal(verified_shop):
    j = verified_shop
    before = _shop_route()
    j.page("订单详情", verifiedBatch=1, completedSteps=2, totalSteps=2)
    j.run(rc=0)
    r = _review_shop("--verified-goal", "待发货", "--outcome", "partial")
    assert r["verifiedRouteSkipped"] == "task_incomplete"
    assert _shop_route() == before and "routeLearned" not in r


def test_non_batch_drift_hands_back_without_model(verified_shop):
    j = verified_shop
    j.page("购物车", "分类")
    r = j.run(flags=["--no-batch"])
    assert r["reason"] == "plan_mismatch" and r["routeFeedback"] == "miss"
    assert len(j.actions) == 2 and not j.sent
    assert "routeLearned" not in _review_shop("--outcome", "done")


def test_phone_only_dials_once(monkeypatch):
    seen = []
    def dispatch(target, action, timeout):
        seen.append(action)
        return 200, {"status": "ok", "result": {"active": len(seen) == 2, "directSpeech": True, "voiceSettings": {}}}
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator, "operator_client_id", lambda: "cli-test")
    monkeypatch.setattr(mobile_operator, "operator_private_key", lambda: "fake")
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: None)
    dial = ["call-dial", "dev", "--number", "+86 138-0000-0000", "--goal", "测试", "--say", "快递到了。", "--user-directed", "--wait", "30"]
    with pytest.raises(SystemExit):
        mobile_operator.phone_command(_parse(dial))
    prefix = ["--task-id", "t1"]
    for bad in ("110", "4001234567", "13800000000#"):
        with pytest.raises(SystemExit):
            mobile_operator.phone_command(_parse(prefix + dial[:3] + [bad] + dial[4:]))
    assert not seen
    assert mobile_operator.phone_command(_parse(prefix + dial)) == 0
    assert [a["type"] for a in seen] == ["call.status", "call.dial", "call.status"]
    assert seen[1]["number"] == "13800000000"
    assert seen[1]["firstSentence"] == "快递到了。"
    assert seen[1]["goal"] == "测试"
    assert all("number" not in a and "firstSentence" not in a for a in seen[::2])
    assert len({a["taskKey"] for a in seen}) == 1
    seen.clear()
    def offline(target, action, timeout):
        seen.append(action)
        if action["type"] == "call.status":
            return 200, {"status": "ok", "result": {"directSpeech": True, "voiceSettings": {}}}
        raise TimeoutError()
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", offline)
    assert mobile_operator.phone_command(_parse(prefix + dial)) == 1
    assert [a["type"] for a in seen] == ["call.status", "call.dial"]


def test_voice_settings_are_signed_separately_and_never_dial(monkeypatch, capsys):
    import io
    seen = []

    def dispatch(target, action, timeout):
        seen.append(action)
        return 200, {"status": "ok", "result": {"directSpeech": True, "defaultVoice": action.get("voice"), "voiceSettings": {"ownerConfigured": False}}}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator, "operator_client_id", lambda: "cli-test")
    monkeypatch.setattr(mobile_operator, "operator_private_key", lambda: "fake")
    monkeypatch.setattr(mobile_operator.sys, "stdin", io.StringIO("S_example\n"))
    cmd = ["--task-id", "config", "call-voice", "dev", "--voice", "owner", "--bind-owner-stdin"]
    with pytest.raises(SystemExit):
        _parse(cmd)
    assert mobile_operator.phone_command(_parse(cmd + ["--user-directed"])) == 0
    assert "S_example" not in capsys.readouterr().out
    assert len(seen) == 1 and seen[0]["type"] == "call.voice" and seen[0]["ownerVoice"] == "S_example"
    assert not {"number", "goal"} & set(seen[0])
    for voice in ([], ["--voice", "vivi"]):
        params = ["--task-id", "dial", "call-dial", "dev", "--number", "13800000000",
                  "--goal", "test", "--say", "几点见？", "--user-directed"] + voice
        assert mobile_operator.phone_command(_parse(params)) == 0
    assert "voice" not in seen[2] and seen[3]["type"] == "call.status"
    assert seen[4]["voice"] == "vivi" and "ownerVoice" not in seen[4]
    with pytest.raises(SystemExit, match="no dial sent"):
        mobile_operator.phone_command(_parse(params[:-1] + ["owner"]))
    assert seen[-1]["type"] == "call.status"
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", lambda *a, **k: (200, {"status": "ok", "result": {}}))
    with pytest.raises(SystemExit, match="no dial sent"):
        mobile_operator.phone_command(_parse(params))

def test_direct_speech_rejects_bad_or_unsupported_first_line_without_dial(monkeypatch):
    seen = []
    def legacy(target, action, timeout):
        seen.append(action)
        return 200, {"status": "ok", "result": {"voiceSettings": {"ownerConfigured": True}}}
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", legacy)
    monkeypatch.setattr(mobile_operator, "operator_client_id", lambda: "cli-test")
    monkeypatch.setattr(mobile_operator, "operator_private_key", lambda: "fake")
    dial = ["--task-id", "dial", "call-dial", "dev", "--number", "13800000000",
            "--goal", "勿朗读", "--user-directed", "--say"]
    for line in [" ", "a\nb", "x"*121, "😄"*61]:
        with pytest.raises(SystemExit, match="no dial sent"):
            mobile_operator.phone_command(_parse(dial + [line]))
    assert not seen
    with pytest.raises(SystemExit, match="0.20.8"):
        mobile_operator.phone_command(_parse(dial + ["十点见。"]))
    assert [a["type"] for a in seen] == ["call.status"]

@pytest.mark.parametrize("event", [{"firstSentenceSent": True}, {"remoteSpeech": "哪件快递？"}])
def test_active_call_returns_control_to_agent_without_ending(monkeypatch, capsys, event):
    import json
    seen = []
    def dispatch(target, action, timeout):
        seen.append(action["type"])
        assert len(seen) <= 3, "did not yield control to the agent"
        if action["type"] == "call.dial":
            assert action["firstSentence"] == "快递收到了。"
            assert action["goal"] == "仅转达"
        result = {"active": True, "answered": True, "voiceSettings": {}, "directSpeech": True,
                  "recordAudio": True, "keepText": True}
        if len(seen) == 3:
            result.update(event)
        return 200, {"status": "ok", "result": result}
    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator, "operator_client_id", lambda: "cli-test")
    monkeypatch.setattr(mobile_operator, "operator_private_key", lambda: "fake")
    monkeypatch.setattr(mobile_operator.time, "sleep", lambda _: None)
    args = _parse(["--task-id", "outbound", "call-dial", "dev", "--number", "13800000000",
                   "--goal", "仅转达", "--say", "快递收到了。", "--user-directed", "--wait", "15"])
    assert mobile_operator.phone_command(args) == 0
    assert seen == ["call.status", "call.dial", "call.status"]
    assert json.loads(capsys.readouterr().out)["body"]["result"]["active"]


def test_speech_tuning_defaults_and_per_call(monkeypatch):
    seen = []
    settings = {"defaultVoice": "owner", "ownerConfigured": True}

    def dispatch(target, action, timeout):
        seen.append(action)
        result = {"directSpeech": True, "voiceSettings": settings}
        if action["type"] == "call.voice":
            result = dict(settings, speedPct=150)
        return 200, {"status": "ok", "result": result}

    monkeypatch.setattr(mobile_operator, "_dispatch_raw", dispatch)
    monkeypatch.setattr(mobile_operator, "operator_client_id", lambda: "cli-test")
    monkeypatch.setattr(mobile_operator, "operator_private_key", lambda: "fake")
    prefix = ["--task-id", "speech"]
    change = prefix + ["call-voice", "dev", "--user-directed"]
    dial = prefix + ["call-dial", "dev", "--number", "13800000000", "--goal", "聊天",
                     "--say", "今天怎么样？", "--user-directed"]
    with pytest.raises(SystemExit):
        mobile_operator.phone_command(_parse(change))
    for bad in ("0.49", "2.01", "nan", "1.001", "-1"):
        with pytest.raises(SystemExit):
            _parse(change + ["--speed", bad])
    assert not seen
    for cmd in (change, dial):
        with pytest.raises(SystemExit, match="0.20.10"):
            mobile_operator.phone_command(_parse(cmd + ["--speed", "1.5", "--voice", "vivi"]))
    assert [a["type"] for a in seen] == ["call.status"] * 2
    settings.update(speedPct=100, volumePct=100)
    assert mobile_operator.phone_command(_parse(change + ["--speed", "1.5"])) == 0
    assert seen[-1]["speedPct"] == 150 and not {"volumePct", "voice", "number"} & seen[-1].keys()
    assert mobile_operator.phone_command(_parse(dial + ["--speed", "1.25", "--volume", "0.9"])) == 0
    assert seen[-1]["type"] == "call.dial" and seen[-1]["speedPct"] == 125 and seen[-1]["volumePct"] == 90
    assert mobile_operator.phone_command(_parse(dial)) == 0
    assert not {"volumePct", "speedPct", "voice"} & seen[-1].keys()
    with pytest.raises(SystemExit, match="unconfirmed"):
        mobile_operator.phone_command(_parse(change + ["--speed", "1.2"]))
