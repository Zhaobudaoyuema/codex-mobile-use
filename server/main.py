"""nami-mobile-use Relay FastAPI 服务入口。

独立于 namiwork 三仓与 ClawSocial 现网;无 DB,relay 纯 in-memory。
启动:uvicorn server.main:app --port 8788
"""
from __future__ import annotations

import json
import os
import secrets
from pathlib import Path
from typing import Literal

from fastapi import APIRouter, FastAPI, Header, HTTPException, Query, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.exceptions import RequestValidationError
from fastapi.exception_handlers import request_validation_exception_handler
from pydantic import BaseModel, Field

from .relay import MobileRelay, RelayError
from .sms import SmsInbox, router as sms_router, sms_lifespan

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
    app = FastAPI(title="nami-mobile-use relay", version="0.6.0", lifespan=sms_lifespan)
    @app.exception_handler(RequestValidationError)
    async def validation_error(request, exc):
        if "/sms" in request.url.path:
            return JSONResponse(status_code=422, content={"detail": "invalid_sms_payload"})
        return await request_validation_exception_handler(request, exc)

    app.state.mobile_relay = MobileRelay()
    app.state.sms_inbox = SmsInbox()
    app.include_router(sms_router)
    app.include_router(router)
    app.include_router(ws_router)

    @app.get("/healthz")
    async def healthz():
        return {"status": "ok"}

    return app


app = create_app()


@app.get("/updates/{filename}")
async def mobile_update_file(filename: str):
    if not filename or any(ch not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-" for ch in filename):
        raise HTTPException(status_code=404, detail="update_not_found")
    update_dir = Path(os.getenv("NAMI_MOBILE_UPDATE_DIR", "/opt/nami-mobile-use-relay/updates"))
    path = update_dir / filename
    if not path.is_file():
        raise HTTPException(status_code=404, detail="update_not_found")
    media_type = "application/vnd.android.package-archive" if filename.endswith(".apk") else "application/json"
    return FileResponse(path, media_type=media_type, filename=None)


def _relay_from_request(request: Request) -> MobileRelay:
    relay = getattr(request.app.state, "mobile_relay", None)
    if relay is None:
        raise HTTPException(status_code=503, detail="relay_not_ready")
    return relay


def _require_operator_token(authorization: str | None) -> None:
    expected = os.getenv("NAMI_MOBILE_OPERATOR_TOKEN")
    if not expected:
        return
    scheme, _, token = (authorization or "").partition(" ")
    if scheme.lower() != "bearer" or not secrets.compare_digest(token, expected):
        raise HTTPException(status_code=401, detail="operator_token_required")


@router.post("/devices/register")
async def register_device(request: Request, payload: RegisterDeviceIn):
    relay = _relay_from_request(request)
    try:
        return await relay.register_device(payload.target_id, expires_in_minutes=payload.expires_in_minutes,
                                           previous_device_key=payload.previous_device_key, authenticate_existing=True)
    except RelayError as exc:
        raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc


@router.get("/targets")
async def list_targets(request: Request):
    relay = _relay_from_request(request)
    return {"targets": relay.list_targets()}


@router.get("/targets/{target_id}")
async def target_status(request: Request, target_id: str):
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
    try:
        while True:
            raw = await ws.receive_text()
            try:
                msg = json.loads(raw)
            except json.JSONDecodeError:
                continue
            if isinstance(msg, dict):
                msg["target_id"] = target_id
                await relay.handle_message(msg)
    except WebSocketDisconnect:
        pass
    finally:
        await relay.detach(ws)
