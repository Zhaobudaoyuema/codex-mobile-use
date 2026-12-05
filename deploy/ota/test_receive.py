import hashlib
import io
import json
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from receive import publish, read_candidate


class Response(io.BytesIO):
    pass


class ReceiverTest(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.addCleanup(self.d.cleanup)
        self.root = Path(self.d.name)
        self.stage = self.root / "stage"
        self.stage.mkdir()
        self.apk = b"synthetic bytes only"
        self.meta = {"versionCode": 57, "versionName": "0.13.4", "sourceSha": "a" * 40,
                     "sha256": hashlib.sha256(self.apk).hexdigest()}
        self.live = self.root / "latest.json"
        self.backup = b'{"versionCode":56,"versionName":"0.13.3"}'
        self.live.write_bytes(self.backup)
        (self.stage / "app.apk").write_bytes(self.apk)
        self.base = "https://test.invalid/updates"

    def public(self, url, timeout):
        return Response((self.root / url.split("/")[-1]).read_bytes())

    def test_publish_and_retry_uses_same_bytes(self):
        with patch("receive.urllib.request.urlopen", self.public):
            first = publish(self.stage, self.root, self.meta, self.base)
            retry = publish(self.stage, self.root, self.meta, self.base)
        self.assertEqual(first, retry)
        self.assertEqual(first, json.loads(self.live.read_text()))
        self.assertEqual((self.root / first["apkUrl"].split("/")[-1]).read_bytes(), self.apk)

    def test_version_cannot_go_back_or_overwrite(self):
        with patch("receive.urllib.request.urlopen", self.public):
            for version in (55, 56):
                with self.assertRaises(ValueError):
                    publish(self.stage, self.root, {**self.meta, "versionCode": version}, self.base)
        self.assertEqual(self.live.read_bytes(), self.backup)

    def test_bad_download_does_not_switch_manifest(self):
        with patch("receive.urllib.request.urlopen", lambda *_a, **_k: Response(b"wrong")):
            with self.assertRaisesRegex(ValueError, "public APK hash mismatch"):
                publish(self.stage, self.root, self.meta, self.base)
        self.assertEqual(self.live.read_bytes(), self.backup)

    def test_tar_refuses_extra_and_traversal(self):
        f = self.root / "bundle.tar"
        with tarfile.open(f, "w") as t:
            t.add(self.stage / "app.apk", arcname="../app.apk")
        with self.assertRaises(ValueError):
            read_candidate(f, self.stage)


if __name__ == "__main__":
    unittest.main()
