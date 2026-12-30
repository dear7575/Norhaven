import logging
from collections.abc import Callable
from datetime import datetime, timezone
from typing import Any

import httpx

from app.services.outside import ServiceError


logger = logging.getLogger(__name__)
TIMEOUT_SECONDS = 12
# 图表最多返回的点数，手机屏幕放不下更多。
CHART_POINTS = 120
# 节点列表里的小图画最近一小时：网速每 2 分钟一个点，延迟每 5 分钟一根柱子。
TREND_SECONDS = 3600
NET_STEP = 120
PING_STEP = 300
TREND_RECORDS = 12000


class KomariError(ServiceError):
    """读取 Komari 失败，消息可直接显示给用户。"""


class SessionLost(KomariError):
    """登录状态已失效。"""


def _time(value: Any) -> datetime | None:
    try:
        parsed = datetime.fromisoformat(str(value))
    except ValueError:
        return None
    if parsed.year < 2000:
        return None
    return parsed if parsed.tzinfo else parsed.replace(tzinfo=timezone.utc)


def _iso(value: Any) -> str | None:
    parsed = _time(value)
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ") if parsed else None


def region_code(region: str | None) -> str | None:
    """把国旗表情转成两位地区代码；无法识别时返回 None。"""

    letters = [chr(ord(char) - 0x1F1E6 + ord("A")) for char in region or "" if 0x1F1E6 <= ord(char) <= 0x1F1FF]
    if len(letters) == 2:
        return "".join(letters)
    raw = (region or "").strip().upper()
    return raw if len(raw) == 2 and raw.isascii() and raw.isalpha() else None


def traffic_used(kind: str | None, up: int, down: int) -> int:
    """按 Komari 的计费方式计算已用流量。"""

    return {"sum": up + down, "min": min(up, down), "up": up, "down": down}.get(kind or "max", max(up, down))


def _ping(stats: dict[str, Any] | None) -> tuple[int | None, float | None]:
    items = list((stats or {}).values())
    latest = [item["latest"] for item in items if item.get("latest", -1) >= 0]
    loss = [item.get("loss") or 0 for item in items]
    return (round(sum(latest) / len(latest)) if latest else None), (round(sum(loss) / len(loss), 1) if loss else None)


def _answered(value: Any) -> int | float | None:
    """延迟的数值；Komari 用 -1 表示没有连通。"""

    return value if isinstance(value, (int, float)) and value >= 0 else None


def _pings(stats: dict[str, Any] | None) -> list[dict[str, Any]]:
    """每项监测各自的最新延迟和丢包。"""

    ordered = sorted((stats or {}).items(), key=lambda item: (len(item[0]), item[0]))
    return [
        {"id": key, "name": item.get("name") or f"监测 {key}", "latest": _answered(item.get("latest")), "loss": round(item.get("loss") or 0, 1)}
        for key, item in ordered
    ]


def build_node(info: dict[str, Any], status: dict[str, Any] | None) -> dict[str, Any]:
    """合并节点信息和最新状态；没有状态时各项数值为 None。"""

    status = status or {}
    latency, loss = _ping(status.get("ping"))
    up, down = int(status.get("net_total_up") or 0), int(status.get("net_total_down") or 0)
    return {
        "id": info["uuid"],
        "name": info.get("name") or "未命名节点",
        "region": region_code(info.get("region")),
        "group": info.get("group") or "",
        "os": info.get("os") or "",
        "cores": info.get("cpu_cores") or 0,
        "online": bool(status.get("online")),
        "lastSeen": _iso(status.get("time")),
        "uptime": status.get("uptime") or 0,
        "cpu": status.get("cpu"),
        "load": status.get("load"),
        "ram": status.get("ram"),
        "ramTotal": status.get("ram_total") or info.get("mem_total") or 0,
        "swap": status.get("swap"),
        "swapTotal": status.get("swap_total") or info.get("swap_total") or 0,
        "disk": status.get("disk"),
        "diskTotal": status.get("disk_total") or info.get("disk_total") or 0,
        "netIn": status.get("net_in"),
        "netOut": status.get("net_out"),
        "process": status.get("process"),
        "connections": status.get("connections"),
        "ping": latency,
        "loss": loss,
        "pings": _pings(status.get("ping")),
        "trafficUp": up,
        "trafficDown": down,
        "trafficUsed": traffic_used(info.get("traffic_limit_type"), up, down),
        "trafficLimit": info.get("traffic_limit") or 0,
        "trafficResetAt": _iso(status.get("traffic_cycle_end")),
        "expiredAt": _iso(info.get("expired_at")),
    }


def downsample(records: list[dict[str, Any]], fields: dict[str, str], start: float, seconds: float) -> list[dict[str, Any]]:
    """按时间分段取平均值；没有数据的时段不返回，图上会断开。"""

    step = seconds / CHART_POINTS
    buckets: dict[int, list[dict[str, Any]]] = {}
    for record in records:
        at = _time(record.get("time"))
        if at is not None and at.timestamp() >= start:
            buckets.setdefault(min(int((at.timestamp() - start) / step), CHART_POINTS - 1), []).append(record)
    points = []
    for index in sorted(buckets):
        point: dict[str, Any] = {"t": round(start + (index + 0.5) * step)}
        for name, field in fields.items():
            values = [record[field] for record in buckets[index] if isinstance(record.get(field), (int, float))]
            point[name] = round(sum(values) / len(values), 2) if values else None
        points.append(point)
    return points


def _slots(records: list[dict[str, Any]], step: int, end: float) -> list[list[dict[str, Any]]]:
    """把到 [end] 为止最近一小时的记录按时间分成等长的几段。"""

    count = TREND_SECONDS // step
    slots: list[list[dict[str, Any]]] = [[] for _ in range(count)]
    for record in records:
        at = _time(record.get("time"))
        if at is not None and 0 <= (index := int((at.timestamp() - end + TREND_SECONDS) // step)) < count:
            slots[index].append(record)
    return slots


def _means(slots: list[list[dict[str, Any]]], field: str) -> list[int | None]:
    """每段的平均值，没有数据的时段是 None。"""

    found = [[value for record in slot if (value := _answered(record.get(field))) is not None] for slot in slots]
    return [round(sum(values) / len(values)) if values else None for values in found]


def build_trends(load: dict[str, Any], ping: dict[str, Any], now: float) -> dict[str, Any]:
    """整理全部节点最近一小时的网速和延迟；分段固定在整点上，刷新时图不会左右晃动。"""

    def end(step: int) -> int:
        return (int(now) // step + 1) * step

    nodes: dict[str, dict[str, Any]] = {}
    for node_id, records in (load.get("records") or {}).items():
        slots = _slots(records, NET_STEP, end(NET_STEP))
        nodes[node_id] = {"netIn": _means(slots, "net_in"), "netOut": _means(slots, "net_out"), "pings": []}
    lines: dict[tuple[str, str], list[dict[str, Any]]] = {}
    for record in ping.get("records") or []:
        if record.get("client"):
            lines.setdefault((record["client"], str(record.get("task_id"))), []).append(record)
    for (node_id, task_id), records in lines.items():
        slots = _slots(records, PING_STEP, end(PING_STEP))
        nodes.setdefault(node_id, {"netIn": [], "netOut": [], "pings": []})["pings"].append({
            "id": task_id,
            "values": _means(slots, "value"),
            # 每段里没有连通的比例。
            "lost": [round(sum(_answered(record.get("value")) is None for record in slot) / len(slot), 2) if slot else 0 for slot in slots],
        })
    return {"nodes": nodes}


class KomariClient:
    """通过 Komari 的 JSON-RPC 接口读取节点，只读不写。"""

    def __init__(self, base_url: str, api_key: str = "", client_factory: Callable[..., httpx.Client] = httpx.Client, session: str = "") -> None:
        """初始化客户端；API Key 和 [session]（管理员的登录状态）都为空时按访客身份读取。"""

        self.base_url = base_url
        self.api_key = api_key
        self.session = session
        self.client_factory = client_factory

    def _open(self) -> httpx.Client:
        headers = {"authorization": f"Bearer {self.api_key}"} if self.api_key else {}
        if self.session:
            headers["cookie"] = f"session_token={self.session}"
        # 不跟随跳转，避免把 API Key 带到其他网站；地址可能在内网，不走代理。
        return self.client_factory(timeout=TIMEOUT_SECONDS, headers=headers, follow_redirects=False, trust_env=False)

    def _call(self, client: httpx.Client, method: str, params: dict[str, Any] | None = None) -> Any:
        try:
            response = client.post(f"{self.base_url}/api/rpc2", json={"jsonrpc": "2.0", "id": 1, "method": method, "params": params or {}})
        except httpx.TimeoutException as exc:
            raise KomariError("Komari 响应超时") from exc
        except (httpx.HTTPError, httpx.InvalidURL) as exc:
            raise KomariError("连不上 Komari，请检查地址") from exc
        if response.status_code in {401, 403}:
            if self.session:
                raise SessionLost("登录已失效，请重新登录")
            raise KomariError("API Key 不正确" if self.api_key else "这个 Komari 是私有站点，需要填写 API Key")
        if response.is_redirect:
            raise KomariError("这个地址会跳转到别处，请填写跳转后的地址")
        if response.status_code >= 500:
            raise KomariError(f"Komari 暂时不可用（{response.status_code}）")
        try:
            body = response.json()
        except ValueError as exc:
            raise KomariError("这个地址返回的不是 Komari 的内容") from exc
        if not isinstance(body, dict) or ("result" not in body and "error" not in body):
            raise KomariError("这个地址返回的不是 Komari 的内容，Komari 版本可能过旧")
        if body.get("error"):
            message = body["error"].get("message") if isinstance(body["error"], dict) else None
            raise KomariError(f"Komari 返回错误：{message or '未知原因'}")
        return body["result"]

    def _confirm(self, client: httpx.Client) -> None:
        # 登录失效后，公开站点会把请求当作访客处理，不会报错，要主动确认。
        if self.session and not (self._call(client, "common:getMe") or {}).get("logged_in"):
            raise SessionLost("登录已失效，请重新登录")

    def check(self) -> int:
        """验证地址和 API Key，返回能看到的节点数。"""

        with self._open() as client:
            # Komari 会把错误的密钥当作访客处理，需要单独确认。
            if self.api_key and not (self._call(client, "common:getMe") or {}).get("logged_in"):
                raise KomariError("API Key 不正确")
            return len(self._call(client, "common:getNodes") or {})

    def nodes(self) -> list[dict[str, Any]]:
        """读取全部节点及最新状态，顺序与 Komari 首页一致。"""

        with self._open() as client:
            self._confirm(client)
            infos = self._call(client, "common:getNodes") or {}
            statuses = self._call(client, "common:getNodesLatestStatus") or {}
        ordered = sorted(infos.values(), key=lambda item: (item.get("weight") or 0, item.get("name") or ""))
        return [build_node(info, statuses.get(info["uuid"])) for info in ordered]

    def ping_stats(self) -> list[dict[str, Any]]:
        """读取最近一小时每项监测的平均延迟和丢包。"""

        with self._open() as client:
            self._confirm(client)
            found = self._call(client, "common:getRecords", {"type": "ping", "hours": 1, "maxCount": 1}) or {}
        return found.get("tasks") or []

    def trends(self) -> dict[str, Any]:
        """一次读取全部节点最近一小时的网速和延迟。"""

        query = {"hours": 1, "maxCount": TREND_RECORDS}
        with self._open() as client:
            self._confirm(client)
            load = self._call(client, "common:getRecords", {"type": "load", "load_type": "network", **query}) or {}
            ping = self._call(client, "common:getRecords", {"type": "ping", **query}) or {}
        return build_trends(load, ping, datetime.now(timezone.utc).timestamp())

    def history(self, node_id: str, hours: int) -> dict[str, Any]:
        """读取节点最近一段时间的负载和延迟。"""

        with self._open() as client:
            self._confirm(client)
            load = self._call(client, "common:getRecords", {"type": "load", "uuid": node_id, "hours": hours, "maxCount": 1000}) or {}
            ping = self._call(client, "common:getRecords", {"type": "ping", "uuid": node_id, "hours": hours, "maxCount": 2000}) or {}
        seconds = hours * 3600
        start = datetime.now(timezone.utc).timestamp() - seconds
        records = (load.get("records") or {}).get(node_id) or []
        answered = [record for record in ping.get("records") or [] if (record.get("value") or 0) >= 0]
        by_task: dict[str, list[dict[str, Any]]] = {}
        for record in answered:
            by_task.setdefault(str(record.get("task_id")), []).append(record)
        pings = []
        for task in ping.get("tasks") or []:
            key = str(task["id"])
            found = by_task.get(key, [])
            pings.append({
                "id": key,
                "name": task.get("name") or f"监测 {key}",
                "latest": _answered(task.get("latest")),
                # 全部没有连通时 Komari 给出的平均值是 0。
                "average": _answered(task.get("avg")) if found else None,
                "loss": round(task.get("loss") or 0, 1) if task.get("total") else None,
                "points": downsample(found, {"value": "value"}, start, seconds),
            })
        return {
            "start": round(start),
            "end": round(start + seconds),
            "load": downsample(records, {
                "cpu": "cpu", "ram": "ram", "disk": "disk", "netIn": "net_in", "netOut": "net_out",
            }, start, seconds),
            # 全部监测的平均值，留给 3.3 以前的 App。
            "ping": downsample(answered, {"value": "value"}, start, seconds),
            "pings": pings,
        }
