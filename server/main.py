"""mobile-use Relay FastAPI 服务入口。

动作只在内存中中转，授权和按手机隔离的导航经验持久化到文件。
启动:uvicorn server.main:app --port 8788
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import os
import secrets
import time
from pathlib import Path
from typing import Literal

from fastapi import APIRouter, FastAPI, Header, HTTPException, Query, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, StreamingResponse
from protocol import ActionType, validate_action
from pydantic import BaseModel, Field

from cli.app_memory_rules import MAX_APPS
from .app_memory import AppMemoryStore
from .client_auth import ClientAuthError, ClientAuthStore
from .relay import MobileRelay, RelayError

router = APIRouter(prefix="/api/mobile", tags=["mobile"])
ws_router = APIRouter(tags=["mobile"])


class RegisterDeviceIn(BaseModel):
    target_id: str | None = Field(default=None, min_length=3, max_length=64)
    expires_in_minutes: int = 720
    previous_device_key: str | None = Field(default=None, max_length=128)


class DispatchActionIn(BaseModel):
    target_id: str = Field(..., min_length=3, max_length=64)
    action: dict = Field(...)


class ClientAuthRequestIn(BaseModel):
    code: str = Field(..., min_length=6, max_length=32)
    client_id: str = Field(..., min_length=3, max_length=64)
    name: str = Field(default="", max_length=64)
    slot: str = Field(default="default", max_length=32)
    pubkey: str = Field(..., min_length=64, max_length=64)
    hostname: str = Field(default="", max_length=64)
    os: str = Field(default="", max_length=64)
    username: str = Field(default="", max_length=64)
    machine_fingerprint: str = Field(default="", max_length=32)


class ClientAuthRefreshIn(BaseModel):
    client_id: str = Field(..., min_length=3, max_length=64)
    refresh_token: str = Field(..., min_length=16, max_length=128)
    ts: int = Field(...)
    sig: str = Field(..., min_length=128, max_length=128)


class AppMemoryMergeIn(BaseModel):
    apps: dict[str, dict] = Field(max_length=MAX_APPS)


def create_app() -> FastAPI:
    app = FastAPI(
        title="mobile-use relay",
        version="0.14.1",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.mobile_relay = MobileRelay()
    app.state.client_auth = ClientAuthStore()
    app.state.app_memory = AppMemoryStore()
    app.include_router(router)
    app.include_router(ws_router)

    @app.get("/healthz")
    async def healthz():
        return {"status": "ok"}

    @app.get("/updates/{filename}")
    async def mobile_update_file(filename: str):
        if not filename or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-" for ch in filename):
            raise HTTPException(status_code=404, detail="update_not_found")
        default_dir = Path(__file__).resolve().parent.parent / "updates"
        update_dir = Path(os.getenv("MOBILE_USE_UPDATE_DIR", str(default_dir)))
        path = update_dir / filename
        if not path.is_file():
            raise HTTPException(status_code=404, detail="update_not_found")
        media_type = "application/vnd.android.package-archive" if filename.endswith(".apk") else "application/json"
        return FileResponse(path, media_type=media_type, filename=None)

    return app


def _skill_dir() -> Path:
    default_dir = Path(__file__).resolve().parent.parent / "cli"
    return Path(os.getenv("MOBILE_USE_SKILL_DIR", str(default_dir))).resolve()


def _list_skill_files(base: Path) -> dict[str, Path]:
    allowed: dict[str, Path] = {}
    if not base.is_dir():
        return allowed
    for name in ("SKILL.md", "mobile_stream.py", "app_memory_rules.py", "mobile_operator.py", "e2e_signer.py", "start_background_helper.py", "INSTALL.md"):
        p = base / name
        if p.is_file():
            allowed[name] = p
    refs = base / "references"
    if refs.is_dir():
        for p in sorted(refs.glob("*.md")):
            if p.is_file() and not p.name.startswith("."):
                allowed[f"references/{p.name}"] = p
    return allowed


@router.get("/skill/manifest")
async def skill_manifest(request: Request, authorization: str | None = Header(default=None)):
    _require_operator_token(authorization, request)
    base = _skill_dir()
    files = _list_skill_files(base)
    entries = {}
    overall = hashlib.sha256()
    for rel in sorted(files):
        raw = files[rel].read_bytes()
        digest = hashlib.sha256(raw).hexdigest()
        entries[rel] = {"sha256": digest, "size": len(raw)}
        overall.update(f"{rel}:{digest}\n".encode("utf-8"))
    return {"version": overall.hexdigest()[:12], "files": entries}


@router.get("/skill/file")
async def skill_file(
    request: Request,
    path: str = Query(..., min_length=1, max_length=128),
    authorization: str | None = Header(default=None),
):
    _require_operator_token(authorization, request)
    files = _list_skill_files(_skill_dir())
    target = files.get(path)
    if target is None or not target.is_file():
        raise HTTPException(status_code=404, detail="skill_file_not_found")
    return FileResponse(target, media_type="application/octet-stream", filename=None)


def _require_target_access(client: dict | None, target_id: str) -> None:
    if client is None:
        return
    bound_target = client.get("target_id")
    if not bound_target or bound_target != target_id:
        raise HTTPException(
            status_code=403,
            detail={"code": "forbidden_target", "message": "this computer is not authorized for the requested phone"},
        )


def _client_auth_from_request(request: Request) -> ClientAuthStore:
    store = getattr(request.app.state, "client_auth", None)
    if store is None:
        raise HTTPException(status_code=503, detail="client_auth_not_ready")
    return store


def _real_client_ip(request: Request | None) -> str:
    if request is None:
        return ""
    x_real = (request.headers.get("x-real-ip") or "").strip()
    if x_real:
        return x_real
    x_fwd = (request.headers.get("x-forwarded-for") or "").strip()
    if x_fwd:
        return x_fwd.split(",")[0].strip()
    return request.client.host if request.client else ""


def _relay_from_request(request: Request) -> MobileRelay:
    relay = getattr(request.app.state, "mobile_relay", None)
    if relay is None:
        raise HTTPException(status_code=503, detail="relay_not_ready")
    return relay


def _require_operator_token(authorization: str | None, request: Request | None = None) -> dict | None:
    if os.getenv("MOBILE_USE_ALLOW_INSECURE_DEV") == "1" and not authorization:
        return None
    scheme, _, token = (authorization or "").partition(" ")
    if scheme.lower() != "bearer" or not token.startswith("mba_") or request is None:
        raise HTTPException(
            status_code=401,
            detail={"code": "client_auth_required", "message": "per-computer authorization required; run auth-login with a 1-hour pairing code"},
        )
    try:
        return _client_auth_from_request(request).authenticate_bearer(token, _real_client_ip(request))
    except ClientAuthError as exc:
        raise HTTPException(status_code=exc.status_code, detail={"code": exc.code, "message": exc.message}) from exc


@router.post("/auth/request")
async def request_client_auth(request: Request, payload: ClientAuthRequestIn):
    store = _client_auth_from_request(request)
    relay = _relay_from_request(request)
    source_ip = _real_client_ip(request)
    try:
        request_id, target_id, req_payload = store.submit_auth_request(
            code=payload.code,
            client_id=payload.client_id,
            name=payload.name,
            slot=payload.slot,
            pubkey=payload.pubkey,
            hostname=payload.hostname,
            os_info=payload.os,
            username=payload.username,
            machine_fingerprint=payload.machine_fingerprint,
            source_ip=source_ip,
        )
    except ClientAuthError as exc:
        raise HTTPException(status_code=exc.status_code, detail={"code": exc.code, "message": exc.message}) from exc
    pushed = await relay.send_control(target_id, {"type": "client_auth_request", "request": req_payload})
    if not pushed:
        raise HTTPException(status_code=409, detail={"code": "target_offline", "message": "phone is currently offline"})
    return {"status": "pending", "request_id": request_id, "target_id": target_id}


@router.get("/auth/poll/{request_id}")
async def poll_client_auth(request: Request, request_id: str):
    store = _client_auth_from_request(request)
    try:
        return store.poll_auth_request(request_id)
    except ClientAuthError as exc:
        raise HTTPException(status_code=exc.status_code, detail={"code": exc.code, "message": exc.message}) from exc


@router.post("/auth/refresh")
async def refresh_client_auth(request: Request, payload: ClientAuthRefreshIn):
    store = _client_auth_from_request(request)
    try:
        return store.refresh_access_token(
            client_id=payload.client_id,
            refresh_token=payload.refresh_token,
            ts=payload.ts,
            sig_hex=payload.sig,
            source_ip=_real_client_ip(request),
        )
    except ClientAuthError as exc:
        raise HTTPException(status_code=exc.status_code, detail={"code": exc.code, "message": exc.message}) from exc


def _allowed_target_ids() -> set[str]:
    raw = os.getenv("MOBILE_USE_ALLOWED_TARGET_IDS", "")
    return {item.strip() for item in raw.split(",") if item.strip()}


def _check_device_access(device_secret: str | None, target_id: str | None) -> tuple[int, str] | None:
    expected_secret = os.getenv("MOBILE_USE_DEVICE_SECRET")
    if expected_secret:
        if not device_secret or not secrets.compare_digest(device_secret, expected_secret):
            return 401, "device_secret_required"
    allowed = _allowed_target_ids()
    if allowed and (not target_id or target_id not in allowed):
        return 403, "device_not_allowed"
    return None


@router.post("/devices/register")
async def register_device(
    request: Request,
    payload: RegisterDeviceIn,
    x_device_secret: str | None = Header(default=None),
):
    denied = _check_device_access(x_device_secret, payload.target_id)
    if denied is not None:
        raise HTTPException(status_code=denied[0], detail=denied[1])
    relay = _relay_from_request(request)
    try:
        return await relay.register_device(payload.target_id, expires_in_minutes=payload.expires_in_minutes,
                                           previous_device_key=payload.previous_device_key, authenticate_existing=True)
    except RelayError as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc


@router.get("/targets")
async def list_targets(
    request: Request,
    authorization: str | None = Header(default=None),
):
    client = _require_operator_token(authorization, request)
    relay = _relay_from_request(request)
    targets = relay.list_targets()
    if client is not None:
        targets = [t for t in targets if t.get("id") == client.get("target_id")]
    return {"targets": targets}


@router.get("/targets/{target_id}")
async def target_status(
    request: Request,
    target_id: str,
    authorization: str | None = Header(default=None),
):
    client = _require_operator_token(authorization, request)
    _require_target_access(client, target_id)
    relay = _relay_from_request(request)
    return relay.target_status(target_id)


def _memory_store(request: Request, authorization: str | None, target_id: str) -> AppMemoryStore:
    client = _require_operator_token(authorization, request)
    if client is None:
        raise HTTPException(status_code=401, detail="client_auth_required")
    _require_target_access(client, target_id)
    return request.app.state.app_memory


@router.get("/memory/{target_id}")
async def get_app_memory(
    request: Request,
    target_id: str,
    authorization: str | None = Header(default=None),
):
    store = _memory_store(request, authorization, target_id)
    try:
        return store.get_target_memory(target_id)
    except OSError as exc:
        raise HTTPException(status_code=503, detail="app_memory_unavailable") from exc


@router.post("/memory/{target_id}")
async def merge_app_memory(
    request: Request,
    target_id: str,
    payload: AppMemoryMergeIn,
    authorization: str | None = Header(default=None),
):
    store = _memory_store(request, authorization, target_id)
    try:
        merged = store.merge_target_memory(target_id, payload.apps)
    except OSError as exc:
        raise HTTPException(status_code=503, detail="app_memory_unavailable") from exc
    return {"status": "ok", **merged}


@router.post("/watch")
async def watch_display(request: Request, payload: DispatchActionIn, authorization: str | None = Header(default=None)):
    client = _require_operator_token(authorization, request)
    _require_target_access(client, payload.target_id)
    action = dict(payload.action)
    env = action.pop("_e2e", None)
    if (not client or not isinstance(env, dict) or env.get("v") != 2
            or not client.get("client_id") or env.get("clientId") != client["client_id"]):
        raise HTTPException(status_code=403, detail="watch_client_mismatch")
    # The phone verifies the signature. Never route a different outer request
    # than the signed one, even when the bearer belongs to the correct phone.
    if (action.get("type") != ActionType.UI_WATCH or validate_action(action)
            or env.get("payload") != json.dumps(action, sort_keys=True, ensure_ascii=False, separators=(",", ":"))):
        raise HTTPException(status_code=400, detail="invalid_watch")
    action.update(_e2e=env, _sourceIp=_real_client_ip(request))
    relay = _relay_from_request(request)

    async def stream():
        events = relay.watch(payload.target_id, action)
        try:
            async for event in events:
                if (client.get("revoked") or client.get("access_expires_at", 0) < time.time()
                        or client.get("target_id") != payload.target_id):
                    break
                yield json.dumps(event, separators=(",", ":")) + "\n"
        finally:
            await events.aclose()

    return StreamingResponse(stream(), media_type="application/x-ndjson",
                             headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no"})


@router.post("/dispatch")
async def dispatch_action(
    request: Request,
    payload: DispatchActionIn,
    authorization: str | None = Header(default=None),
):
    client = _require_operator_token(authorization, request)
    _require_target_access(client, payload.target_id)
    relay = _relay_from_request(request)
    action = dict(payload.action)
    if isinstance(action.get("type"), str) and action["type"] in ActionType.CALLS:
        env = action.pop("_e2e", None)
        if (not client or not isinstance(env, dict) or env.get("v") != 2 or not client.get("client_id")
                or env.get("clientId") != client["client_id"]):
            raise HTTPException(status_code=403, detail="call_client_mismatch")
        if env.get("payload") != json.dumps(action, sort_keys=True, ensure_ascii=False, separators=(",", ":")):
            raise HTTPException(status_code=400, detail="call_payload_mismatch")
        action["_e2e"] = env
    src_ip = _real_client_ip(request)
    if src_ip:
        action["_sourceIp"] = src_ip
    try:
        return await relay.dispatch_action(target_id=payload.target_id, action=action)
    except RelayError as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc


@ws_router.websocket("/ws/mobile/target")
async def ws_mobile_target(ws: WebSocket, id: str = Query(default=""), key: str = Query(default="")):
    relay = ws.app.state.mobile_relay
    try:
        target_id = relay.normalize_target_id(id)
        denied = _check_device_access(ws.headers.get("x-device-secret"), target_id)
        if denied is not None:
            await ws.close(code=1008, reason=denied[1])
            return
        session, device_key = await relay.attach(ws, target_id, key or None)
    except RelayError as exc:
        await ws.close(code=1008, reason=exc.code)
        return

    await ws.accept()
    await ws.send_json(
        {
            "type": "registered",
            "id": target_id,
            "device_key": device_key,
            "expires_at": session.expires_at,
        }
    )
    async def _server_ping_loop() -> None:
        try:
            while True:
                await asyncio.sleep(25.0)
                await ws.send_json({"type": "ping"})
        except Exception:
            pass

    ping_task = asyncio.create_task(_server_ping_loop())
    try:
        while True:
            raw = await ws.receive_text()
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                continue
            if isinstance(msg, dict):
                if msg.get("type") == "ping":
                    await ws.send_json({"type": "pong", "ts": msg.get("ts")})
                    continue
                if msg.get("type") == "pong":
                    continue
                if msg.get("type") == "pairing_code_create":
                    ws.app.state.client_auth.register_pairing_code(
                        target_id,
                        str(msg.get("code") or ""),
                        msg.get("expiresAtMs"),
                    )
                    continue
                if msg.get("type") == "client_auth_decision":
                    ws.app.state.client_auth.decide_auth_request(
                        target_id,
                        str(msg.get("requestId") or ""),
                        bool(msg.get("approved", False)),
                        bool(msg.get("trusted", False)),
                    )
                    continue
                if msg.get("type") == "client_revoke":
                    ws.app.state.client_auth.revoke_client(target_id, str(msg.get("clientId") or ""))
                    continue
                if msg.get("type") == "client_trust_update":
                    ws.app.state.client_auth.set_trusted(
                        target_id,
                        str(msg.get("clientId") or ""),
                        bool(msg.get("trusted", False)),
                    )
                    continue
                if msg.get("type") == "client_directory_sync":
                    raw_clients = msg.get("clients")
                    if isinstance(raw_clients, list):
                        ws.app.state.client_auth.sync_phone_directory(target_id, raw_clients)
                    continue
                msg["target_id"] = target_id
                await relay.handle_message(msg, ws)
    except WebSocketDisconnect:
        pass
    finally:
        ping_task.cancel()
        await relay.detach(ws)


app = create_app()
