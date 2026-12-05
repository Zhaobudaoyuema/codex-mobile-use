#!/usr/bin/env python3
"""Inspect an APK and describe the exact signed bytes selected for OTA."""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path

PACKAGE = "com.tianshangfei.mobileuse"
SIGNER = "7d5a022170201158f8dcbd90ad5f9d6235b218d159131f3aee56438c05fc76b0"
SHA = re.compile(r"[0-9a-f]{40}")


def inspect(apk, tools, commit):
    if not SHA.fullmatch(commit):
        raise ValueError("a full commit SHA is required")
    badging = subprocess.check_output([str(tools / "aapt"), "dump", "badging", str(apk)], text=True)
    line = re.search(r"^package: name='([^']+)' versionCode='([1-9][0-9]*)' versionName='([^']+)'", badging, re.M)
    if not line or line[1] != PACKAGE or not re.fullmatch(r"[0-9][A-Za-z0-9._-]{0,63}", line[3]):
        raise ValueError("unexpected APK package or version")
    certs = subprocess.check_output([str(tools / "apksigner"), "verify", "--print-certs", str(apk)], text=True)
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$", certs, re.M)
    if [d.lower() for d in digests] != [SIGNER]:
        raise ValueError("APK signing certificate does not match production")
    return {"sourceSha": commit, "versionCode": int(line[2]), "versionName": line[3],
            "sha256": hashlib.sha256(apk.read_bytes()).hexdigest()}


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--apk", type=Path, required=True)
    p.add_argument("--tools", type=Path, required=True)
    p.add_argument("--commit", required=True)
    a = p.parse_args()
    print(json.dumps(inspect(a.apk, a.tools, a.commit), sort_keys=True))
