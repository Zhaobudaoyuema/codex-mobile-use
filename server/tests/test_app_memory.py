"""Unit & API tests for Relay shared App memory and multi-phone tenant isolation."""
import os
import sys

from fastapi.testclient import TestClient

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "cli"))

from e2e_signer import generate_keypair_hex  # noqa: E402
from server.app_memory import AppMemoryStore  # noqa: E402
from server.client_auth import ClientAuthStore  # noqa: E402
from server.main import create_app  # noqa: E402


def _approve_client(store: ClientAuthStore, target_id: str, client_id: str, code: str) -> str:
    _, pub = generate_keypair_hex()
    store.register_pairing_code(target_id, code)
    req_id, _, _ = store.submit_auth_request(
        code=code,
        client_id=client_id,
        name=client_id,
        slot="cloud",
        pubkey=pub,
        hostname="host",
        os_info="Linux",
        username="u",
        machine_fingerprint="fp",
        source_ip="1.2.3.4",
    )
    assert store.decide_auth_request(target_id, req_id, approved=True, trusted=False) is True
    return store.poll_auth_request(req_id)["access_token"]


def test_app_memory_store_merges_dedups_and_persists(tmp_path):
    path = tmp_path / "app_memory.json"
    store = AppMemoryStore(path)

    merged1 = store.merge_target_memory(
        "dev-a",
        {
            "com.taobao.taobao": {
                "lessons": [{"text": "底部点「我的淘宝」进待发货", "hits": 1, "updatedAt": 1000}],
                "routes": [{"steps": ["点「我的淘宝」", "点「待发货」"], "uses": 1, "updatedAt": 1000}],
                "signals": {"visionFallbackCount": 2, "stagnantCount": 1, "commonElements": {"我的淘宝": 3}},
            }
        },
    )
    assert "com.taobao.taobao" in merged1["apps"]

    # Reload from disk and merge updates from another computer
    store2 = AppMemoryStore(path)
    merged2 = store2.merge_target_memory(
        "dev-a",
        {
            "com.taobao.taobao": {
                "lessons": [
                    {"text": "底部点「我的淘宝」进待发货", "hits": 2, "updatedAt": 2000},
                    {"text": "配料表多为图片需截视觉图", "hits": 1, "updatedAt": 2100},
                ],
                "routes": [{"steps": ["点「我的淘宝」", "点「待发货」"], "uses": 3, "updatedAt": 2000}],
                "signals": {"visionFallbackCount": 4, "commonElements": {"待发货": 2, "我的淘宝": 5}},
            }
        },
    )
    tb = merged2["apps"]["com.taobao.taobao"]
    assert len(tb["lessons"]) == 2
    assert tb["routes"][0]["uses"] == 3
    assert tb["signals"]["visionFallbackCount"] == 4
    assert tb["signals"]["commonElements"]["我的淘宝"] == 5
    # Isolated from another phone
    assert store2.get_target_memory("dev-b")["apps"] == {}


def test_relay_memory_and_target_isolation_between_phones(tmp_path, monkeypatch):
    monkeypatch.delenv("MOBILE_USE_ALLOW_INSECURE_DEV", raising=False)
    monkeypatch.setenv("MOBILE_USE_CLIENTS_FILE", str(tmp_path / "clients.json"))
    monkeypatch.setenv("MOBILE_USE_MEMORY_FILE", str(tmp_path / "memory.json"))
    app = create_app()
    auth: ClientAuthStore = app.state.client_auth

    tok_a1 = _approve_client(auth, "dev-phone-a", "cli-a1", "FLY-AAAA-1111")
    tok_a2 = _approve_client(auth, "dev-phone-a", "cli-a2", "FLY-AAAA-2222")
    tok_b1 = _approve_client(auth, "dev-phone-b", "cli-b1", "FLY-BBBB-1111")

    client = TestClient(app)

    # Computer A1 uploads memory for phone A
    r_post = client.post(
        "/api/mobile/memory/dev-phone-a",
        headers={"Authorization": f"Bearer {tok_a1}"},
        json={
            "apps": {
                "com.sankuai.meituan": {
                    "lessons": [{"text": "搜菜品先进外卖频道"}],
                    "routes": [{"steps": ["点「外卖」", "点「搜索」"]}],
                }
            }
        },
    )
    assert r_post.status_code == 200

    # Computer A2 (same phone A) immediately reads the shared memory
    r_get_a2 = client.get("/api/mobile/memory/dev-phone-a", headers={"Authorization": f"Bearer {tok_a2}"})
    assert r_get_a2.status_code == 200
    assert "com.sankuai.meituan" in r_get_a2.json()["apps"]

    # Computer B1 (different phone B) is strictly blocked from reading or writing phone A's memory or status
    r_forbid_mem = client.get("/api/mobile/memory/dev-phone-a", headers={"Authorization": f"Bearer {tok_b1}"})
    assert r_forbid_mem.status_code == 403
    assert r_forbid_mem.json()["detail"]["code"] == "forbidden_target"

    r_forbid_status = client.get("/api/mobile/targets/dev-phone-a", headers={"Authorization": f"Bearer {tok_b1}"})
    assert r_forbid_status.status_code == 403

    r_forbid_dispatch = client.post(
        "/api/mobile/dispatch",
        headers={"Authorization": f"Bearer {tok_b1}"},
        json={"target_id": "dev-phone-a", "action": {"type": "device.status"}},
    )
    assert r_forbid_dispatch.status_code == 403


def test_memory_filters_untrusted_content_and_limits_each_app(tmp_path):
    path = tmp_path / "phone-memory.json"
    store = AppMemoryStore(path)
    pkg = "com.demo.example"
    entry = {
        "lessons": [{"text": f"入口 {i}", "updatedAt": 9000 + i} for i in range(7)]
        + ["验证码 123456", "https://example.com/secret", {"text": ["private"]}],
        "routes": [
            {"steps": ["点「首页」", "点「订单」"], "summary": "private", "uses": {}},
            {"steps": ["点「首页」", "点「张三」"]},
            {"steps": 12}, {"summary": "private"},
        ],
        "signals": {"stagnantCount": "invalid", "commonElements": {"张三": 2, "首页": 3}},
        "screenshot": {"base64": "private"},
    }
    result = store.merge_target_memory("dev-demo", {pkg: entry, "x invalid.app": entry})
    assert list(result["apps"]) == [pkg]
    sanitized = result["apps"][pkg]
    assert len(sanitized["lessons"]) == 5
    assert sanitized["lessons"][0]["text"] == "入口 6"
    assert [route["summary"] for route in sanitized["routes"]] == ["点「首页」 → 点「订单」"]
    assert sanitized["signals"]["commonElements"] == {"首页": 3}
    assert path.stat().st_mode & 0o777 == 0o600
    for blocked in ("张三", "private", "123456", "https://"):
        assert blocked not in path.read_text()
    assert store.merge_target_memory("dev-demo", result["apps"]) == result


def test_memory_requires_pairing_and_fails_closed_on_write_error(tmp_path, monkeypatch):
    monkeypatch.setenv("MOBILE_USE_ALLOW_INSECURE_DEV", "1")
    monkeypatch.setenv("MOBILE_USE_CLIENTS_FILE", str(tmp_path / "clients.json"))
    monkeypatch.setenv("MOBILE_USE_MEMORY_FILE", str(tmp_path / "memory.json"))
    app = create_app()
    tok = _approve_client(app.state.client_auth, "dev-a", "cli-a", "FLY-AAAA-1111")
    auth = {"Authorization": f"Bearer {tok}"}
    client = TestClient(app)
    for phone in ("dev-a", "dev-b"):
        assert client.post("/api/mobile/devices/register", json={"target_id": phone}).status_code == 200
    assert [t["id"] for t in client.get("/api/mobile/targets", headers=auth).json()["targets"]] == ["dev-a"]
    assert client.get("/api/mobile/memory/dev-a").status_code == 401
    assert client.post("/api/mobile/memory/dev-b", headers=auth, json={"apps": {}}).status_code == 403
    assert client.post("/api/mobile/memory/dev-a", headers=auth, json={"apps": {"com.demo": []}}).status_code == 422

    def fail_save(_):
        raise OSError("read-only directory")

    monkeypatch.setattr(app.state.app_memory, "_save", fail_save)
    result = client.post("/api/mobile/memory/dev-a", headers=auth, json={
        "apps": {"com.demo": {"lessons": ["先点首页"]}},
    })
    assert result.status_code == 503
    assert client.get("/api/mobile/memory/dev-a", headers=auth).json()["apps"] == {}


def test_corrupt_memory_file_is_not_overwritten(tmp_path):
    import pytest

    path = tmp_path / "app_memory.json"
    path.write_text("not-json")
    with pytest.raises(OSError):
        AppMemoryStore(path).merge_target_memory("dev-a", {"com.demo": {"lessons": ["我的订单"]}})
    assert path.read_text() == "not-json"
