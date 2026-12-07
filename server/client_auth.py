"""Per-client zero-trust authorization & token store for mobile-use Relay.

Security model:
- Pairing codes are generated ONLY by the authenticated phone (valid 1 hour, single-use).
- Each computer generates its own Ed25519 keypair locally; private key never leaves that computer.
- Phone explicitly approves each computer and stores its pubkey locally as the root of trust.
- Access tokens expire in 24h; refresh tokens enforce 7-day idle expiry + 30-day max TTL (unless trusted)
  and require Ed25519 proof-of-possession on every refresh.
- Phone can revoke any individual computer instantly over WS.
"""
from __future__ import annotations

import json
import os
import secrets
import sys
import time
from pathlib import Path
from typing import Any

# Reuse zero-dep RFC 8032 Ed25519 verify from cli/e2e_signer.py
_CLI_DIR = str(Path(__file__).resolve().parent.parent / "cli")
if _CLI_DIR not in sys.path:
    sys.path.insert(0, _CLI_DIR)
from e2e_signer import ed25519_verify  # noqa: E402

ACCESS_TTL_SEC = 24 * 3600
IDLE_TTL_SEC = 7 * 24 * 3600
MAX_TTL_SEC = 30 * 24 * 3600
PAIRING_TTL_SEC = 3600
PENDING_TTL_SEC = 300


class ClientAuthError(Exception):
    def __init__(self, status_code: int, code: str, message: str):
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.message = message


class ClientAuthStore:
    def __init__(self, storage_path: Path | None = None):
        if storage_path is None:
            default_path = Path(__file__).resolve().parent.parent / "clients_auth.json"
            storage_path = Path(os.getenv("MOBILE_USE_CLIENTS_FILE", str(default_path)))
        self.storage_path = storage_path
        self._clients: dict[str, dict[str, Any]] = {}
        self._pairing_codes: dict[str, dict[str, Any]] = {}
        self._pending_requests: dict[str, dict[str, Any]] = {}
        self._used_refresh_sigs: dict[str, float] = {}
        self._load()

    def _load(self) -> None:
        try:
            data = json.loads(self.storage_path.read_text(encoding="utf-8"))
            if isinstance(data, dict) and isinstance(data.get("clients"), dict):
                self._clients = data["clients"]
        except (FileNotFoundError, OSError, json.JSONDecodeError):
            self._clients = {}

    def _save(self) -> None:
        try:
            self.storage_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.storage_path.with_suffix(".tmp")
            tmp.write_text(json.dumps({"clients": self._clients}, ensure_ascii=False, indent=2), encoding="utf-8")
            os.chmod(tmp, 0o600)
            tmp.replace(self.storage_path)
        except OSError:
            pass

    def register_pairing_code(self, target_id: str, code: str, expires_at_ms: int | None = None) -> None:
        norm = code.strip().upper()
        if not norm or len(norm) < 8:
            return
        now = time.time()
        exp_sec = (expires_at_ms / 1000.0) if expires_at_ms else (now + PAIRING_TTL_SEC)
        # Cap at 1 hour + small clock skew buffer
        exp_sec = min(exp_sec, now + PAIRING_TTL_SEC + 60)
        self._prune(now)
        self._pairing_codes[norm] = {
            "target_id": target_id,
            "expires_at": exp_sec,
            "used": False,
        }

    def submit_auth_request(
        self,
        *,
        code: str,
        client_id: str,
        name: str,
        slot: str,
        pubkey: str,
        hostname: str,
        os_info: str,
        username: str,
        machine_fingerprint: str,
        source_ip: str,
    ) -> tuple[str, str, dict[str, Any]]:
        now = time.time()
        self._prune(now)
        norm = code.strip().upper()
        entry = self._pairing_codes.get(norm)
        if not entry or entry.get("used") or now > entry.get("expires_at", 0):
            raise ClientAuthError(401, "invalid_pairing_code", "pairing code is invalid, already used, or expired (1h limit)")
        pub = pubkey.strip().lower()
        if len(pub) != 64:
            raise ClientAuthError(400, "invalid_pubkey", "pubkey must be 64-char hex Ed25519 public key")
        try:
            bytes.fromhex(pub)
        except ValueError as exc:
            raise ClientAuthError(400, "invalid_pubkey", "invalid pubkey hex") from exc

        request_id = f"req-{secrets.token_hex(8)}"
        target_id = entry["target_id"]
        req_payload = {
            "requestId": request_id,
            "clientId": client_id.strip()[:64],
            "name": name.strip()[:64] or client_id.strip()[:32],
            "slot": slot.strip()[:32] or "default",
            "pubkeyHex": pub,
            "hostname": hostname.strip()[:64],
            "os": os_info.strip()[:64],
            "username": username.strip()[:64],
            "machineFingerprint": machine_fingerprint.strip()[:32],
            "sourceIp": source_ip[:64],
            "createdAtMs": int(now * 1000),
        }
        self._pending_requests[request_id] = {
            "status": "pending",
            "code": norm,
            "target_id": target_id,
            "payload": req_payload,
            "expires_at": now + PENDING_TTL_SEC,
        }
        return request_id, target_id, req_payload

    def decide_auth_request(self, target_id: str, request_id: str, approved: bool, trusted: bool = False) -> bool:
        req = self._pending_requests.get(request_id)
        if not req or req.get("target_id") != target_id or req.get("status") != "pending":
            return False
        now = time.time()
        if not approved:
            req["status"] = "rejected"
            return True

        # Burn the 1-time pairing code immediately upon approval
        code = req.get("code")
        if code and code in self._pairing_codes:
            self._pairing_codes[code]["used"] = True

        p = req["payload"]
        client_id = p["clientId"]
        access_token = f"mba_{secrets.token_urlsafe(32)}"
        refresh_token = f"mbr_{secrets.token_urlsafe(36)}"
        access_exp = int(now + ACCESS_TTL_SEC)

        self._clients[client_id] = {
            "client_id": client_id,
            "target_id": target_id,
            "name": p["name"],
            "slot": p["slot"],
            "pubkey": p["pubkeyHex"],
            "hostname": p["hostname"],
            "os": p["os"],
            "username": p["username"],
            "machine_fingerprint": p["machineFingerprint"],
            "registered_ip": p["sourceIp"],
            "last_ip": p["sourceIp"],
            "created_at": int(now),
            "last_active_at": int(now),
            "trusted": bool(trusted),
            "revoked": False,
            "access_token": access_token,
            "access_expires_at": access_exp,
            "refresh_token": refresh_token,
        }
        self._save()

        req["status"] = "approved"
        req["result"] = {
            "status": "approved",
            "client_id": client_id,
            "target_id": target_id,
            "slot": p["slot"],
            "trusted": bool(trusted),
            "access_token": access_token,
            "refresh_token": refresh_token,
            "access_expires_at": access_exp,
        }
        return True

    def poll_auth_request(self, request_id: str) -> dict[str, Any]:
        now = time.time()
        self._prune(now)
        req = self._pending_requests.get(request_id)
        if not req:
            raise ClientAuthError(404, "request_not_found", "authorization request not found or expired")
        status = req.get("status")
        if status == "pending":
            return {"status": "pending"}
        if status == "rejected":
            self._pending_requests.pop(request_id, None)
            return {"status": "rejected"}
        if status == "approved":
            res = req.get("result") or {"status": "approved"}
            self._pending_requests.pop(request_id, None)
            return res
        return {"status": "expired"}

    def authenticate_bearer(self, token: str, source_ip: str = "") -> dict[str, Any] | None:
        """Validate a per-client access_token; returns client record or raises ClientAuthError if invalid/expired."""
        if not token.startswith("mba_"):
            return None
        now = int(time.time())
        for rec in self._clients.values():
            if secrets.compare_digest(rec.get("access_token", ""), token):
                self._check_client_active(rec, now)
                if now > int(rec.get("access_expires_at", 0)):
                    raise ClientAuthError(401, "access_token_expired", "access token expired; refresh required")
                rec["last_active_at"] = now
                if source_ip:
                    rec["last_ip"] = source_ip
                self._save()
                return rec
        raise ClientAuthError(401, "invalid_access_token", "access token not recognized or revoked")

    def refresh_access_token(
        self,
        *,
        client_id: str,
        refresh_token: str,
        ts: int,
        sig_hex: str,
        source_ip: str = "",
    ) -> dict[str, Any]:
        now = int(time.time())
        if abs(now - ts) > 90:
            raise ClientAuthError(401, "timestamp_skew", "refresh timestamp skew exceeds 90s")
        self._prune(now)
        sig_norm = sig_hex.strip().lower()
        replay_key = f"{client_id}:{ts}:{sig_norm}"
        if replay_key in self._used_refresh_sigs:
            raise ClientAuthError(401, "refresh_replay", "refresh proof already used")

        rec = self._clients.get(client_id)
        if not rec:
            raise ClientAuthError(401, "invalid_refresh_token", "refresh token invalid or revoked")
        self._check_client_active(rec, now)

        stored_rtok = rec.get("refresh_token", "")
        rehydrating = not stored_rtok
        if rehydrating:
            # Self-healing recovery from phone-synced authoritative pubkey directory:
            # requires valid client-held mbr_ token + Ed25519 signature verified against phone pubkey.
            if not refresh_token.startswith("mbr_") or len(refresh_token) < 16:
                raise ClientAuthError(401, "invalid_refresh_token", "refresh token invalid or revoked")
        elif not secrets.compare_digest(stored_rtok, refresh_token):
            raise ClientAuthError(401, "invalid_refresh_token", "refresh token invalid or revoked")

        try:
            pub_bytes = bytes.fromhex(rec["pubkey"])
            sig_bytes = bytes.fromhex(sig_norm)
        except ValueError as exc:
            raise ClientAuthError(401, "invalid_signature", "invalid refresh proof hex") from exc
        msg = f"refresh|{client_id}|{ts}|{refresh_token}".encode("utf-8")
        if not ed25519_verify(pub_bytes, msg, sig_bytes):
            raise ClientAuthError(401, "invalid_signature", "Ed25519 refresh proof verification failed")

        self._used_refresh_sigs[replay_key] = float(now)
        if rehydrating:
            rec["refresh_token"] = refresh_token
            rec.pop("synced_from_phone", None)

        new_access = f"mba_{secrets.token_urlsafe(32)}"
        new_exp = now + ACCESS_TTL_SEC
        rec["access_token"] = new_access
        rec["access_expires_at"] = new_exp
        rec["last_active_at"] = now
        if source_ip:
            rec["last_ip"] = source_ip
        self._save()
        return {
            "status": "ok",
            "client_id": client_id,
            "access_token": new_access,
            "access_expires_at": new_exp,
            "trusted": bool(rec.get("trusted", False)),
            "rehydrated": rehydrating,
        }

    def sync_phone_directory(self, target_id: str, clients: list[dict[str, Any]]) -> dict[str, int]:
        """Reconcile Relay client records from the phone's authoritative pubkey directory.

        Phone is the root of trust: syncing public keys allows computers whose Relay state was lost
        (e.g. after server restart/migration) to self-heal via Ed25519 proof without re-pairing,
        while preserving instant revocation and trust state from the phone.
        """
        if not target_id or not isinstance(clients, list):
            return {"restored": 0, "updated": 0, "revoked": 0}
        now = int(time.time())
        seen_ids: set[str] = set()
        restored = 0
        updated = 0
        revoked_count = 0
        changed = False

        for item in clients:
            if not isinstance(item, dict):
                continue
            client_id = str(item.get("clientId") or item.get("client_id") or "").strip()[:64]
            pub = str(item.get("pubkeyHex") or item.get("pubkey") or "").strip().lower()
            if not client_id or len(pub) != 64:
                continue
            try:
                bytes.fromhex(pub)
            except ValueError:
                continue
            seen_ids.add(client_id)

            raw_created = item.get("createdAtMs")
            if raw_created is not None:
                created_sec = int(raw_created) // 1000
            else:
                created_sec = int(item.get("created_at") or now)
            raw_last_active = item.get("lastActiveAtMs")
            if raw_last_active is not None:
                last_active_sec = int(raw_last_active) // 1000
            else:
                last_active_sec = int(item.get("last_active_at") or created_sec)
            trusted = bool(item.get("trusted", False))
            revoked = bool(item.get("revoked", False))

            existing = self._clients.get(client_id)
            if existing is not None:
                if existing.get("target_id") != target_id:
                    continue
                rec_changed = False
                if bool(existing.get("trusted", False)) != trusted:
                    existing["trusted"] = trusted
                    rec_changed = True
                if revoked and not existing.get("revoked"):
                    existing["revoked"] = True
                    existing["access_token"] = ""
                    existing["refresh_token"] = ""
                    revoked_count += 1
                    rec_changed = True
                elif existing.get("pubkey") != pub:
                    existing["pubkey"] = pub
                    existing["access_token"] = ""
                    existing["refresh_token"] = ""
                    rec_changed = True
                if last_active_sec > int(existing.get("last_active_at", 0)):
                    existing["last_active_at"] = last_active_sec
                    rec_changed = True
                for src_k, dst_k, limit in (
                    ("name", "name", 64),
                    ("slot", "slot", 32),
                    ("hostname", "hostname", 64),
                    ("os", "os", 64),
                    ("username", "username", 64),
                    ("machineFingerprint", "machine_fingerprint", 32),
                ):
                    val = str(item.get(src_k) or "").strip()[:limit]
                    if val and existing.get(dst_k) != val:
                        existing[dst_k] = val
                        rec_changed = True
                if rec_changed:
                    updated += 1
                    changed = True
            else:
                if revoked:
                    continue
                self._clients[client_id] = {
                    "client_id": client_id,
                    "target_id": target_id,
                    "name": str(item.get("name") or client_id).strip()[:64] or client_id,
                    "slot": str(item.get("slot") or "default").strip()[:32] or "default",
                    "pubkey": pub,
                    "hostname": str(item.get("hostname") or "").strip()[:64],
                    "os": str(item.get("os") or "").strip()[:64],
                    "username": str(item.get("username") or "").strip()[:64],
                    "machine_fingerprint": str(item.get("machineFingerprint") or "").strip()[:32],
                    "registered_ip": str(item.get("registeredIp") or "").strip()[:64],
                    "last_ip": str(item.get("lastIp") or item.get("registeredIp") or "").strip()[:64],
                    "created_at": created_sec,
                    "last_active_at": last_active_sec,
                    "trusted": trusted,
                    "revoked": False,
                    "access_token": "",
                    "access_expires_at": 0,
                    "refresh_token": "",
                    "synced_from_phone": True,
                }
                restored += 1
                changed = True

        # Revoke any stale records for this phone that were deleted from the phone's directory
        for cid, rec in list(self._clients.items()):
            if rec.get("target_id") != target_id or cid in seen_ids or rec.get("revoked"):
                continue
            if now - int(rec.get("created_at", 0)) > 60:
                rec["revoked"] = True
                rec["access_token"] = ""
                rec["refresh_token"] = ""
                revoked_count += 1
                changed = True

        if changed:
            self._save()
        return {"restored": restored, "updated": updated, "revoked": revoked_count}

    def revoke_client(self, target_id: str, client_id: str) -> bool:
        rec = self._clients.get(client_id)
        if not rec or rec.get("target_id") != target_id:
            return False
        rec["revoked"] = True
        rec["access_token"] = ""
        rec["refresh_token"] = ""
        self._save()
        return True

    def set_trusted(self, target_id: str, client_id: str, trusted: bool) -> bool:
        rec = self._clients.get(client_id)
        if not rec or rec.get("target_id") != target_id:
            return False
        rec["trusted"] = bool(trusted)
        self._save()
        return True

    def _check_client_active(self, rec: dict[str, Any], now: int) -> None:
        if rec.get("revoked"):
            raise ClientAuthError(401, "client_revoked", "this computer's authorization was revoked on the phone")
        if not rec.get("trusted"):
            if now - int(rec.get("last_active_at", 0)) > IDLE_TTL_SEC:
                raise ClientAuthError(401, "client_idle_expired", "computer idle > 7 days; request a new pairing code")
            if now - int(rec.get("created_at", 0)) > MAX_TTL_SEC:
                raise ClientAuthError(401, "client_expired", "30-day authorization expired; request a new pairing code")

    def _prune(self, now: float) -> None:
        for k in [k for k, v in self._pairing_codes.items() if now > v.get("expires_at", 0) or v.get("used")]:
            self._pairing_codes.pop(k, None)
        for k in [k for k, v in self._pending_requests.items() if now > v.get("expires_at", 0)]:
            self._pending_requests.pop(k, None)
        for k in [k for k, ts in self._used_refresh_sigs.items() if now - ts > 180]:
            self._used_refresh_sigs.pop(k, None)
