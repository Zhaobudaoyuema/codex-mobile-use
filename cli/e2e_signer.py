"""Zero-dependency RFC 8032 Ed25519 end-to-end action signer for mobile-use CLI.

The private key stays exclusively on the operator machine (~/.config/mobile-use/operator.env).
The Relay server never sees the private key and cannot forge or tamper with actions.
"""
from __future__ import annotations

import hashlib
import json
import secrets
import time
from typing import Any

# RFC 8032 Ed25519 curve constants
_P = (1 << 255) - 19
_L = (1 << 252) + 27742317777372353535851937790883648493
_D = (-121665 * pow(121666, _P - 2, _P)) % _P
_I = pow(2, (_P - 1) // 4, _P)


def _xrecover(y: int) -> int:
    xx = (y * y - 1) * pow(_D * y * y + 1, _P - 2, _P) % _P
    x = pow(xx, (_P + 3) // 8, _P)
    if (x * x - xx) % _P != 0:
        x = (x * _I) % _P
    if x % 2 != 0:
        x = _P - x
    return x


_BY = (4 * pow(5, _P - 2, _P)) % _P
_BX = _xrecover(_BY)
_B = (_BX % _P, _BY % _P, 1, (_BX * _BY) % _P)
_IDENTITY = (0, 1, 1, 0)


def _point_add(p1: tuple[int, int, int, int], p2: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    x1, y1, z1, t1 = p1
    x2, y2, z2, t2 = p2
    a = ((y1 - x1) * (y2 - x2)) % _P
    b = ((y1 + x1) * (y2 + x2)) % _P
    c = (2 * _D * t1 * t2) % _P
    d = (2 * z1 * z2) % _P
    e = (b - a) % _P
    f = (d - c) % _P
    g = (d + c) % _P
    h = (b + a) % _P
    return ((e * f) % _P, (g * h) % _P, (f * g) % _P, (e * h) % _P)


def _point_mul(s: int, p: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    acc = _IDENTITY
    addend = p
    while s > 0:
        if s & 1:
            acc = _point_add(acc, addend)
        addend = _point_add(addend, addend)
        s >>= 1
    return acc


def _point_encode(p: tuple[int, int, int, int]) -> bytes:
    x, y, z, _ = p
    zi = pow(z, _P - 2, _P)
    ax = (x * zi) % _P
    ay = (y * zi) % _P
    out = bytearray(ay.to_bytes(32, "little"))
    if ax & 1:
        out[31] |= 0x80
    return bytes(out)


def _point_decode(data: bytes) -> tuple[int, int, int, int] | None:
    if len(data) != 32:
        return None
    raw = bytearray(data)
    sign = (raw[31] >> 7) & 1
    raw[31] &= 0x7F
    y = int.from_bytes(raw, "little")
    if y >= _P:
        return None
    u = (y * y - 1) % _P
    v = (_D * y * y + 1) % _P
    v3 = (v * v * v) % _P
    v7 = (v3 * v3 * v) % _P
    x = (u * v3 * pow((u * v7) % _P, (_P - 5) // 8, _P)) % _P
    vxx = (v * x * x) % _P
    if vxx == u:
        pass
    elif vxx == (-u) % _P:
        x = (x * _I) % _P
    else:
        return None
    if x == 0 and sign == 1:
        return None
    if (x & 1) != sign:
        x = _P - x
    return (x, y, 1, (x * y) % _P)


def _clamp_scalar(digest_low32: bytes) -> int:
    buf = bytearray(digest_low32)
    buf[0] &= 248
    buf[31] &= 127
    buf[31] |= 64
    return int.from_bytes(buf, "little")


def generate_keypair_hex() -> tuple[str, str]:
    """Return (private_seed_hex_64, public_key_hex_64)."""
    seed = secrets.token_bytes(32)
    return seed.hex(), ed25519_public_key(seed).hex()


def ed25519_public_key(seed: bytes) -> bytes:
    if len(seed) != 32:
        raise ValueError("Ed25519 seed must be 32 bytes")
    h = hashlib.sha512(seed).digest()
    a = _clamp_scalar(h[:32])
    return _point_encode(_point_mul(a, _B))


def ed25519_sign(seed: bytes, message: bytes) -> bytes:
    if len(seed) != 32:
        raise ValueError("Ed25519 seed must be 32 bytes")
    h = hashlib.sha512(seed).digest()
    a = _clamp_scalar(h[:32])
    prefix = h[32:]
    pub = _point_encode(_point_mul(a, _B))
    r = int.from_bytes(hashlib.sha512(prefix + message).digest(), "little") % _L
    R = _point_encode(_point_mul(r, _B))
    k = int.from_bytes(hashlib.sha512(R + pub + message).digest(), "little") % _L
    s = (r + k * a) % _L
    return R + s.to_bytes(32, "little")


def ed25519_verify(pubkey: bytes, message: bytes, signature: bytes) -> bool:
    if len(pubkey) != 32 or len(signature) != 64:
        return False
    A = _point_decode(pubkey)
    R = _point_decode(signature[:32])
    if A is None or R is None:
        return False
    s = int.from_bytes(signature[32:], "little")
    if s >= _L:
        return False
    k = int.from_bytes(hashlib.sha512(signature[:32] + pubkey + message).digest(), "little") % _L
    return _point_encode(_point_mul(s, _B)) == _point_encode(_point_add(R, _point_mul(k, A)))


def sign_action(
    target_id: str,
    action: dict[str, Any],
    private_key_hex: str,
    *,
    client_id: str | None = None,
    now_sec: int | None = None,
    nonce: str | None = None,
) -> dict[str, Any]:
    """Attach a verifiable Ed25519 E2E envelope (v2 per-client or v1 legacy) to an action dict."""
    seed = bytes.fromhex(private_key_hex.strip())
    clean_action = {k: v for k, v in action.items() if k != "_e2e"}
    payload_json = json.dumps(clean_action, separators=(",", ":"), sort_keys=True, ensure_ascii=False)
    ts = int(time.time()) if now_sec is None else int(now_sec)
    used_nonce = nonce or secrets.token_hex(12)
    if client_id:
        signing_input = f"v2|{target_id}|{client_id}|{ts}|{used_nonce}|{payload_json}".encode("utf-8")
        sig_hex = ed25519_sign(seed, signing_input).hex()
        env: dict[str, Any] = {
            "v": 2,
            "clientId": client_id,
            "ts": ts,
            "nonce": used_nonce,
            "payload": payload_json,
            "sig": sig_hex,
        }
    else:
        signing_input = f"v1|{target_id}|{ts}|{used_nonce}|{payload_json}".encode("utf-8")
        sig_hex = ed25519_sign(seed, signing_input).hex()
        env = {
            "v": 1,
            "ts": ts,
            "nonce": used_nonce,
            "payload": payload_json,
            "sig": sig_hex,
        }
    signed = dict(clean_action)
    signed["_e2e"] = env
    return signed


def sign_refresh_proof(
    client_id: str,
    refresh_token: str,
    private_key_hex: str,
    *,
    now_sec: int | None = None,
) -> tuple[int, str]:
    """Sign a refresh request with the client's Ed25519 private key."""
    seed = bytes.fromhex(private_key_hex.strip())
    ts = int(time.time()) if now_sec is None else int(now_sec)
    msg = f"refresh|{client_id}|{ts}|{refresh_token}".encode("utf-8")
    return ts, ed25519_sign(seed, msg).hex()
