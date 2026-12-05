#!/usr/bin/env python3
"""可选诊断兜底：用电脑已授权的 adb 启动后台助手；正常流程请用手机内无线调试配对。"""
from __future__ import annotations

import argparse
import re
import shlex
import subprocess
import sys

AUTHORITY = "com.tianshangfei.mobileuse.helper"
EXPECTED_PACKAGE = "com.tianshangfei.mobileuse"
EXPECTED_HELPER = "com.tianshangfei.mobileuse.background.FlyHelperMain"


def parse_launch_info(output: str) -> dict[str, str]:
    """严格解析 content call 的 Bundle 文本，不执行其中任何文本。"""
    values: dict[str, str] = {}
    for key in ("package", "uid", "apk", "helper", "cert", "nonce"):
        match = re.search(rf"(?:^|[,{{]\s*){re.escape(key)}=([^,\]\}}]+)", output)
        if not match:
            raise ValueError(f"launch_info missing {key}; enable background mode in the app first")
        values[key] = match.group(1).strip()
    if values["package"] != EXPECTED_PACKAGE or values["helper"] != EXPECTED_HELPER:
        raise ValueError("unexpected helper identity")
    if not values["uid"].isdigit() or not re.fullmatch(r"[0-9a-f]{64}", values["cert"]):
        raise ValueError("invalid helper identity fields")
    if not values["apk"].startswith("/") or not values["apk"].endswith(".apk"):
        raise ValueError("invalid APK path")
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,64}", values["nonce"]):
        raise ValueError("invalid one-time nonce")
    return values


def adb_command(adb: str, serial: str | None) -> list[str]:
    return [adb, *(["-s", serial] if serial else [])]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb", help="adb executable path")
    parser.add_argument("--serial", help="device serial from adb devices")
    args = parser.parse_args()
    base = adb_command(args.adb, args.serial)
    try:
        result = subprocess.run(
            [*base, "shell", "content", "call", "--uri", f"content://{AUTHORITY}", "--method", "launch_info"],
            check=True,
            capture_output=True,
            text=True,
            timeout=20,
        )
        info = parse_launch_info(result.stdout)
        command = (
            f"CLASSPATH={shlex.quote(info['apk'])} app_process /system/bin "
            f"--nice-name={EXPECTED_PACKAGE}:helper {shlex.quote(info['helper'])} "
            f"{shlex.quote(info['package'])} {info['uid']} {info['cert']}"
        )
        print("后台助手已请求启动；保持此终端运行，Ctrl+C 会停用助手并销毁虚拟屏。", flush=True)
        process = subprocess.Popen([*base, "shell", command], stdin=subprocess.PIPE, text=True)
        assert process.stdin is not None
        process.stdin.write(info["nonce"] + "\n")
        process.stdin.flush()
        process.stdin.close()
        try:
            return process.wait()
        except KeyboardInterrupt:
            process.terminate()
            process.wait(timeout=10)
            return 130
        finally:
            subprocess.run(
                [*base, "shell", "content", "call", "--uri", f"content://{AUTHORITY}", "--method", "shutdown"],
                capture_output=True,
                text=True,
                timeout=20,
                check=False,
            )
    except (subprocess.SubprocessError, ValueError, OSError) as exc:
        print(f"启动失败：{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
