"""Opt-in SMS inbox: authenticated routes, bounded volatile storage, wake-on-arrival."""
import asyncio
import re
import secrets
import time
import uuid
from contextlib import asynccontextmanager, suppress
from collections import OrderedDict

from fastapi import APIRouter, Header, HTTPException, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field

router = APIRouter(prefix="/api/mobile", tags=["sms"])
TTL = 600


@asynccontextmanager
async def sms_lifespan(app):
    async def cleanup():
        while True:
            await asyncio.sleep(15)
            app.state.sms_inbox.prune()
    task = asyncio.create_task(cleanup())
    try:
        yield
    finally:
        task.cancel()
        with suppress(asyncio.CancelledError):
            await task


class SmsEvent(BaseModel):
    model_config = ConfigDict(extra="forbid")
    event_id: str = Field(pattern=r"^[a-f0-9-]{36}$")
    sender: str = Field(max_length=128)
    body: str = Field(min_length=1, max_length=8192)
    received_at: float = Field(gt=0)
    sent_at: float = Field(gt=0)
    subscription_id: int = -1
    test: bool = False


class SmsStatus(BaseModel):
    model_config = ConfigDict(extra="forbid")
    enabled: bool
    permission: bool
    relay_enabled: bool
    default_sms: bool
    android_version: str = Field(max_length=32)
    app_version: str = Field(max_length=32)
    last_received_at: float = 0
    pending: int = Field(ge=0, le=100)


class SmsInbox:
    def __init__(self):
        self.epoch = uuid.uuid4().hex[:12]
        self.seq = 0
        self.events = []
        self.seen = OrderedDict()
        self.status = {}
        self.changed = asyncio.Condition()

    def prune(self):
        now = time.time()
        self.events = [e for e in self.events if e["expires_at"] > now]
        self.seen = OrderedDict((k, v) for k, v in self.seen.items() if v > now)
        self.status = {k: v for k, v in self.status.items() if v["updated_at"] + 86400 > now}

    def cursor(self):
        return f"{self.epoch}:{self.seq}"

    def sequence(self, cursor):
        if cursor is None:
            return 0
        epoch, _, seq = cursor.partition(":")
        if epoch != self.epoch or not seq.isdigit() or int(seq) > self.seq:
            raise HTTPException(409, "sms_cursor_reset: read sms-status for a new cursor")
        return int(seq)

    async def add(self, target, event):
        async with self.changed:
            self.prune()
            now = time.time()
            if event.received_at < now - TTL or event.received_at > now + 60:
                raise HTTPException(422, "sms_timestamp_out_of_range")
            key = (target, event.event_id)
            if key in self.seen:
                return {"accepted": True, "duplicate": True, "event_id": event.event_id}
            self.seq += 1
            item = event.model_dump()
            item.update(target_id=target, sequence=self.seq, arrived_at=now,
                        expires_at=min(event.received_at + TTL, now + TTL))
            # Candidates only: ambiguous codes must be matched to the current login request.
            item["otp_candidates"] = otp_candidates(event.body)
            self.events.append(item)
            self.events = self.events[-1000:]
            self.seen[key] = now + TTL
            while len(self.seen) > 2000:
                self.seen.popitem(last=False)
            self.changed.notify_all()
            return {"accepted": True, "duplicate": False, "event_id": event.event_id}

    async def read(self, target, after, wait, sender, include_test):
        async with self.changed:
            sequence = self.sequence(after)
            deadline = asyncio.get_running_loop().time() + wait
            while True:
                self.prune()
                items = [e for e in self.events if e["target_id"] == target
                         and e["sequence"] > sequence and (include_test or not e["test"])
                         and (not sender or sender == e["sender"])]
                remaining = deadline - asyncio.get_running_loop().time()
                if items or remaining <= 0:
                    return {"events": items, "next_cursor": self.cursor(), "retention_seconds": TTL}
                try:
                    await asyncio.wait_for(self.changed.wait(), remaining)
                except asyncio.TimeoutError:
                    return {"events": [], "next_cursor": self.cursor(), "retention_seconds": TTL}


def otp_candidates(body):
    if not re.search(r"验证码|校验码|动态码|一次性密码|verification|one.time|\botp\b|\bcode\b", body, re.I):
        return []
    return list(dict.fromkeys(re.findall(r"(?<![0-9])\d{4,8}(?![0-9])", body)))[:8]


def device_auth(request, target, key):
    grant = request.app.state.mobile_relay._grants.get(target)
    if not grant or not key or not secrets.compare_digest(key, grant.device_key):
        raise HTTPException(401, "device_key_required")
    if grant.expired:
        raise HTTPException(410, "device_grant_expired")


def operator_auth(request, target, authorization):
    import os
    expected = os.getenv("NAMI_MOBILE_OPERATOR_TOKEN")
    # SMS must never inherit the legacy unauthenticated development mode.
    scheme, _, token = (authorization or "").partition(" ")
    if not expected or scheme.lower() != "bearer" or not secrets.compare_digest(token, expected):
        raise HTTPException(401, "operator_token_required")
    grant = request.app.state.mobile_relay._grants.get(target)
    if not grant or grant.expired:
        raise HTTPException(410, "device_grant_expired_or_missing")


@router.post("/targets/{target}/sms/events")
async def upload(request: Request, target: str, payload: SmsEvent,
                 x_device_key: str | None = Header(default=None)):
    device_auth(request, target, x_device_key)
    return await request.app.state.sms_inbox.add(target, payload)


@router.post("/targets/{target}/sms/status")
async def report(request: Request, target: str, payload: SmsStatus,
                 x_device_key: str | None = Header(default=None)):
    device_auth(request, target, x_device_key)
    inbox = request.app.state.sms_inbox
    inbox.prune()
    inbox.status[target] = {**payload.model_dump(), "updated_at": time.time()}
    if not payload.enabled:
        inbox.events = [e for e in inbox.events if e["target_id"] != target]
    return {"accepted": True}


@router.get("/targets/{target}/sms/status")
async def status(request: Request, response: Response, target: str,
                 authorization: str | None = Header(default=None)):
    operator_auth(request, target, authorization)
    response.headers["Cache-Control"] = "no-store"
    inbox = request.app.state.sms_inbox
    inbox.prune()
    return {"target_id": target, "sms": inbox.status.get(target), "cursor": inbox.cursor(),
            "retention_seconds": TTL}


@router.get("/targets/{target}/sms")
async def read(request: Request, response: Response, target: str,
               after: str | None = Query(default=None, max_length=64),
               wait: float = Query(default=0, ge=0, le=50),
               sender: str = Query(default="", max_length=128), include_test: bool = False,
               authorization: str | None = Header(default=None)):
    operator_auth(request, target, authorization)
    response.headers["Cache-Control"] = "no-store"
    result = await request.app.state.sms_inbox.read(target, after, wait, sender, include_test)
    operator_auth(request, target, authorization)  # Grant may expire during a wait.
    return result
