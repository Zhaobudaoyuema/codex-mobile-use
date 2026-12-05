"""mobile-use Relay 内存中转。

复用 ClawSocial remote_command.py 的内存 relay 语义(设备注册/会话/在线/中转/超时),
命令负载从 `command str`/`shell` 换成通用动作协议(action dict)。
剥离社交与 DB 依赖,relay 纯 in-memory。
"""
from __future__ import annotations

import asyncio
import re
import secrets
import time
import uuid
from dataclasses import dataclass, field
from typing import Any
from collections import OrderedDict

from fastapi import WebSocket

# 仓库根内的 protocol 包:server 可独立启动,自行把仓库根加入 sys.path。
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from protocol import ActionType, ErrorCode, validate_action  # noqa: E402

TARGET_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{2,63}$")
_DEFAULT_TIMEOUT = 60.0
_DEFAULT_EXPIRES_IN_MINUTES = 720  # 设备长连,默认 12h,允许更长
_ALLOWED_EXPIRES_IN_MINUTES = {10, 30, 180, 720, 1440, 10080}
# actionId 幂等结果缓存上限
_DEFAULT_IDEMPOTENCY_CAPACITY = 256


class RelayError(Exception):
    def __init__(self, status_code: int, code: str, detail: str) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.code = code
        self.detail = detail


@dataclass
class DeviceGrant:
    target_id: str
    device_key: str
    expires_at: float
    created_at: float = field(default_factory=time.time)
    connected_at: float | None = None
    disconnected_at: float | None = None
    last_seen_at: float | None = None
    device_name: str | None = None
    platform: str | None = None

    @property
    def expired(self) -> bool:
        return time.time() >= self.expires_at

    def status_dict(self) -> dict[str, Any]:
        expired = self.expired
        return {
            "id": self.target_id,
            "online": False,
            "state": "expired" if expired else "offline",
            "registered": True,
            "expired": expired,
            "device_name": self.device_name,
            "platform": self.platform,
            "created_at": self.created_at,
            "connected_at": self.connected_at,
            "disconnected_at": self.disconnected_at,
            "last_seen_at": self.last_seen_at,
            "expires_at": self.expires_at,
        }


@dataclass
class DeviceSession:
    target_id: str
    ws: WebSocket
    expires_at: float
    connected_at: float = field(default_factory=time.time)
    device_name: str | None = None
    platform: str | None = None

    def status_dict(self) -> dict[str, Any]:
        return {
            "id": self.target_id,
            "online": True,
            "state": "online",
            "registered": True,
            "device_name": self.device_name,
            "platform": self.platform,
            "connected_at": self.connected_at,
            "expires_at": self.expires_at,
            "expired": time.time() >= self.expires_at,
        }


class MobileRelay:
    """追踪在线设备并路由动作请求。纯内存,不落盘、不存截图/输入/节点。"""

    def __init__(self, idempotency_capacity: int = _DEFAULT_IDEMPOTENCY_CAPACITY) -> None:
        self._grants: dict[str, DeviceGrant] = {}
        self._sessions: dict[str, DeviceSession] = {}
        self._pending: dict[str, asyncio.Future] = {}
        # actionId -> 终态结果(有界 LRU),重复 actionId 不重放。
        self._idempotency: OrderedDict[str, dict[str, Any]] = OrderedDict()
        self._idempotency_capacity = idempotency_capacity
        self._lock = asyncio.Lock()

    # ------------------------------------------------------------------
    # 设备注册 / 会话
    # ------------------------------------------------------------------

    def normalize_target_id(self, target_id: str | None) -> str:
        target_id = (target_id or "").strip()
        if not target_id:
            target_id = self.generate_target_id()
        if not TARGET_ID_RE.match(target_id):
            raise RelayError(400, "invalid_target_id", "target_id must be 3-64 chars: letters, numbers, _ . -")
        return target_id

    def generate_target_id(self) -> str:
        return f"dev-{secrets.token_urlsafe(6).replace('-', '').replace('_', '')}"

    def _generate_device_key(self) -> str:
        return secrets.token_urlsafe(24)

    async def register_device(
        self,
        target_id: str | None,
        *,
        expires_in_minutes: int = _DEFAULT_EXPIRES_IN_MINUTES,
        previous_device_key: str | None = None,
        authenticate_existing: bool = False,
    ) -> dict[str, Any]:
        target_id = self.normalize_target_id(target_id)
        if expires_in_minutes not in _ALLOWED_EXPIRES_IN_MINUTES:
            raise RelayError(400, "invalid_expiry", f"expires_in_minutes must be one of {sorted(_ALLOWED_EXPIRES_IN_MINUTES)}")
        now = time.time()
        device_key = self._generate_device_key()
        grant = DeviceGrant(
            target_id=target_id,
            device_key=device_key,
            expires_at=now + expires_in_minutes * 60,
        )
        async with self._lock:
            existing = self._grants.get(target_id)
            if authenticate_existing and existing and not secrets.compare_digest(previous_device_key or "", existing.device_key):
                raise RelayError(401, "previous_device_key_required", "previous_device_key_required")
            self._grants[target_id] = grant
        return {
            "id": target_id,
            "device_key": device_key,
            "expires_at": grant.expires_at,
            "expires_in_minutes": expires_in_minutes,
            "websocket_path": f"/ws/mobile/target?id={target_id}&key={device_key}",
        }

    async def attach(self, ws: WebSocket, target_id: str, device_key: str | None) -> tuple[DeviceSession, str]:
        async with self._lock:
            grant = self._grants.get(target_id)
            if grant is None:
                # 匿名设备首次连接:自动注册(A4「匿名设备注册」)。
                return await self._attach_anonymous(ws, target_id)
            if not grant.device_key or device_key != grant.device_key:
                raise RelayError(401, "invalid_device_key", "device_key mismatch")
            if grant.expired:
                raise RelayError(410, ErrorCode.TARGET_EXPIRED, "device grant expired")
            session = await self._attach_session(ws, target_id, grant)
            return session, grant.device_key

    async def _attach_anonymous(self, ws: WebSocket, target_id: str) -> tuple[DeviceSession, str]:
        now = time.time()
        device_key = self._generate_device_key()
        grant = DeviceGrant(
            target_id=target_id,
            device_key=device_key,
            expires_at=now + _DEFAULT_EXPIRES_IN_MINUTES * 60,
        )
        self._grants[target_id] = grant
        session = await self._attach_session(ws, target_id, grant)
        return session, device_key

    async def _attach_session(self, ws: WebSocket, target_id: str, grant: DeviceGrant) -> DeviceSession:
        old = self._sessions.get(target_id)
        if old and old.ws is not ws:
            try:
                await old.ws.close(code=1012, reason="target replaced")
            except Exception:
                pass
        session = DeviceSession(target_id=target_id, ws=ws, expires_at=grant.expires_at)
        self._sessions[target_id] = session
        grant.connected_at = session.connected_at
        grant.disconnected_at = None
        grant.last_seen_at = session.connected_at
        return session

    async def detach(self, ws: WebSocket) -> None:
        async with self._lock:
            ids = [tid for tid, s in self._sessions.items() if s.ws is ws]
            now = time.time()
            for tid in ids:
                grant = self._grants.get(tid)
                if grant:
                    grant.disconnected_at = now
                    grant.last_seen_at = now
                self._sessions.pop(tid, None)
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(RelayError(503, ErrorCode.TARGET_OFFLINE, "target_disconnected"))

    async def handle_message(self, raw: dict[str, Any]) -> None:
        msg_type = raw.get("type")
        if msg_type == "hello":
            await self._update_metadata(raw)
            return
        if msg_type == "result":
            request_id = str(raw.get("requestId") or raw.get("request_id") or "")
            fut = self._pending.get(request_id)
            if fut and not fut.done():
                fut.set_result(raw)
        if msg_type == "error":
            request_id = str(raw.get("requestId") or raw.get("request_id") or "")
            fut = self._pending.get(request_id)
            if fut and not fut.done():
                fut.set_result(raw)

    async def _update_metadata(self, raw: dict[str, Any]) -> None:
        target_id = str(raw.get("target_id") or "")
        session = self._sessions.get(target_id)
        if not session:
            return
        session.device_name = _optional_str(raw.get("device_name"))
        session.platform = _optional_str(raw.get("platform"))
        grant = self._grants.get(target_id)
        if grant:
            grant.device_name = session.device_name
            grant.platform = session.platform
            grant.last_seen_at = time.time()

    # ------------------------------------------------------------------
    # 查询
    # ------------------------------------------------------------------

    def list_targets(self) -> list[dict[str, Any]]:
        targets = []
        for tid in sorted(self._grants):
            targets.append(self.target_status(tid))
        return targets

    def target_status(self, target_id: str) -> dict[str, Any]:
        session = self._sessions.get(target_id)
        if session and time.time() < session.expires_at:
            return session.status_dict()
        grant = self._grants.get(target_id)
        if grant:
            return grant.status_dict()
        return {
            "id": target_id,
            "online": False,
            "state": "unregistered",
            "registered": False,
            "expired": False,
        }

    # ------------------------------------------------------------------
    # 动作中转
    # ------------------------------------------------------------------

    async def dispatch_action(self, *, target_id: str, action: dict[str, Any]) -> dict[str, Any]:
        # 协议校验(设备端也会校验,这里做第一道,避免把非法动作路由到设备)。
        invalid = validate_action(action)
        if invalid:
            raise RelayError(400, invalid["code"], invalid["message"])

        action_id = action["actionId"]
        # 幂等:同一 actionId 在缓存窗口内只转发一次,返回已缓存结果。
        cached = self._idempotency.get(action_id)
        if cached is not None:
            self._idempotency.move_to_end(action_id)
            return cached

        session = self._sessions.get(target_id)
        if not session:
            raise RelayError(409, ErrorCode.TARGET_OFFLINE, "target_offline")
        if time.time() >= session.expires_at:
            self._sessions.pop(target_id, None)
            try:
                await session.ws.close(code=1008, reason="target expired")
            finally:
                raise RelayError(410, ErrorCode.TARGET_EXPIRED, "target_expired")

        timeout = float(action.get("timeout", _DEFAULT_TIMEOUT))
        request_id = f"mob-{uuid.uuid4().hex[:12]}"
        loop = asyncio.get_running_loop()
        fut: asyncio.Future = loop.create_future()
        self._pending[request_id] = fut
        try:
            await session.ws.send_json(
                {
                    "type": "action",
                    "request_id": request_id,
                    "action": action,
                }
            )
            raw = await asyncio.wait_for(fut, timeout=timeout + 5)
        except asyncio.TimeoutError as exc:
            self._pending.pop(request_id, None)
            raise RelayError(504, ErrorCode.TIMEOUT, "action_timeout") from exc
        finally:
            self._pending.pop(request_id, None)

        result = self._normalize_result(raw, action_id, target_id)
        self._remember_idempotent(action_id, result)
        return result

    def _normalize_result(self, raw: dict[str, Any], action_id: str, target_id: str) -> dict[str, Any]:
        # 设备返回 result 消息,含 status/error/result/snapshot;中转为统一动作响应。
        if isinstance(raw.get("error"), dict):
            return {
                "actionId": action_id,
                "target_id": target_id,
                "status": "error",
                "error": raw["error"],
            }
        return {
            "actionId": action_id,
            "target_id": target_id,
            "status": raw.get("status", "ok"),
            "result": raw.get("result") or {},
            "snapshot": raw.get("snapshot"),
        }

    def _remember_idempotent(self, action_id: str, result: dict[str, Any]) -> None:
        self._idempotency[action_id] = result
        self._idempotency.move_to_end(action_id)
        while len(self._idempotency) > self._idempotency_capacity:
            self._idempotency.popitem(last=False)

    async def send_control(self, target_id: str, message: dict[str, Any]) -> bool:
        """Push a control message (e.g. client_auth_request) to a connected phone WebSocket."""
        session = self._sessions.get(target_id)
        if session is None:
            return False
        try:
            await session.ws.send_json(message)
            return True
        except Exception:
            return False


def _optional_str(value: Any) -> str | None:
    if value is None:
        return None
    value = str(value).strip()
    return value or None