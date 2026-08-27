"""nami-mobile-use 通用动作协议。

三方(server/cli/android)共同依赖的最小 JSON 动作协议与错误模型。
Android 侧以 Kotlin 手写等价逻辑,以本模块语义为真源。
"""

from .protocol import (
    ActionType,
    ErrorCode,
    build_action,
    build_error,
    build_result,
    validate_action,
)

__all__ = [
    "ActionType",
    "ErrorCode",
    "build_action",
    "build_error",
    "build_result",
    "validate_action",
]