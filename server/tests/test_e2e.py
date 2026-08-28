"""端到端冒烟:真实 uvicorn Relay + mock 设备 WS + CLI 子进程往返(A5 强证据)。

- 起真实 Relay 服务(独立端口)
- mock 设备经 WSS 注册并 online
- CLI 以子进程下发 status/observe/tap/back,input 不入日志
"""
import asyncio
import json
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest
import uvicorn
import websockets

from server.main import app
from server.relay import MobileRelay

REPO = Path(__file__).resolve().parents[2]


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class _Server:
    def __init__(self, port):
        config = uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error")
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


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v", "-m", "e2e"]))
