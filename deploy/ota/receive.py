#!/usr/bin/env python3
"""Restricted SSH receiver for a single encrypted mobile OTA candidate."""
import argparse
import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.parse
import urllib.request
from pathlib import Path

from ota_candidate import SHA, inspect

MAX_APK = 40 * 1024 * 1024
MAX_UPLOAD = MAX_APK + 1024 * 1024


def digest(path):
    with path.open("rb") as f:
        h = hashlib.sha256()
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
        return h.hexdigest()


def read_candidate(tar, tmp):
    with tarfile.open(tar, mode="r:") as t:
        members = t.getmembers()
        if sorted(m.name for m in members) != ["app.apk", "candidate.json"]:
            raise ValueError("unexpected archive members")
        for m in members:
            limit = MAX_APK if m.name == "app.apk" else 4096
            if not m.isfile() or not 0 < m.size <= limit:
                raise ValueError("invalid archive member")
            with t.extractfile(m) as src, (tmp / m.name).open("xb") as dst:
                shutil.copyfileobj(src, dst)
    return json.loads((tmp / "candidate.json").read_text())


def put(src, dst):
    # Move an fsynced file inside the destination filesystem, never through a public partial filename.
    os.chmod(src, 0o644)
    with src.open("rb") as f:
        os.fsync(f.fileno())
    os.replace(src, dst)


def publish(tmp, root, meta, base):
    with (root / ".ota-publish.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        live = root / "latest.json"
        old = json.loads(live.read_text())
        filename = f"tianshangfei-{meta['versionCode']}-{meta['sha256']}.apk"
        target = root / filename
        new = {k: meta[k] for k in ("versionCode", "versionName", "sha256")}
        new.update({"apkUrl": f"{base}/{filename}", "sourceSha": meta["sourceSha"]})
        if old.get("versionCode") == new["versionCode"]:
            if old != new or not target.is_file() or digest(target) != new["sha256"]:
                raise ValueError("same versionCode already published with different bytes")
        else:
            if type(old.get("versionCode")) is not int or new["versionCode"] <= old["versionCode"]:
                raise ValueError("versionCode must increase")
            if target.exists():
                if not target.is_file() or digest(target) != new["sha256"]:
                    raise ValueError("immutable APK path collision")
            else:
                put(tmp / "app.apk", target)
        with urllib.request.urlopen(new["apkUrl"], timeout=20) as response:
            data = response.read(MAX_APK + 1)
        if len(data) > MAX_APK or hashlib.sha256(data).hexdigest() != new["sha256"]:
            raise ValueError("public APK hash mismatch")
        if old != new:
            manifest = tmp / "latest.tmp"
            manifest.write_text(json.dumps(new, sort_keys=True) + "\n")
            put(manifest, live)
        with urllib.request.urlopen(f"{base}/latest.json", timeout=10) as response:
            if json.loads(response.read(8192)) != new:
                raise ValueError("public manifest did not confirm candidate")
        return new


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--updates", type=Path, required=True)
    p.add_argument("--public-base", required=True)
    p.add_argument("--identity", type=Path, required=True)
    p.add_argument("--tools", type=Path, required=True)
    a = p.parse_args()
    base = a.public_base.rstrip("/")
    u = urllib.parse.urlsplit(base)
    if u.scheme != "https" or not u.hostname or u.username or u.query or u.fragment:
        raise ValueError("public update base must use HTTPS")
    call = os.environ.get("SSH_ORIGINAL_COMMAND", "").split()
    if len(call) != 2 or call[0] not in {"mobile-ota-publish", "mobile-ota-verify"} or not SHA.fullmatch(call[1]):
        raise ValueError("invalid publish command")
    mode, commit = call
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix=".ota-", dir=a.updates if mode == "mobile-ota-publish" else None) as work:
        tmp = Path(work)
        encrypted = tmp / "candidate.age"
        payload = sys.stdin.buffer.read(MAX_UPLOAD + 1)
        if not 0 < len(payload) <= MAX_UPLOAD:
            raise ValueError("invalid upload size")
        encrypted.write_bytes(payload)
        tar = tmp / "candidate.tar"
        subprocess.run(["age", "--decrypt", "-i", str(a.identity), "-o", str(tar), str(encrypted)], check=True, timeout=30)
        if tar.stat().st_size > MAX_UPLOAD:
            raise ValueError("invalid archive size")
        meta = read_candidate(tar, tmp)
        if meta != inspect(tmp / "app.apk", a.tools, commit):
            raise ValueError("candidate metadata does not match verified APK")
        if mode == "mobile-ota-verify":
            live = json.loads((a.updates / "latest.json").read_text())
            print(json.dumps({**meta, "verifiedOnly": True,
                              "publishable": meta["versionCode"] > live["versionCode"]}, sort_keys=True))
        else:
            print(json.dumps(publish(tmp, a.updates, meta, base), sort_keys=True))


if __name__ == "__main__":
    main()
