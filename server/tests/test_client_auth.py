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


def test_phone_directory_sync_self_heals_after_relay_state_loss_and_ip_change(tmp_path):
    """Simulates Relay restarting with an empty clients_auth.json while phone still trusts Muse."""
    store = ClientAuthStore(tmp_path / "fresh_clients.json")
    priv, pub = generate_keypair_hex()
    attacker_priv, _ = generate_keypair_hex()
    now_ms = int(time.time() * 1000)

    # 1. Phone connects and syncs its authoritative authorized client directory
    stats = store.sync_phone_directory(
        "dev-phone-1",
        [
            {
                "clientId": "cli-muse-lost",
                "name": "Muse 云电脑",
                "slot": "muse",
                "pubkeyHex": pub,
                "hostname": "htch-runtime",
                "os": "Linux 7.0",
                "username": "root",
                "machineFingerprint": "dc5c22dace92",
                "registeredIp": "87.81.226.27",
                "lastIp": "87.81.226.27",
                "createdAtMs": now_ms - 2 * 86400 * 1000,
                "lastActiveAtMs": now_ms - 86400 * 1000,
                "trusted": False,
                "revoked": False,
            }
        ],
    )
    assert stats == {"restored": 1, "updated": 0, "revoked": 0}

    # 2. Wrong private key cannot hijack the rehydration
    bad_ts, bad_sig = sign_refresh_proof("cli-muse-lost", "mbr_client_existing_token_123456", attacker_priv)
    with pytest.raises(ClientAuthError) as exc_bad:
        store.refresh_access_token(
            client_id="cli-muse-lost",
            refresh_token="mbr_client_existing_token_123456",
            ts=bad_ts,
            sig_hex=bad_sig,
            source_ip="104.29.197.140",
        )
    assert exc_bad.value.code == "invalid_signature"

    # 3. Genuine Muse client from a brand-new sandbox IP self-heals with its existing Ed25519 key
    rtok = "mbr_client_existing_token_123456"
    ts, sig = sign_refresh_proof("cli-muse-lost", rtok, priv)
    res = store.refresh_access_token(
        client_id="cli-muse-lost",
        refresh_token=rtok,
        ts=ts,
        sig_hex=sig,
        source_ip="104.29.197.140",
    )
    assert res["rehydrated"] is True
    assert res["access_token"].startswith("mba_")
    rec = store.authenticate_bearer(res["access_token"], "104.29.197.141")
    assert rec["client_id"] == "cli-muse-lost"
    assert rec["last_ip"] == "104.29.197.141"

    # 4. Replaying the exact same refresh signature is rejected
    with pytest.raises(ClientAuthError) as exc_replay:
        store.refresh_access_token(
            client_id="cli-muse-lost",
            refresh_token=rtok,
            ts=ts,
            sig_hex=sig,
            source_ip="104.29.197.140",
        )
    assert exc_replay.value.code == "refresh_replay"

    # 5. Once pinned, a different refresh_token fails even with the right key
    ts2, sig2 = sign_refresh_proof("cli-muse-lost", "mbr_different_token_999999", priv, now_sec=ts + 1)
    with pytest.raises(ClientAuthError) as exc_diff:
        store.refresh_access_token(
            client_id="cli-muse-lost",
            refresh_token="mbr_different_token_999999",
            ts=ts2,
            sig_hex=sig2,
        )
    assert exc_diff.value.code == "invalid_refresh_token"

    # 6. Phone revoking or deleting the client via directory sync kills access & refresh immediately
    stats2 = store.sync_phone_directory("dev-phone-1", [])
    assert stats2["revoked"] == 1
    with pytest.raises(ClientAuthError) as exc_rev:
        store.authenticate_bearer(res["access_token"])
    assert exc_rev.value.code == "invalid_access_token"
    ts3, sig3 = sign_refresh_proof("cli-muse-lost", rtok, priv, now_sec=ts + 2)
    with pytest.raises(ClientAuthError) as exc_rev_refresh:
        store.refresh_access_token(client_id="cli-muse-lost", refresh_token=rtok, ts=ts3, sig_hex=sig3)
    assert exc_rev_refresh.value.code == "client_revoked"
