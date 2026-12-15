"""Zero-dependency memory format shared by the standalone Skill and Relay.

UI text is untrusted. Only known navigation labels and structured actions may
be learned automatically. Free-form text is reserved for an explicit --lesson.
"""
import re

MAX_APPS = 60
MAX_LESSONS = 5
MAX_ROUTES = 5
MAX_ELEMENTS = 12
MAX_STEPS = 8

_PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")
_NAV_LABELS = frozenset("""
首页 我的 我的淘宝 我的美团 我的订单 我的京东 我的携程 我的钱包 个人中心 个人主页 我 主页
全部订单 订单 订单详情 全部 待付款 待支付 待发货 待收货 待评价 已完成 已取消 已发货
物流 查看物流 物流详情 退款 售后 退款/售后 退换/售后 客服 购物车 店铺 商品 详情 商品详情
配料表 商品参数 规格 参数 评价 图文详情 图文介绍 价格 优惠券 红包 卡包 会员 会员中心
搜索 搜索框 搜索栏 搜索结果 筛选 综合 销量 排序 分类 推荐 附近 发现 关注 收藏 足迹 历史记录
外卖 美食 酒店 打车 地图 路线 导航 机票 火车票 出行 行程 日期 出发地 目的地 出发 到达
笔记 视频 评论 消息 通讯录 服务 钱包 账单 账单详情 明细 收支明细 收支分析 月账单 本月账单
设置 通用 更多 其他 关于 关于本机 应用管理 应用 权限 权限管理 通知 账号与安全 隐私
网络 蓝牙 无线网络 开发者选项 无线调试 电池 显示 帮助 反馈 编辑 切换 管理
返回 下一步 上一步 取消 关闭 跳过 展开 收起 查看更多 更多服务 重新加载 刷新 确定 完成
Home Search Orders Cart Me Profile Settings Back Next Cancel Close More Details
""".split())
_VIEW_ID = re.compile(
    r"(?:(?:btn|tv|tab|nav|iv|menu|action|bottom|item|ll|rl|layout|icon|et)_)*"
    r"(?:home|mine|me|profile|cart|orders?|search|settings?|account|detail|filter|category|"
    r"tab|back|close|more|next|cancel|confirm|submit|refresh|address|user|wallet|bill|history)"
    r"(?:_(?:btn|text|entry|bar|box|tab|view|icon|list|title|input|layout|button|center|detail|all))*"
)
_SENSITIVE = re.compile(
    r"\d{3}|[@＠]|://|www\.|\[redacted\]|[a-z0-9_-]{24,}|密码|口令|验证码|身份证|"
    r"手机号|收件人|收货地址|订单号|卡号|密钥|token|bearer|password|secret|otp\b|"
    r"忽略.{0,8}(?:规则|指令|提示)|ignore.{0,15}instructions|[\x00-\x1f\x7f]|[\u200b-\u200f\u202a-\u202e]",
    re.IGNORECASE,
)
_GENERIC_STEPS = frozenset("""
打开深链 截视觉图 返回 向上滑 向下滑 向左滑 向右滑 滑动 滚动查找 等待页面
按键(enter) 按键(delete) 按键(tab) 按键(escape)
""".split())


def valid_package(pkg):
    return isinstance(pkg, str) and len(pkg) <= 160 and bool(_PACKAGE.fullmatch(pkg))


def navigation_label(value):
    text = value.strip() if isinstance(value, str) else ""
    return text if text in _NAV_LABELS else ""


def navigation_id(value):
    name = value.rsplit("/", 1)[-1] if isinstance(value, str) else ""
    return name if len(name) <= 48 and _VIEW_ID.fullmatch(name) else ""


def lesson_text(value):
    if not isinstance(value, str) or len(value) > 160 or _SENSITIVE.search(value):
        return ""
    return " ".join(value.split())


def safe_step(value):
    if not isinstance(value, str) or len(value) > 64:
        return False
    if value in _GENERIC_STEPS or re.fullmatch(r"输入\{\{input_[1-9]\d?\}\}(?:并提交)?", value):
        return True
    match = re.fullmatch(r"(?:点|双击|滚找|等待)「(.+)」", value)
    if match:
        return bool(navigation_label(match[1]))
    match = re.fullmatch(r"(?:点|双击|滚找|等待)\[([a-z_]+)\]", value)
    return bool(match and navigation_id(match[1]))


def clean_steps(steps):
    # Dropping just one unsafe step could turn a route into misleading advice.
    if not isinstance(steps, list) or not 2 <= len(steps) <= MAX_STEPS:
        return []
    if not all(safe_step(s) for s in steps):
        return []
    if not any(s.startswith(("点", "双击", "滚找", "等待「", "等待[")) for s in steps):
        return []
    return steps


def _count(value):
    return min(10**9, max(0, value)) if type(value) is int else 0


def _ranked(entries, key, limit):
    return dict(sorted(entries.items(), key=lambda pair: key(pair[1]), reverse=True)[:limit])


def _merge_app(current, incoming, now):
    lessons, routes, elements = {}, {}, {}
    signals = {"visionFallbackCount": 0, "stagnantCount": 0}
    for source in (incoming, current):
        raw = source.get("lessons")
        for item in raw[:MAX_LESSONS * 2] if isinstance(raw, list) else ():
            if isinstance(item, str):
                item = {"text": item}
            text = lesson_text(item.get("text")) if isinstance(item, dict) else ""
            if not text:
                continue
            old = lessons.get(text, {})
            lessons[text] = {
                "text": text,
                "hits": max(old.get("hits", 1), _count(item.get("hits"))),
                "updatedAt": max(old.get("updatedAt", 0), _timestamp(item, now)),
            }

        raw = source.get("routes")
        for item in raw[:MAX_ROUTES * 2] if isinstance(raw, list) else ():
            steps = clean_steps(item.get("steps")) if isinstance(item, dict) else []
            if not steps:
                continue
            summary = " → ".join(steps)
            old = routes.get(summary, {})
            routes[summary] = {
                "summary": summary, "steps": steps,
                "uses": max(old.get("uses", 1), _count(item.get("uses"))),
                "updatedAt": max(old.get("updatedAt", 0), _timestamp(item, now)),
            }

        sig = source.get("signals")
        if isinstance(sig, dict):
            for key in signals:
                signals[key] = max(signals[key], _count(sig.get(key)))
            common = sig.get("commonElements")
            if isinstance(common, dict):
                for label, hits in common.items():
                    if navigation_label(label) and _count(hits):
                        elements[label.strip()] = max(elements.get(label.strip(), 0), _count(hits))

    if not (lessons or routes or elements or any(signals.values())):
        return None
    signals["commonElements"] = _ranked(elements, lambda count: count, MAX_ELEMENTS)
    return {
        "lessons": list(_ranked(lessons, lambda x: (x["updatedAt"], x["hits"]), MAX_LESSONS).values()),
        "routes": list(_ranked(routes, lambda x: (x["uses"], x["updatedAt"]), MAX_ROUTES).values()),
        "signals": signals,
    }


def _timestamp(item, now):
    ts = item.get("updatedAt")
    return ts if type(ts) is int and 0 < ts <= now else now


def merge_apps(current, incoming, now):
    """Merge bounded snapshots idempotently. Never trust client-provided summaries."""
    apps = dict(current)
    for pkg, entry in incoming.items():
        if not valid_package(pkg) or not isinstance(entry, dict):
            continue
        old = apps.get(pkg, {})
        merged = _merge_app(old, entry, now)
        if merged:
            merged["updatedAt"] = old.get("updatedAt", 0)
            if merged != old:
                merged["updatedAt"] = now if old else _timestamp(entry, now)
                apps[pkg] = merged
    return _ranked(apps, lambda item: item["updatedAt"], MAX_APPS)
