"""mobile-use Relay FastAPI 服务入口。

独立于 本地 三仓与 ClawSocial 现网;无 DB,relay 纯 in-memory。
启动:uvicorn server.main:app --port 8788
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import os
import secrets
from pathlib import Path
from typing import Literal

from fastapi import APIRouter, FastAPI, Header, HTTPException, Query, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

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


def create_app() -> FastAPI:
    app = FastAPI(
        title="mobile-use relay",
        version="0.10.6",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.mobile_relay = MobileRelay()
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
    for name in ("SKILL.md", "mobile_operator.py", "e2e_signer.py", "start_background_helper.py", "INSTALL.md"):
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
async def skill_manifest(authorization: str | None = Header(default=None)):
    _require_operator_token(authorization)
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
    path: str = Query(..., min_length=1, max_length=128),
    authorization: str | None = Header(default=None),
):
    _require_operator_token(authorization)
    files = _list_skill_files(_skill_dir())
    target = files.get(path)
    if target is None or not target.is_file():
        raise HTTPException(status_code=404, detail="skill_file_not_found")
    return FileResponse(target, media_type="application/octet-stream", filename=None)


def _relay_from_request(request: Request) -> MobileRelay:
    relay = getattr(request.app.state, "mobile_relay", None)
    if relay is None:
        raise HTTPException(status_code=503, detail="relay_not_ready")
    return relay


def _require_operator_token(authorization: str | None) -> None:
    expected = os.getenv("MOBILE_USE_OPERATOR_TOKEN")
    if not expected:
        if os.getenv("MOBILE_USE_ALLOW_INSECURE_DEV") == "1":
            return
        raise HTTPException(status_code=503, detail="operator_token_not_configured")
    scheme, _, token = (authorization or "").partition(" ")
    if scheme.lower() != "bearer" or not secrets.compare_digest(token, expected):
        raise HTTPException(status_code=401, detail="operator_token_required")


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
    _require_operator_token(authorization)
    relay = _relay_from_request(request)
    return {"targets": relay.list_targets()}


@router.get("/targets/{target_id}")
async def target_status(
    request: Request,
    target_id: str,
    authorization: str | None = Header(default=None),
):
    _require_operator_token(authorization)
    relay = _relay_from_request(request)
    return relay.target_status(target_id)


@router.post("/dispatch")
async def dispatch_action(
    request: Request,
    payload: DispatchActionIn,
    authorization: str | None = Header(default=None),
):
    _require_operator_token(authorization)
    relay = _relay_from_request(request)
    try:
        return await relay.dispatch_action(target_id=payload.target_id, action=payload.action)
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
                msg["target_id"] = target_id
                await relay.handle_message(msg)
    except WebSocketDisconnect:
        pass
    finally:
        ping_task.cancel()
        await relay.detach(ws)


app = create_app()
