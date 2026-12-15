"""Per-phone persistence for abstract navigation lessons and routes."""
from __future__ import annotations

import json
import os
import tempfile
import time
from pathlib import Path

from cli.app_memory_rules import merge_apps


def _default_storage_path() -> Path:
    explicit = os.getenv("MOBILE_USE_MEMORY_FILE", "").strip()
    if explicit:
        return Path(explicit)
    clients_file = os.getenv("MOBILE_USE_CLIENTS_FILE", "").strip()
    if clients_file:
        return Path(clients_file).parent / "app_memory.json"
    return Path(__file__).resolve().parent.parent / "app_memory.json"


class AppMemoryStore:
    """Like MobileRelay, owned by the single Relay event loop."""

    def __init__(self, storage_path: Path | None = None):
        self.storage_path = storage_path or _default_storage_path()
        self._targets = {}
        self._load_failed = False
        try:
            data = json.loads(self.storage_path.read_text(encoding="utf-8"))
            if not isinstance(data, dict) or not isinstance(data.get("targets"), dict):
                raise ValueError("invalid memory store")
            now = int(time.time())
            for target, bucket in data["targets"].items():
                self._targets[target] = {
                    "updatedAt": int(bucket["updatedAt"]),
                    "apps": merge_apps({}, bucket["apps"], now),
                }
        except FileNotFoundError:
            pass
        except (OSError, AttributeError, KeyError, TypeError, ValueError):
            # Preserve unreadable data for recovery without taking down dispatch.
            self._load_failed = True

    def _save(self, targets: dict) -> None:
        self.storage_path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=self.storage_path.parent, delete=False,
        ) as tmp:
            path = Path(tmp.name)
            try:
                json.dump({"targets": targets}, tmp, ensure_ascii=False)
                tmp.flush()
                os.fsync(tmp.fileno())
                tmp.close()
                path.replace(self.storage_path)
            finally:
                path.unlink(missing_ok=True)

    def get_target_memory(self, target_id: str) -> dict:
        if self._load_failed:
            raise OSError("memory store unavailable")
        entry = self._targets.get(target_id, {"updatedAt": 0, "apps": {}})
        return {"target_id": target_id, **entry}

    def merge_target_memory(self, target_id: str, incoming_apps: dict) -> dict:
        current = self.get_target_memory(target_id)
        now = int(time.time())
        apps = merge_apps(current["apps"], incoming_apps, now)
        if apps != current["apps"]:
            targets = {**self._targets, target_id: {"updatedAt": now, "apps": apps}}
            self._save(targets)
            self._targets = targets
        return self.get_target_memory(target_id)
