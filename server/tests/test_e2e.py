"""端到端冒烟:真实 uvicorn Relay + mock 设备 WS + CLI 子进程往返(A5 强证据)。

- 起真实 Relay 服务(独立端口)
- mock 设备经 WSS 注册并 online
- CLI 以子进程下发 status/observe/tap/back,input 不入日志
"""
import asyncio
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest
import uvicorn
import websockets

from server.main import app, create_app
from server.relay import MobileRelay

REPO = Path(__file__).resolve().parents[2]


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class _Server:
    def __init__(self, port, application=app):
        config = uvicorn.Config(application, host="127.0.0.1", port=port, log_level="error")
        self.server = uvicorn.Server(config)
        self.thread = threading.Thread(target=self.server.run, daemon=True)

    def start(self):
        self.thread.start()
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            if self.server.started:
                return
            if not self.thread.is_alive():
                break
            time.sleep(0.01)
        raise RuntimeError("uvicorn test server did not become ready")

    def stop(self):
        self.server.should_exit = True
        self.thread.join(timeout=5)


@pytest.fixture(autouse=True)
def isolate_cli(tmp_path, monkeypatch):
    for key in list(os.environ):
        if key.startswith("MOBILE_USE_"):
            monkeypatch.delenv(key)
    monkeypatch.setenv("MOBILE_USE_ALLOW_INSECURE_DEV", "1")
    monkeypatch.setenv("MOBILE_USE_NO_AUTO_UPDATE", "1")
    for name in ("CONFIG", "PLAYBOOKS", "SYNC_STATE", "STATE_FILE", "CLIENTS_FILE", "MEMORY_FILE"):
        monkeypatch.setenv("MOBILE_USE_" + name, str(tmp_path / name))


@pytest.mark.e2e
def test_e2e_roundtrip():
    port = _free_port()
    app.state.mobile_relay = MobileRelay()
    srv = _Server(port)
    srv.start()

    base = f"http://127.0.0.1:{port}"

    async def device(url):
        async with websockets.connect(url) as ws:
            reg = json.loads(await ws.recv())
            assert reg["type"] == "registered"
            while True:
                try:
                    wire = json.loads(await ws.recv())
                except Exception:
                    return
                if wire["type"] != "action":
                    continue
                action = wire["action"]
                if action["type"] == "device.apps":
                    result = {
                        "installedCount": 2,
                        "userAppCount": 1,
                        "launchableCount": 1,
                        "apps": [{"label": "Settings", "packageName": "com.android.settings"}],
                    }
                elif action["type"] == "ui.observe":
                    result = {
                        "snapshotId": "snap-e2e",
                        "package": "com.android.settings",
                        "nodes": [{"text": "WLAN", "children": []}],
                    }
                else:
                    result = {"changed": True}
                await ws.send(json.dumps({
                    "type": "result",
                    "request_id": wire["request_id"],
                    "status": "ok",
                    "result": result,
                }))

    def run_cli(*argv):
        proc = subprocess.run(
            [sys.executable, str(REPO / "cli" / "mobile_operator.py"), "--base-url", base, *argv],
            capture_output=True,
            text=True,
            timeout=30,
        )
        return proc.returncode, proc.stdout, proc.stderr

    async def inner():
        dev = asyncio.create_task(device(f"ws://127.0.0.1:{port}/ws/mobile/target?id=dev-e2e"))
        # 等设备 registered + online
        for _ in range(50):
            code, out, _ = await asyncio.to_thread(run_cli, "status", "dev-e2e")
            if code == 0 and '"online": true' in out:
                break
            await asyncio.sleep(0.1)

        code, out, _ = await asyncio.to_thread(run_cli, "status", "dev-e2e")
        assert code == 0, out
        assert '"online": true' in out

        code, out, _ = await asyncio.to_thread(run_cli, "observe", "dev-e2e")
        assert code == 0, out
        assert '"snapshotId": "snap-e2e"' in out

        code, out, _ = await asyncio.to_thread(run_cli, "apps", "dev-e2e")
        assert code == 0, out
        assert '"installedCount": 2' in out

        code, out, _ = await asyncio.to_thread(run_cli, "launch", "dev-e2e", "com.android.settings")
        assert code == 0, out

        code, out, _ = await asyncio.to_thread(run_cli, "home", "dev-e2e")
        assert code == 0, out

        code, out, _ = await asyncio.to_thread(
            run_cli, "tap", "dev-e2e", "100", "200", "--snapshot-id", "snap-e2e"
        )
        assert code == 0, out
        assert '"changed": true' in out

        code, out, _ = await asyncio.to_thread(
            run_cli, "back", "dev-e2e", "--snapshot-id", "snap-e2e"
        )
        assert code == 0, out

        # input 明文不得出现在 CLI 输出
        code, out, _ = await asyncio.to_thread(
            run_cli, "input", "dev-e2e", "super-secret-123", "--snapshot-id", "snap-e2e"
        )
        assert code == 0, out
        assert "super-secret-123" not in out

        dev.cancel()

    try:
        asyncio.run(inner())
    finally:
        srv.stop()


@pytest.mark.e2e
def test_parallel_cli_and_shared_memory(tmp_path, monkeypatch):
    """Two CLI processes race, then a second authorized PC reads the winner's lesson."""
    from cli.mobile_operator import _THREAD_KEYS
    for var in (*_THREAD_KEYS, "MOBILE_USE_TASK_ID"):
        monkeypatch.delenv(var, raising=False)
    from cli.e2e_signer import generate_keypair_hex

    monkeypatch.delenv("MOBILE_USE_ALLOW_INSECURE_DEV")
    application = create_app()
    port = _free_port()
    base = f"http://127.0.0.1:{port}"
    srv = _Server(port, application)
    auth = application.state.client_auth
    phone = "dev-parallel"
    envs = []
    for pc in ("alpha", "beta"):
        _, pub = generate_keypair_hex()
        code = f"FLY-TEST-{pc}"
        auth.register_pairing_code(phone, code)
        rid, _, _ = auth.submit_auth_request(
            code=code, client_id=pc, name=pc, slot="cloud", pubkey=pub,
            hostname=pc, os_info="Linux", username=pc, machine_fingerprint=pc, source_ip="127.0.0.1",
        )
        auth.decide_auth_request(phone, rid, approved=True, trusted=False)
        envs.append(dict(
            os.environ, MOBILE_USE_OPERATOR_TOKEN=auth.poll_auth_request(rid)["access_token"],
            MOBILE_USE_PLAYBOOKS=str(tmp_path / (pc + ".json")),
            MOBILE_USE_STATE_FILE=str(tmp_path / (pc + ".state")),
            MOBILE_USE_SLOT="cloud",
        ))
    script = tmp_path / "skill" / "mobile_operator.py"
    script.parent.mkdir()
    for src in ("mobile_operator.py", "e2e_signer.py"):
        shutil.copy(REPO / "cli" / src, script.parent)

    async def cli(pc, *argv):
        proc = await asyncio.create_subprocess_exec(
            sys.executable, str(script), "--base-url", base, *argv,
            cwd=script.parent, env=envs[pc], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        out, err = await asyncio.wait_for(proc.communicate(), timeout=12)
        assert out, err.decode()
        return proc.returncode, json.loads(out)

    async def serve_phone(ws, launches):
        async for wire in ws:
            msg = json.loads(wire)
            if msg.get("type") != "action":
                continue
            action = msg["action"]
            if action["type"] == "app.launch":
                launches.append(action["packageName"])
                # Keep the first call in flight long enough for the second CLI to start.
                await asyncio.sleep(0.2)
                result = {"packageName": action["packageName"], "changed": True}
                if action.get("taskKey"):
                    result.update(displaySlot=action["displaySlot"], ownerHash=action["taskKey"])
            elif action["type"] == "app.handoff_to_main":
                result = {"takeoverId": "takeover-1"}
            else:
                assert action["type"] == "display.release"
                result = {"released": True}
            await ws.send(json.dumps({
                "type": "result", "request_id": msg["request_id"], "status": "ok", "result": result,
            }))

    async def inner():
        rc, update = await cli(0, "self-update")
        assert rc == 0 and "app_memory_rules.py" in update["updated"]
        async with websockets.connect(f"ws://127.0.0.1:{port}/ws/mobile/target?id={phone}") as ws:
            assert json.loads(await ws.recv())["type"] == "registered"
            launches = []
            device = asyncio.create_task(serve_phone(ws, launches))
            try:
                first, second = await asyncio.gather(
                    cli(0, "launch", phone, "美团"), cli(0, "launch", phone, "淘宝"),
                )
                assert sorted([first[0], second[0]]) == [0, 1]
                blocked = first if first[0] else second
                assert blocked[1]["body"]["error"]["code"] == "slot_busy_other_app"
                assert len(launches) == 1
                winner = launches[0]
                rc, release = await cli(0, "release-display", phone, "--lesson", "在首页打开搜索")
                assert rc == 0 and release["body"]["result"]["memorySync"]["status"] == "ok"
                rc, launch = await cli(1, "launch", phone, winner)
                assert rc == 0
                assert launch["body"]["result"]["appMemory"]["lessons"] == ["在首页打开搜索"]
                rc, _ = await cli(1, "handoff-to-main", phone, "--reason", "登录接管，不记录原文")
                assert rc == 0
                rc, report = await cli(1, "review", phone)
                assert rc == 0 and report["review"]["authHandoff"]
                rc, saved = await cli(1, "release-display", phone)
                assert rc == 0 and saved["body"]["result"]["lessonSource"] == "automatic"
                rc, recalled = await cli(0, "launch", phone, winner)
                shared = recalled["body"]["result"]["appMemory"]
                assert rc == 0 and report["review"]["suggestedLesson"] in shared["lessons"]
                assert "不记录原文" not in str(shared) and "recentHandoffs" not in shared
                assert (await cli(0, "release-display", phone))[0] == 0
                # Concurrent writes to two distinct slots must both survive.
                await asyncio.gather(
                    cli(0, "--slot", "red", "launch", phone, "美团"),
                    cli(0, "--slot", "blue", "launch", phone, "淘宝"),
                )
                state = json.loads((tmp_path / "alpha.state").read_text())
                assert state[phone + ":red"]["lastPackage"] == "com.sankuai.meituan"
                assert state[phone + ":blue"]["lastPackage"] == "com.taobao.taobao"
                assert len(json.loads((tmp_path / "alpha.json").read_text())["traces"]) == 2

                # Two agents using one paired client and the same package must reach the
                # device with different slot names AND task identities.
                replies = await asyncio.gather(
                    cli(0, "--task-id", "orders", "launch", phone, "淘宝"),
                    cli(0, "--task-id", "products", "launch", phone, "淘宝"),
                )
                assert all(rc == 0 for rc, _ in replies)
                jobs = [out["body"]["result"] for _, out in replies]
                assert len({job["displaySlot"] for job in jobs}) == 2
                assert len({job["ownerHash"] for job in jobs}) == 2
                assert launches[-2:] == ["com.taobao.taobao"] * 2
                traces = json.loads((tmp_path / "alpha.json").read_text())["traces"]
                assert len(traces) == 4
            finally:
                await ws.close()
                await device

    srv.start()
    try:
        asyncio.run(inner())
    finally:
        srv.stop()


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v", "-m", "e2e"]))
