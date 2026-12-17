"""mobile-use 通用动作协议与错误模型。

设计目标:
- 每个动作携带 actionId/sessionId/timeout/snapshotId。
- 返回统一结构:status + error(仅失败) + result(动作特定) + snapshot(动作后页面摘要)。
- 错误模型用稳定 code 字符串,便于三方一致。
- 脱敏函数供 server/cli 复用;Android 侧 Kotlin 手写等价逻辑。
"""
from __future__ import annotations

import re
from typing import Any


class ActionType:
    """动作类型。P0 最小闭环集合。"""

    CALL_DIAL = "call.dial"
    CALL_VOICE = "call.voice"
    CALL_STATUS = "call.status"
    CALL_END = "call.end"
    CALLS = frozenset({CALL_DIAL, CALL_STATUS, CALL_END, CALL_VOICE})
    DEVICE_STATUS = "device.status"
    DEVICE_APPS = "device.apps"
    DEVICE_DIAGNOSTICS = "device.diagnostics"
    APP_LAUNCH = "app.launch"
    APP_OPEN_URL = "app.open_url"
    APP_TAKE_FROM_MAIN = "app.take_from_main"
    APP_HANDOFF_TO_MAIN = "app.handoff_to_main"
    DISPLAY_RELEASE = "display.release"
    UI_OBSERVE = "ui.observe"
    UI_WATCH = "ui.watch"
    UI_TAP = "ui.tap"
    UI_DOUBLE_TAP = "ui.double_tap"
    UI_SWIPE = "ui.swipe"
    UI_INPUT = "ui.input"
    UI_CLIPBOARD_SET = "ui.clipboard_set"
    UI_CLIPBOARD_CLEAR = "ui.clipboard_clear"
    UI_LONG_PRESS = "ui.long_press"
    UI_BACK = "ui.back"
    UI_HOME = "ui.home"
    UI_RECENTS = "ui.recents"
    UI_NOTIFICATIONS = "ui.notifications"
    UI_QUICK_SETTINGS = "ui.quick_settings"
    UI_BATCH = "ui.batch"
    UI_KEY = "ui.key"
    UI_WAIT_FOR = "ui.wait_for"
    UI_SCROLL_TO = "ui.scroll_to"

    ALL: frozenset[str] = frozenset(
        {
            *CALLS,
            DEVICE_STATUS,
            DEVICE_APPS,
            DEVICE_DIAGNOSTICS,
            APP_LAUNCH,
            APP_OPEN_URL,
            APP_TAKE_FROM_MAIN,
            APP_HANDOFF_TO_MAIN,
            DISPLAY_RELEASE,
            UI_OBSERVE,
            UI_WATCH,
            UI_TAP,
            UI_DOUBLE_TAP,
            UI_SWIPE,
            UI_INPUT,
            UI_CLIPBOARD_SET,
            UI_CLIPBOARD_CLEAR,
            UI_LONG_PRESS,
            UI_BACK,
            UI_HOME,
            UI_RECENTS,
            UI_NOTIFICATIONS,
            UI_QUICK_SETTINGS,
            UI_BATCH,
            UI_KEY,
            UI_WAIT_FOR,
            UI_SCROLL_TO,
        }
    )

    # 执行这些动作前,调用方必须持有目标已在最近一次 observe 得到的 snapshotId;
    # 设备端在执行动作时会重新解析节点,旧 ref 失效即返回 stale_ref。
    REQUIRES_SNAPSHOT: frozenset[str] = frozenset({UI_TAP, UI_DOUBLE_TAP, UI_SWIPE, UI_INPUT, UI_LONG_PRESS, UI_BACK})

    MUTATING: frozenset[str] = frozenset(
        {
            UI_TAP, UI_DOUBLE_TAP, UI_SWIPE, UI_INPUT, UI_CLIPBOARD_SET, UI_CLIPBOARD_CLEAR,
            UI_LONG_PRESS, UI_BACK, APP_LAUNCH, APP_OPEN_URL, APP_TAKE_FROM_MAIN, APP_HANDOFF_TO_MAIN,
            DISPLAY_RELEASE, UI_HOME, UI_RECENTS, UI_NOTIFICATIONS, UI_QUICK_SETTINGS,
            UI_BATCH, UI_KEY, UI_SCROLL_TO, CALL_DIAL, CALL_END, CALL_VOICE,
        }
    )

    @staticmethod
    def requires_snapshot(action_type: str) -> bool:
        return action_type in ActionType.REQUIRES_SNAPSHOT


class ErrorCode:
    """稳定错误码。"""

    OK = "ok"
    TIMEOUT = "timeout"
    TARGET_OFFLINE = "target_offline"
    TARGET_EXPIRED = "target_expired"
    TARGET_NOT_REGISTERED = "target_not_registered"
    OPERATOR_TOKEN_REQUIRED = "operator_token_required"
    STALE_REF = "stale_ref"
    FLAG_SECURE = "flag_secure"
    ACCESSIBILITY_DISABLED = "accessibility_disabled"
    NOT_ALLOWED = "not_allowed"
    MISSING_SNAPSHOT = "missing_snapshot"
    INVALID_ACTION = "invalid_action"
    UNKNOWN_ACTION = "unknown_action"
    EXEC_FAILED = "exec_failed"
    CANCELLED = "cancelled"
    INTERNAL = "internal"
    BACKGROUND_DISABLED = "background_disabled"
    BACKGROUND_UNAVAILABLE = "background_unavailable"
    BACKGROUND_ONLY = "background_only"
    HELPER_UNAVAILABLE = "helper_unavailable"
    DISPLAY_UNAVAILABLE = "display_unavailable"
    APP_IN_USE_ON_MAIN = "app_in_use_on_main"
    APP_BUSY_ON_OTHER_DISPLAY = "app_busy_on_other_display"
    SLOT_OWNED = "slot_owned_by_other_task"
    INSTANCE_LIMIT = "app_instance_limit"
    INSTANCE_UNAVAILABLE = "app_instance_unavailable"
    THERMAL_PAUSED = "thermal_paused"
    DISPLAY_POOL_FULL = "display_pool_full"
    UNSUPPORTED_BACKGROUND_ACTION = "unsupported_background_action"
    DEVICE_LOCKED = "device_locked"
    PAUSED = "paused"
    SAFETY_BLOCKED = "safety_blocked"
    SAFETY_DENIED = "safety_denied"


_ACTION_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")
_SESSION_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$")

_MAX_TIMEOUT = 600.0
_MIN_TIMEOUT = 1.0


def validate_action(action: dict[str, Any]) -> dict[str, Any]:
    """校验并规范化一个动作,返回错误信息 dict 或空 dict(合法)。

    校验覆盖:必填字段、类型、超时范围、snapshotId 要求、动作特定字段。
    """
    if not isinstance(action, dict):
        return {"code": ErrorCode.INVALID_ACTION, "message": "action must be an object"}

    action_type = action.get("type")
    if not isinstance(action_type, str) or action_type not in ActionType.ALL:
        return {
            "code": ErrorCode.UNKNOWN_ACTION,
            "message": f"unknown action type: {action_type!r}",
        }

    action_id = action.get("actionId")
    if not isinstance(action_id, str) or not _ACTION_ID_RE.match(action_id):
        return {
            "code": ErrorCode.INVALID_ACTION,
            "message": "actionId is required (1-128 chars, letters/numbers/_.:-)",
        }

    session_id = action.get("sessionId")
    if not isinstance(session_id, str) or not _SESSION_ID_RE.match(session_id):
        return {
            "code": ErrorCode.INVALID_ACTION,
            "message": "sessionId is required (1-128 chars, letters/numbers/_.:-)",
        }

    timeout = action.get("timeout")
    if not isinstance(timeout, (int, float)) or isinstance(timeout, bool):
        return {"code": ErrorCode.INVALID_ACTION, "message": "timeout must be a number"}
    if not (_MIN_TIMEOUT <= float(timeout) <= _MAX_TIMEOUT):
        return {
            "code": ErrorCode.INVALID_ACTION,
            "message": f"timeout must be between {_MIN_TIMEOUT} and {_MAX_TIMEOUT}",
        }

    display = action.get("display", "background")
    if display not in {"foreground", "background"}:
        return {"code": ErrorCode.INVALID_ACTION, "message": "display must be foreground or background"}

    snapshot_id = action.get("snapshotId")
    if ActionType.requires_snapshot(action_type) and not _valid_snapshot(snapshot_id):
        return {
            "code": ErrorCode.MISSING_SNAPSHOT,
            "message": f"{action_type} requires a valid snapshotId",
        }

    type_specific = _validate_type_specific(action_type, action)
    return type_specific


def _validate_type_specific(action_type: str, action: dict[str, Any]) -> dict[str, Any]:
    if action_type in ActionType.CALLS:
        task = action.get("taskKey")
        if not isinstance(task, str) or not re.fullmatch("[a-f0-9]{32}", task):
            return {"code": ErrorCode.INVALID_ACTION, "message": "call requires a task"}
        setting = action_type == ActionType.CALL_VOICE
        if setting and (action.get("userDirected") is not True or "number" in action or "goal" in action):
            return {"code": ErrorCode.INVALID_ACTION, "message": "invalid voice request"}
        tuning = {"speedPct", "volumePct"}.intersection(action)
        if setting and not tuning and "voice" not in action:
            return {"code": ErrorCode.INVALID_ACTION, "message": "empty voice request"}
        if tuning and (action_type not in (ActionType.CALL_VOICE, ActionType.CALL_DIAL) or
                       any(type(action[k]) is not int or not 50 <= action[k] <= 200 for k in tuning)):
            return {"code": ErrorCode.INVALID_ACTION, "message": "invalid voice multiplier"}
        if "voice" in action:
            if (not setting and action_type != ActionType.CALL_DIAL) or action.get("voice") not in ("owner", "vivi"):
                return {"code": ErrorCode.INVALID_ACTION, "message": "invalid voice"}
        if "ownerVoice" in action and (
                not setting or action.get("voice") != "owner" or not isinstance(action["ownerVoice"], str)
                or not re.fullmatch(r"S_[a-zA-Z0-9_-]{4,96}", action["ownerVoice"])):
            return {"code": ErrorCode.INVALID_ACTION, "message": "invalid owner voice"}
        if action_type == ActionType.CALL_DIAL:
            number, goal = action.get("number"), action.get("goal")
            if (not isinstance(number, str) or not re.fullmatch(r"(?:1[3-9][0-9]{9}|0(?:10|2[0-57-9]|[3-9][0-9]{2})[2-8][0-9]{6,7})", number)
                    or number.startswith(("168", "179")) or action.get("userDirected") is not True
                    or not isinstance(goal, str) or not goal.strip() or len(goal.encode("utf-16-le", "surrogatepass")) > 1000):
                return {"code": ErrorCode.INVALID_ACTION, "message": "invalid call target or task"}
        return {}
    if action_type == ActionType.UI_WATCH:
        if (action.get("display") != "background" or action.get("mode") not in ("changes", "video")
                or type(action["timeout"]) is not int or action["timeout"] > 30
                or not isinstance(action.get("packageName"), str)
                or not re.fullmatch(r"[a-zA-Z][\w]*(?:\.[a-zA-Z0-9_]+)+", action["packageName"], re.ASCII)
                or not isinstance(action.get("displaySlot"), str)
                or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,31}", action["displaySlot"])):
            return {"code": ErrorCode.INVALID_ACTION, "message": "invalid background watch"}
        return {}
    if action_type == ActionType.APP_LAUNCH:
        package_name = action.get("packageName")
        if not isinstance(package_name, str) or not package_name.strip() or len(package_name) > 255:
            return {"code": ErrorCode.INVALID_ACTION, "message": "app.launch requires packageName"}
        return {}
    if action_type == ActionType.APP_OPEN_URL:
        url = action.get("url")
        if not isinstance(url, str) or "://" not in url or len(url) > 2048:
            return {"code": ErrorCode.INVALID_ACTION, "message": "app.open_url requires a valid url with scheme://"}
        return {}
    if action_type == ActionType.APP_HANDOFF_TO_MAIN:
        package_name = action.get("packageName")
        if package_name is not None and (not isinstance(package_name, str) or len(package_name) > 255):
            return {"code": ErrorCode.INVALID_ACTION, "message": "app.handoff_to_main packageName must be a string"}
        return {}
    if action_type == ActionType.UI_OBSERVE:
        include_screenshot = action.get("includeScreenshot", True)
        if not isinstance(include_screenshot, bool):
            return {"code": ErrorCode.INVALID_ACTION, "message": "includeScreenshot must be boolean"}
        return {}
    if action_type in (ActionType.UI_TAP, ActionType.UI_DOUBLE_TAP):
        x = action.get("x")
        y = action.get("y")
        if not _is_number(x) or not _is_number(y):
            return {"code": ErrorCode.INVALID_ACTION, "message": f"{action_type} requires numeric x,y"}
        return {}
    if action_type == ActionType.UI_LONG_PRESS:
        if not _is_number(action.get("x")) or not _is_number(action.get("y")):
            return {"code": ErrorCode.INVALID_ACTION, "message": "ui.long_press requires numeric x,y"}
        duration = action.get("durationMs", 800)
        if not isinstance(duration, int) or isinstance(duration, bool) or not 500 <= duration <= 2000:
            return {"code": ErrorCode.INVALID_ACTION, "message": "ui.long_press durationMs must be 500-2000"}
        return {}
    if action_type == ActionType.UI_SWIPE:
        for key in ("startX", "startY", "endX", "endY"):
            if not _is_number(action.get(key)):
                return {
                    "code": ErrorCode.INVALID_ACTION,
                    "message": f"ui.swipe requires numeric {key}",
                }
        duration = action.get("durationMs", 300)
        if not _is_number(duration):
            return {"code": ErrorCode.INVALID_ACTION, "message": "ui.swipe durationMs must be a number"}
        return {}
    if action_type in (ActionType.UI_INPUT, ActionType.UI_CLIPBOARD_SET):
        text = action.get("text")
        if not isinstance(text, str):
            return {"code": ErrorCode.INVALID_ACTION, "message": "text must be a string"}
        if len(text) > 10000:
            return {"code": ErrorCode.INVALID_ACTION, "message": "text too long (max 10000)"}
        return {}
    if action_type == ActionType.UI_KEY:
        key_code = action.get("keyCode")
        key_name = action.get("key")
        valid_code = isinstance(key_code, int) and not isinstance(key_code, bool) and key_code > 0
        valid_name = isinstance(key_name, str) and bool(key_name.strip())
        if not valid_code and not valid_name:
            return {"code": ErrorCode.INVALID_ACTION, "message": "ui.key requires key or positive keyCode"}
        return {}
    if action_type in (ActionType.UI_WAIT_FOR, ActionType.UI_SCROLL_TO):
        if not any(
            isinstance(action.get(k), str) and action.get(k).strip()
            for k in ("matchText", "matchDesc", "matchViewId")
        ):
            return {"code": ErrorCode.INVALID_ACTION, "message": f"{action_type} requires matchText, matchDesc, or matchViewId"}
        return {}
    if action_type == ActionType.UI_BATCH:
        steps = action.get("steps")
        if not isinstance(steps, list) or not (1 <= len(steps) <= 8):
            return {"code": ErrorCode.INVALID_ACTION, "message": "ui.batch requires 1-8 steps"}
        for step in steps:
            if not isinstance(step, dict) or step.get("type") not in {
                ActionType.APP_LAUNCH, ActionType.APP_OPEN_URL, ActionType.UI_TAP, ActionType.UI_DOUBLE_TAP, ActionType.UI_INPUT,
                ActionType.UI_SWIPE, ActionType.UI_BACK, ActionType.UI_KEY, ActionType.UI_WAIT_FOR, ActionType.UI_SCROLL_TO,
            }:
                return {"code": ErrorCode.INVALID_ACTION, "message": "invalid step in ui.batch"}
        return {}
    return {}


def build_action(
    action_type: str,
    action_id: str,
    session_id: str,
    *,
    timeout: float = 10.0,
    snapshot_id: str | None = None,
    **fields: Any,
) -> dict[str, Any]:
    """构造一个合法动作。fields 直接透传动作特定参数。"""
    action: dict[str, Any] = {
        "type": action_type,
        "actionId": action_id,
        "sessionId": session_id,
        "timeout": timeout,
    }
    if snapshot_id is not None:
        action["snapshotId"] = snapshot_id
    action.update(fields)
    return action


def build_result(
    action_id: str,
    session_id: str,
    *,
    result: dict[str, Any] | None = None,
    snapshot: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """构造成功响应。"""
    out: dict[str, Any] = {
        "actionId": action_id,
        "sessionId": session_id,
        "status": ErrorCode.OK,
        "result": result or {},
    }
    if snapshot is not None:
        out["snapshot"] = snapshot
    return out


def build_error(
    action_id: str | None,
    session_id: str | None,
    code: str,
    message: str,
    *,
    detail: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """构造失败响应。actionId/sessionId 未知时可传 None。"""
    out: dict[str, Any] = {
        "actionId": action_id,
        "sessionId": session_id,
        "status": "error",
        "error": {"code": code, "message": message},
    }
    if detail:
        out["error"]["detail"] = detail
    return out


# ---------------------------------------------------------------------------
# 脱敏(安全门 A6)
# ---------------------------------------------------------------------------

_SENSITIVE_TEXT_RE = re.compile(
    r"(password|passwd|pwd|验证码|短信|校验码|动态码|otp|verification\s*code|"
    r"one-?time\s*pass|captcha|安全码|支付密码|登录密码|身份证|银行卡|卡号)",
    re.IGNORECASE,
)

_REDACTED = "[REDACTED]"


def redact_node_tree(root: dict[str, Any]) -> dict[str, Any]:
    """对序列化前的节点树做敏感字段脱敏。

    规则:
    - isPassword / password 节点:text、contentDescription、hint、子节点内容全部 [REDACTED]。
    - text/desc/hint 命中敏感关键词(验证码/密码/OTP 等)的节点同样脱敏。
    - 保留节点结构、bounds、viewId(便于定位),只抹掉敏感内容。
    返回新的 dict,不修改入参(调用方换成返回值再序列化)。
    """
    import copy

    out = copy.deepcopy(root)
    _redact_node(out)
    return out


def _redact_node(node: dict[str, Any]) -> bool:
    """就地脱敏一个节点,返回该节点是否需要整棵子树脱敏。"""
    if not isinstance(node, dict):
        return False

    is_password = bool(node.get("isPassword") or node.get("password"))
    text = node.get("text")
    desc = node.get("contentDescription")
    hint = node.get("hint")
    looks_sensitive = _SENSITIVE_TEXT_RE.search(
        " ".join(str(x) for x in (text, desc, hint) if isinstance(x, str))
    )

    force_subtree = is_password or (looks_sensitive is not None)

    if force_subtree:
        for key in ("text", "contentDescription", "hint", "content_description"):
            if key in node:
                node[key] = _REDACTED

    children = node.get("children")
    if isinstance(children, list):
        for child in children:
            if force_subtree:
                _redact_subtree(child)
            else:
                _redact_node(child)
    return force_subtree


def _redact_subtree(node: Any) -> None:
    if isinstance(node, dict):
        for key in ("text", "contentDescription", "hint", "content_description"):
            if key in node:
                node[key] = _REDACTED
        children = node.get("children")
        if isinstance(children, list):
            for child in children:
                _redact_subtree(child)


def redact_input_text(text: str) -> str:
    """输入内容的日志安全形态。

    输入文本本身绝不进入日志/响应/缓存;此函数返回一个不可逆的指纹
    (长度+sha 前 8 位),仅用于调试追踪,不泄露明文。
    """
    import hashlib

    digest = hashlib.sha256(text.encode("utf-8")).hexdigest()[:8]
    return f"input[len={len(text)},sha={digest}]"


# ---------------------------------------------------------------------------
# 内部工具
# ---------------------------------------------------------------------------


def _valid_snapshot(value: Any) -> bool:
    return isinstance(value, str) and bool(value) and len(value) <= 256


def _is_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)
