"""Relay 单测:设备注册/授权/在线/中转/超时/幂等。"""
import asyncio

import pytest

from server.relay import MobileRelay, RelayError
from protocol import ActionType, build_action


def _action(aid="act-1", **fields):
    return build_action(
        fields.pop("type", ActionType.UI_TAP),
        aid,
        "sess-1",
        timeout=fields.pop("timeout", 5),
        snapshot_id=fields.pop("snapshotId", "snap-1"),
        x=fields.pop("x", 10),
        y=fields.pop("y", 20),
        **fields,
    )


class _FakeWS:
    def __init__(self):
        self.sent = []
        self.closed = []

    async def send_json(self, obj):
        self.sent.append(obj)

    async def close(self, code=1000, reason=""):
        self.closed.append((code, reason))

    async def receive_text(self):
        return "{}"


def test_register_device_returns_key():
    async def run():
        relay = MobileRelay()
        info = await relay.register_device("dev-abc123", expires_in_minutes=10)
        assert info["id"] == "dev-abc123"
        assert info["device_key"]
        assert relay.target_status("dev-abc123")["registered"] is True

    asyncio.run(run())


def test_anonymous_attach_registers():
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        session, key = await relay.attach(ws, "dev-fresh", None)
        assert session.target_id == "dev-fresh"
        assert relay.target_status("dev-fresh")["online"] is True
        # 断开后 offline
        await relay.detach(ws)
        assert relay.target_status("dev-fresh")["online"] is False

    asyncio.run(run())


def test_attach_wrong_key_rejected():
    async def run():
        relay = MobileRelay()
        await relay.register_device("dev-abc123", expires_in_minutes=10)
        with pytest.raises(RelayError) as exc:
            await relay.attach(_FakeWS(), "dev-abc123", "wrong-key")
        assert exc.value.code == "invalid_device_key"

    asyncio.run(run())


def test_dispatch_routes_to_device_and_normalizes():
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        await relay.attach(ws, "dev-fresh", None)

        async def respond():
            await asyncio.sleep(0)
            fut = list(relay._pending.values())[0]
            fut.set_result({"status": "ok", "result": {"changed": True}})

        task = asyncio.create_task(respond())
        result = await relay.dispatch_action(target_id="dev-fresh", action=_action())
        await task
        assert result["status"] == "ok"
        assert result["actionId"] == "act-1"
        assert result["result"]["changed"] is True
        # 发送给设备的是 action 封装消息
        sent = ws.sent[0]
        assert sent["type"] == "action"
        assert sent["action"]["type"] == ActionType.UI_TAP

    asyncio.run(run())


def test_clipboard_set_routes_without_echoing_text(caplog):
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        await relay.attach(ws, "dev-fresh", None)
        secret = "一次粘贴完整中文，标点！"
        action = build_action(ActionType.UI_CLIPBOARD_SET, "act-clipboard", "sess-1", text=secret)

        async def respond():
            await asyncio.sleep(0)
            list(relay._pending.values())[0].set_result({"status": "ok", "result": {"changed": True}})

        task = asyncio.create_task(respond())
        result = await relay.dispatch_action(target_id="dev-fresh", action=action)
        await task
        assert ws.sent[0]["action"]["text"] == secret
        assert secret not in str(result)
        assert secret not in caplog.text

    asyncio.run(run())


def test_dispatch_offline():
    async def run():
        relay = MobileRelay()
        await relay.register_device("dev-abc123", expires_in_minutes=10)
        with pytest.raises(RelayError) as exc:
            await relay.dispatch_action(target_id="dev-abc123", action=_action())
        assert exc.value.code == "target_offline"

    asyncio.run(run())


def test_dispatch_idempotent():
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        await relay.attach(ws, "dev-fresh", None)

        async def respond():
            await asyncio.sleep(0)
            fut = list(relay._pending.values())[0]
            fut.set_result({"status": "ok", "result": {"n": 1}})

        task = asyncio.create_task(respond())
        first = await relay.dispatch_action(target_id="dev-fresh", action=_action())
        await task
        # 第二次同 actionId:不重新转发,直接缓存结果
        second = await relay.dispatch_action(target_id="dev-fresh", action=_action())
        assert first == second
        assert len(ws.sent) == 1  # 只转发一次

    asyncio.run(run())


def test_dispatch_invalid_action_rejected():
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        await relay.attach(ws, "dev-fresh", None)
        with pytest.raises(RelayError) as exc:
            await relay.dispatch_action(
                target_id="dev-fresh",
                action={"type": ActionType.UI_TAP, "actionId": "a", "sessionId": "s", "timeout": 5, "x": 1, "y": 2},
            )
        assert exc.value.code == "missing_snapshot"

    asyncio.run(run())


def test_dispatch_timeout():
    async def run():
        relay = MobileRelay()
        ws = _FakeWS()
        await relay.attach(ws, "dev-fresh", None)
        with pytest.raises(RelayError) as exc:
            await relay.dispatch_action(
                target_id="dev-fresh",
                action=_action("act-t", timeout=1),
            )
        assert exc.value.code == "timeout"

    asyncio.run(run())



def test_disconnect_result_and_idempotency_are_phone_scoped():
    async def run():
        relay = MobileRelay()
        ws_a, ws_b = _FakeWS(), _FakeWS()
        await relay.attach(ws_a, "dev-a", None)
        _, key_b = await relay.attach(ws_b, "dev-b", None)

        async def send(target, ws):
            action = asyncio.create_task(relay.dispatch_action(target_id=target, action=_action("same-id")))
            await asyncio.sleep(0)
            request_id = ws.sent[-1]["request_id"]
            if target == "dev-a":
                await relay.handle_message({"type": "result", "request_id": request_id,
                                            "target_id": "dev-b", "result": {"wrong": True}})
                await relay.detach(ws_b)
                await relay.attach(ws_b, "dev-b", key_b)
            await relay.handle_message({"type": "result", "request_id": request_id,
                                        "target_id": target, "result": {"owner": target}})
            response = await action
            assert response["result"] == {"owner": target}

        await send("dev-a", ws_a)
        await send("dev-b", ws_b)

    asyncio.run(run())


if __name__ == "__main__":
    import sys

    sys.exit(pytest.main([__file__, "-v"]))


def test_watch_scoped_and_cancelled():
    async def run():
        relay, ws = MobileRelay(), _FakeWS()
        await relay.attach(ws, "dev-watch", None)
        stream = relay.watch("dev-watch", {"mode": "changes", "timeout": 1})
        event = asyncio.create_task(stream.__anext__())
        await asyncio.sleep(0)
        rid = ws.sent[-1]["request_id"]
        data = dict(type="watch", request_id=rid, target_id="dev-watch", seq=1, nodeCount=20, displayId=8,
                    jpeg="never", text="never")
        await relay.handle_message(data, _FakeWS())
        await relay.handle_message(dict(data, target_id="dev-other"), ws)
        assert relay._watches["dev-watch", rid].empty()
        for seq in range(1, 6):
            await relay.handle_message(dict(data, seq=seq), ws)
        assert (await event) == {"seq": 4, "nodeCount": 20, "displayId": 8}
        await stream.aclose()
        assert not relay._watches and not relay._idempotency
        assert ws.sent[-1] == {"type": "cancel_watch", "request_id": rid}
    asyncio.run(run())


def test_video_watch_disconnect_and_no_dispatch():
    async def run():
        relay, ws = MobileRelay(), _FakeWS()
        await relay.attach(ws, "dev-watch", None)
        action = {"type": "ui.watch", "mode": "video", "timeout": 2}
        with pytest.raises(RelayError):
            await relay.dispatch_action(target_id="dev-watch", action=action)
        stream = relay.watch("dev-watch", action)
        f = asyncio.create_task(stream.__anext__())
        await asyncio.sleep(0)
        await relay.handle_message(dict(type="watch", request_id=ws.sent[-1]["request_id"],
            target_id="dev-watch", seq=1, nodeCount=11, displayId=8, jpeg="abc"), ws)
        assert (await f)["jpeg"] == "abc"
        await relay.detach(ws)
        assert "error" in (await stream.__anext__())
        await stream.aclose()
        assert not relay._watches
    asyncio.run(run())
