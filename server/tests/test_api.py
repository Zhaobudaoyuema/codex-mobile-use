"""Relay API 集成测试:health、注册、匿名 WSS 注册、dispatch 往返(A4/A5)。"""
import asyncio
import json

import pytest
from fastapi.testclient import TestClient

from server.main import app
from server.relay import MobileRelay


@pytest.fixture()
def client():
    # 每次测试用全新 relay,避免串状态。
    app.state.mobile_relay = MobileRelay()
    with TestClient(app) as c:
        yield c


def test_health(client):
    r = client.get("/healthz")
    assert r.status_code == 200
    assert r.json() == {"status": "ok"}


def test_update_manifest_and_apk(client, tmp_path, monkeypatch):
    manifest = {"versionCode": 3, "versionName": "0.3.0", "apkUrl": "https://example/update.apk", "sha256": "a" * 64}
    (tmp_path / "latest.json").write_text(json.dumps(manifest), encoding="utf-8")
    (tmp_path / "update.apk").write_bytes(b"apk")
    monkeypatch.setenv("MOBILE_USE_UPDATE_DIR", str(tmp_path))

    latest = client.get("/updates/latest.json")
    assert latest.status_code == 200
    assert latest.json() == manifest
    apk = client.get("/updates/update.apk")
    assert apk.status_code == 200
    assert apk.content == b"apk"


def test_register_and_list(client):
    r = client.post("/api/mobile/devices/register", json={"target_id": "dev-api-1", "expires_in_minutes": 10})
    assert r.status_code == 200
    body = r.json()
    assert body["id"] == "dev-api-1"
    assert body["device_key"]

    r2 = client.get("/api/mobile/targets")
    assert r2.status_code == 200
    assert any(t["id"] == "dev-api-1" for t in r2.json()["targets"])


def test_anonymous_ws_registers(client):
    with client.websocket_connect("/ws/mobile/target?id=dev-ws-1") as ws:
        msg = ws.receive_json()
        assert msg["type"] == "registered"
        assert msg["id"] == "dev-ws-1"
        assert msg["device_key"]
    r = client.get("/api/mobile/targets/dev-ws-1")
    assert r.status_code == 200
    assert r.json()["registered"] is True
    assert r.json()["online"] is False


def test_dispatch_offline_returns_409(client):
    client.post("/api/mobile/devices/register", json={"target_id": "dev-off", "expires_in_minutes": 10})
    r = client.post(
        "/api/mobile/dispatch",
        json={
            "target_id": "dev-off",
            "action": {
                "type": "ui.back",
                "actionId": "act-1",
                "sessionId": "sess-1",
                "timeout": 5,
                "snapshotId": "snap-1",
            },
        },
    )
    assert r.status_code == 409
    assert r.json()["detail"] == "target_offline"


class _FakeWS:
    def __init__(self):
        self.sent = []

    async def send_json(self, obj):
        self.sent.append(obj)

    async def close(self, code=1000, reason=""):
        pass

    async def receive_text(self):
        return "{}"


def test_dispatch_roundtrip_via_http():
    """HTTP dispatch 端点把动作路由到在线设备并回传结果。"""

    async def run():
        from httpx import ASGITransport, AsyncClient

        app.state.mobile_relay = MobileRelay()
        relay = app.state.mobile_relay
        ws = _FakeWS()
        await relay.attach(ws, "dev-rt-1", None)

        async def respond():
            await asyncio.sleep(0)
            fut = list(relay._pending.values())[0]
            fut.set_result({"status": "ok", "result": {"returned": True}})

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as ac:
            task = asyncio.create_task(respond())
            r = await ac.post(
                "/api/mobile/dispatch",
                json={
                    "target_id": "dev-rt-1",
                    "action": {
                        "type": "ui.back",
                        "actionId": "act-1",
                        "sessionId": "sess-1",
                        "timeout": 5,
                        "snapshotId": "snap-1",
                    },
                },
            )
            await task
        assert r.status_code == 200
        body = r.json()
        assert body["status"] == "ok"
        assert body["result"]["returned"] is True

    asyncio.run(run())


if __name__ == "__main__":
    import sys

    sys.exit(pytest.main([__file__, "-v"]))


def test_watch_requires_matching_envelope_and_target(client, monkeypatch):
    import server.main as main
    from cli.e2e_signer import sign_action
    from protocol import validate_action
    a = dict(type="ui.watch", actionId="watch-1",sessionId="session",display="background",displaySlot="shop",
             mode="changes",packageName="com.demo",timeout=2)
    for key, value in (("display", "foreground"), ("mode","other"), ("displaySlot","!"), ("timeout",31)):
        assert validate_action(dict(a,**{key:value}))
    signed = sign_action("dev-watch", a, "11"*32, client_id="cli-test")
    def post(act, target="dev-watch"):
        return client.post("/api/mobile/watch", json={"target_id":target, "action":act})
    assert post(signed).status_code in (401,403)
    monkeypatch.setattr(main, "_require_operator_token", lambda *a: {
        "target_id":"dev-watch", "client_id":"cli-test", "access_expires_at": 9999999999})
    assert post(signed, "dev-other").status_code == 403
    assert post(dict(signed,mode="video")).status_code == 400
    assert post(a).status_code == 403
    assert post(signed).json()["error"] == "target_offline"


@pytest.mark.parametrize("mode", ["changes", "video"])
def test_live_transport_end_to_end(mode, monkeypatch):
    import base64
    from io import BytesIO
    import server.main as main
    from cli import mobile_stream
    from cli.e2e_signer import sign_action
    from httpx import ASGITransport, AsyncClient

    target = "dev-stream"
    signed = sign_action(target, dict(type="ui.watch", actionId="watch-1", sessionId="session",
        display="background", displaySlot="shop", mode=mode, packageName="com.demo", timeout=2),
        "11"*32, client_id="cli-test")
    monkeypatch.setattr(main, "_require_operator_token", lambda *a: {
        "target_id":target, "client_id":"cli-test", "access_expires_at":9999999999})
    jpeg = b"\xff\xd8image\xff\xd9"

    async def run():
        relay = app.state.mobile_relay = MobileRelay()
        class Phone(_FakeWS):
            async def send_json(self, msg):
                if msg["type"] == "cancel_watch":
                    return
                assert msg["action"]["_e2e"] == signed["_e2e"]
                key = dict(target_id=target,request_id=msg["request_id"])
                await relay.handle_message(dict(key, type="watch", seq=1, nodeCount=9, displayId=3,
                    jpeg=base64.b64encode(jpeg).decode(), private="hidden"), self)
                await relay.handle_message(dict(key, type="result", status="ok"), self)
        await relay.attach(Phone(), target, None)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as ac:
            response = await ac.post("/api/mobile/watch", json={"target_id":target,"action":signed})
        assert response.status_code == 200 and response.headers["x-accel-buffering"] == "no"
        assert "hidden" not in response.text
        assert ("jpeg" in response.text) == (mode == "video")
        assert not relay._watches and not relay._idempotency
        return response.content

    body = asyncio.run(run())
    class Opener:
        def open(self, req, timeout):
            assert json.loads(req.data)["action"] == signed
            return BytesIO(body)
    monkeypatch.setattr(mobile_stream, "build_opener", lambda *args: Opener())
    result = list(mobile_stream.frames("https://test", "test", target, signed))
    assert result == ([jpeg] if mode == "video" else [{"seq":1,"nodeCount":9,"displayId":3}])


def test_call_binding_and_result_isolation(monkeypatch):
    from cli.e2e_signer import sign_action
    from httpx import ASGITransport, AsyncClient
    import server.main as main
    target = "simulated-call"
    monkeypatch.setattr(main, "_require_operator_token", lambda *args: {"client_id": "abc", "target_id": target})
    async def run():
        relay = app.state.mobile_relay = MobileRelay()
        class Phone(_FakeWS):
            async def send_json(self, msg):
                self.sent.append(msg["action"]["type"])
                list(relay._pending.values())[0].set_result({"status": "ok", "result": {"turn": len(self.sent)}})
        ws = Phone()
        await relay.attach(ws, target, None)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as ac:
            async def send(a):
                return await ac.post("/api/mobile/dispatch", json={"target_id": target, "action": a})
            base = dict(type="call.dial", taskKey="a"*32, number="13800000000", goal="问时间",
                        userDirected=True, actionId="act-call", sessionId="session", timeout=10)
            signed = sign_action(target, base, "22"*32, client_id="abc")
            assert (await send(base)).status_code == 403
            assert (await send(sign_action(target, base, "22"*32, client_id="other"))).status_code == 403
            assert (await send(dict(signed, number="13900000000"))).status_code == 400
            direct = dict(base, firstSentence="周六几点见？", speedPct=150)
            direct_signed = sign_action(target, direct, "22"*32, client_id="abc")
            assert (await send(dict(direct_signed, firstSentence="改写内容"))).status_code == 400
            assert (await send(dict(direct_signed, speedPct=110))).status_code == 400
            for n, kind in enumerate(("call.dial", "call.status", "call.end"), 1):
                action = direct if kind == "call.dial" else dict(base, type=kind)
                result = await send(sign_action(target, action, "22"*32, client_id="abc"))
                assert result.json()["result"]["turn"] == n
            change = dict(type="call.voice", taskKey="b"*32, userDirected=True, voice="owner",
                          ownerVoice="S_example", volumePct=90, actionId="act-voice", sessionId="voice", timeout=10)
            assert (await send(change)).status_code == 403
            signed = sign_action(target, change, "22"*32, client_id="abc")
            assert (await send(dict(signed, ownerVoice="S_changed"))).status_code == 400
            assert (await send(signed)).status_code == 200
            assert not relay._idempotency
            assert ws.sent == ["call.dial", "call.status", "call.end", "call.voice"]
    asyncio.run(run())
