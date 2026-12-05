"""Unit tests for per-client zero-trust authorization, 1h pairing codes, refresh, and revocation."""
import os
import sys
import time

import pytest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, ROOT)
sys.path.insert(0, os.path.join(ROOT, "cli"))

from e2e_signer import generate_keypair_hex, sign_action, sign_refresh_proof  # noqa: E402
from server.client_auth import ACCESS_TTL_SEC, IDLE_TTL_SEC, MAX_TTL_SEC, ClientAuthError, ClientAuthStore  # noqa: E402


def test_pairing_approve_auth_refresh_and_revoke(tmp_path):
    store = ClientAuthStore(tmp_path / "clients.json")
    priv, pub = generate_keypair_hex()

    # 1. Phone registers a 1-hour pairing code
    store.register_pairing_code("dev-phone-1", "FLY-AB23-CD45")

    # 2. Computer submits auth request with local machine info
    req_id, target_id, payload = store.submit_auth_request(
        code="FLY-AB23-CD45",
        client_id="cli-muse01",
        name="Muse云电脑",
        slot="muse",
        pubkey=pub,
        hostname="muse-host",
        os_info="Linux 6.8 (x86_64)",
        username="ubuntu",
        machine_fingerprint="abcdef123456",
        source_ip="118.1.2.3",
    )
    assert target_id == "dev-phone-1"
    assert payload["sourceIp"] == "118.1.2.3"
    assert store.poll_auth_request(req_id)["status"] == "pending"

    # 3. Phone approves
    assert store.decide_auth_request("dev-phone-1", req_id, approved=True, trusted=False) is True
    approved = store.poll_auth_request(req_id)
    assert approved["status"] == "approved"
    access_token = approved["access_token"]
    refresh_token = approved["refresh_token"]

    # Pairing code is single-use: second request with same code fails
    with pytest.raises(ClientAuthError) as exc:
        store.submit_auth_request(
            code="FLY-AB23-CD45",
            client_id="cli-other",
            name="Other",
            slot="other",
            pubkey=pub,
            hostname="x",
            os_info="x",
            username="x",
            machine_fingerprint="x",
            source_ip="9.9.9.9",
        )
    assert exc.value.code == "invalid_pairing_code"

    # 4. Access token works
    rec = store.authenticate_bearer(access_token, "118.1.2.4")
    assert rec["client_id"] == "cli-muse01"
    assert rec["last_ip"] == "118.1.2.4"

    # 5. Refresh with Ed25519 proof-of-possession rotates access token
    ts, sig = sign_refresh_proof("cli-muse01", refresh_token, priv)
    refreshed = store.refresh_access_token(
        client_id="cli-muse01",
        refresh_token=refresh_token,
        ts=ts,
        sig_hex=sig,
        source_ip="118.1.2.5",
    )
    assert refreshed["access_token"] != access_token
    assert store.authenticate_bearer(refreshed["access_token"])["client_id"] == "cli-muse01"

    # 6. Idle > 7 days fails
    store._clients["cli-muse01"]["last_active_at"] = int(time.time()) - IDLE_TTL_SEC - 10
    with pytest.raises(ClientAuthError) as exc2:
        store.authenticate_bearer(refreshed["access_token"])
    assert exc2.value.code == "client_idle_expired"

    # 7. Active within 7 days but > 30 days since grant fails (unless trusted)
    store._clients["cli-muse01"]["last_active_at"] = int(time.time())
    store._clients["cli-muse01"]["created_at"] = int(time.time()) - MAX_TTL_SEC - 10
    with pytest.raises(ClientAuthError) as exc3:
        store.authenticate_bearer(refreshed["access_token"])
    assert exc3.value.code == "client_expired"

    # Trusted bypasses TTL
    assert store.set_trusted("dev-phone-1", "cli-muse01", True) is True
    assert store.authenticate_bearer(refreshed["access_token"])["trusted"] is True

    # 8. Phone instant revoke kills both access & refresh tokens
    assert store.revoke_client("dev-phone-1", "cli-muse01") is True
    with pytest.raises(ClientAuthError):
        store.authenticate_bearer(refreshed["access_token"])
    with pytest.raises(ClientAuthError):
        store.refresh_access_token(client_id="cli-muse01", refresh_token=refresh_token, ts=ts, sig_hex=sig)

    # 9. v2 sign_action includes clientId
    signed = sign_action("dev-phone-1", {"type": "device.status"}, priv, client_id="cli-muse01")
    assert signed["_e2e"]["v"] == 2
    assert signed["_e2e"]["clientId"] == "cli-muse01"
