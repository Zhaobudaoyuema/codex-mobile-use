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
    monkeypatch.setenv("NAMI_MOBILE_UPDATE_DIR", str(tmp_path))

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
