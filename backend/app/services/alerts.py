import logging
import threading
import time
from collections.abc import Callable
from datetime import datetime
from typing import Any

from app.db.alert_repository import AlertRepository
from app.db.hub_repository import HubRepository, service_source_id
from app.services.notices import NoticeRateError, NoticeService


logger = logging.getLogger(__name__)
# 每项的名称和默认规则；limit 是百分比，seconds 是持续多久才提醒。
METRICS: dict[str, tuple[str, dict[str, Any]]] = {
    "offline": ("离线", {"on": True, "limit": 0, "seconds": 120}),
    "disk": ("硬盘", {"on": True, "limit": 85, "seconds": 0}),
    "traffic": ("流量", {"on": True, "limit": 85, "seconds": 0}),
    "ram": ("内存", {"on": True, "limit": 95, "seconds": 600}),
    "cpu": ("CPU", {"on": True, "limit": 95, "seconds": 600}),
}
# 降到限额以下这么多才算恢复，避免在限额附近反复提醒。
MARGIN = 5
# 每分钟检查一次，时间上差几秒也算到了。
SLACK_SECONDS = 5
# 中间断了这么久没有检查，占用类的持续时间重新算。
GAP_SECONDS = 300
# 同时变化的节点超过这个数时合并成一条。
MERGE_ABOVE = 3
# 两处检查和告警合并可能同时修改进度，一次只让一处改。
CHECKING = threading.RLock()
LEVELS = {"", "ring", "silent", "list"}


def duration_text(seconds: float) -> str:
    """把时长写成“12 分钟”这样的文字。"""

    minutes = max(1, round(seconds / 60))
    if minutes < 60:
        return f"{minutes} 分钟"
    if minutes < 48 * 60:
        hours, rest = divmod(minutes, 60)
        return f"{hours} 小时 {rest} 分钟" if rest else f"{hours} 小时"
    return f"{minutes // (24 * 60)} 天"


def size_text(value: float) -> str:
    """把字节数写成“1.5 TB”这样的文字。"""

    for unit in ("B", "KB", "MB", "GB"):
        if value < 1024:
            return f"{value:.0f} {unit}"
        value /= 1024
    return f"{value:.1f} TB"


def _stamp(value: Any) -> int | None:
    try:
        return int(datetime.fromisoformat(str(value)).timestamp())
    except ValueError:
        return None


def measure(node: dict[str, Any], metric: str) -> float | None:
    """节点这一项的数值（百分比）；没有读到时返回 None。离线时只看是否离线。"""

    if metric == "offline":
        return 0.0 if node["online"] else 100.0
    if not node["online"]:
        return None
    if metric == "cpu":
        return node.get("cpu")
    used, total = {
        "disk": (node.get("disk"), node.get("diskTotal")), "ram": (node.get("ram"), node.get("ramTotal")),
        "traffic": (node.get("trafficUsed"), node.get("trafficLimit")),
    }[metric]
    return used / total * 100 if used is not None and total else None


def tidy(rules: dict[str, Any]) -> dict[str, dict[str, Any]]:
    """检查提交的规则，只留下认识的内容。"""

    found = {}
    for metric, rule in rules.items():
        if metric not in METRICS or not isinstance(rule, dict):
            raise ValueError("没有这条告警规则")
        try:
            limit, seconds = int(rule.get("limit") or 0), int(rule.get("seconds") or 0)
        except (TypeError, ValueError) as exc:
            raise ValueError("告警规则的数值不正确") from exc
        if (metric != "offline" and not 10 <= limit <= 100) or not 0 <= seconds <= 86400:
            raise ValueError("告警规则的数值不正确")
        found[metric] = {"on": bool(rule.get("on")), "limit": 0 if metric == "offline" else limit, "seconds": seconds}
    return found


class AlertService:
    """按规则判断节点有没有异常：同一件事提醒一次，恢复时再说一次；进度存在数据库里，重启后接着判断。"""

    def __init__(self, repository: HubRepository, notices: NoticeService, clock: Callable[[], float] = time.time) -> None:
        """初始化告警。"""

        self.hub_repository = repository
        self.repository = AlertRepository(repository.engine)
        self.notices = notices
        self.clock = clock
        # 告警合并；没有时每件事各说各的。
        self.incidents: Any = None

    # ---------- 规则 ----------

    @staticmethod
    def _merge(*bodies: dict[str, Any]) -> dict[str, dict[str, Any]]:
        merged = {metric: dict(rule) for metric, (_, rule) in METRICS.items()}
        for body in bodies:
            merged |= {metric: rule for metric, rule in (body.get("rules") or {}).items() if metric in METRICS}
        return merged

    def describe(self, service_id: str) -> dict[str, Any]:
        """模块的规则、改过规则或暂停了的节点，以及正在发生的告警。"""

        found = self.repository.rules(service_id)
        base, now = found.pop("", {}), int(self.clock())
        nodes = []
        for node_id, body in found.items():
            paused = self._paused(body, now)
            if body.get("rules") or body.get("level") or paused:
                nodes.append({"node": node_id, "rules": body.get("rules") or {}, "level": body.get("level") or "", "paused": body["paused"] if paused else 0})
        return {
            "rules": self._merge(base), "recover": base.get("recover", True), "nodes": nodes,
            "firing": [row for row in self.firing() if row["service"] == service_id],
        }

    def firing(self) -> list[dict[str, Any]]:
        """正在发生的告警；[seconds] 为已经持续了多久。"""

        now = int(self.clock())
        return [
            {
                "service": row["service_id"], "node": row["node_id"], "name": row["name"], "metric": row["metric"],
                "value": None if row["metric"] == "offline" or row["value"] is None else int(row["value"]), "seconds": max(0, now - row["since"]),
            }
            for row in self.repository.firing()
        ]

    def save(self, service_id: str, rules: dict[str, Any], recover: bool) -> dict[str, Any]:
        """保存整个模块的规则。"""

        self.repository.save_rules(service_id, "", {"rules": tidy(rules), "recover": recover})
        self._settle(service_id)
        return self.describe(service_id)

    def save_node(self, service_id: str, node_id: str, rules: dict[str, Any], level: str) -> dict[str, Any]:
        """保存单个节点的规则；[rules] 只包含和模块不同的，空的表示跟随模块。"""

        if level not in LEVELS:
            raise ValueError("没有这种提醒方式")
        self.repository.save_rules(service_id, node_id, {"rules": tidy(rules), "level": level})
        self._settle(service_id)
        return self.describe(service_id)

    def pause(self, service_id: str, node_id: str, until: int) -> dict[str, Any]:
        """暂停一个节点的提醒：秒数形式的时间，0 为恢复提醒，-1 为到这次恢复前。"""

        now = int(self.clock())
        if until > 0 and not now < until <= now + 32 * 86400:
            raise ValueError("暂停的时间不正确")
        self.repository.pause(service_id, node_id, max(-1, until))
        return self.describe(service_id)

    def _settle(self, service_id: str) -> None:
        """改了规则后不再符合的直接去掉，不发“恢复”；它没有恢复，只是不用管了。"""

        rules, states = self.repository.rules(service_id), self.repository.states(service_id)
        kept = {}
        for (node_id, metric), row in states.items():
            rule = self._merge(rules.get("", {}), rules.get(node_id, {}))[metric]
            if rule["on"] and (metric == "offline" or (row["value"] or 0) >= rule["limit"]):
                kept[node_id, metric] = row
        if len(kept) != len(states):
            self.repository.replace_states(service_id, kept)

    @staticmethod
    def _paused(body: dict[str, Any], now: int) -> bool:
        return body.get("paused", 0) == -1 or body.get("paused", 0) > now

    # ---------- 检查 ----------

    def check(self, service: dict[str, Any], nodes: list[dict[str, Any]], partial: bool = False) -> None:
        """比较一次；[partial] 表示这次可能没有读到全部节点。"""

        with CHECKING:
            self._check(service, nodes, partial)

    def watching(self, service_id: str, node_id: str) -> bool:
        """这个节点离线时会不会提醒：规则开着，也没有暂停。"""

        rules = self.repository.rules(service_id)
        own = rules.get(node_id, {})
        return self._merge(rules.get("", {}), own)["offline"]["on"] and not self._paused(own, int(self.clock()))

    def is_offline(self, service_id: str, node_id: str) -> bool:
        """这个节点是不是已经算离线。"""

        return bool((self.repository.states(service_id).get((node_id, "offline")) or {}).get("firing"))

    def confirm_offline(self, service: dict[str, Any], node: dict[str, Any]) -> None:
        """上面的网址也打不开了，互相印证，不用等到规则里的时间。"""

        with CHECKING:
            states, now = self.repository.states(service["id"]), int(self.clock())
            before = states.get((node["id"], "offline"))
            state = before or {"name": node["name"], "since": now, "value": 100.0}
            state = {**state, "last": now, "firing": 1, "told": 1}
            self.repository.replace_states(service["id"], {**states, (node["id"], "offline"): state})
            if before and before["told"]:
                # 已经说过离线了，只把新的并进去。
                self.incidents.opened(service, node, state["since"])
                return
            rules = self.repository.rules(service["id"])
            self._tell_started(service, "offline", [(node, state, self._merge(rules.get("", {}), rules.get(node["id"], {}))["offline"])], rules, now)

    def _check(self, service: dict[str, Any], nodes: list[dict[str, Any]], partial: bool) -> None:
        service_id, now = service["id"], int(self.clock())
        known = (self.repository.watch(service_id) or {}).get("nodes") or set()
        rules, before = self.repository.rules(service_id), self.repository.states(service_id)
        base = rules.get("", {})
        ids = {node["id"] for node in nodes}
        after = {key: dict(row) for key, row in before.items() if partial or key[0] in ids}
        started: dict[str, list[tuple[dict[str, Any], dict[str, Any], dict[str, Any]]]] = {metric: [] for metric in METRICS}
        ended: dict[str, list[tuple[dict[str, Any], dict[str, Any]]]] = {metric: [] for metric in METRICS}
        for node in nodes:
            own = rules.get(node["id"], {})
            paused = self._paused(own, now)
            for metric, rule in self._merge(base, own).items():
                key = (node["id"], metric)
                state, value = after.get(key), measure(node, metric)
                if not rule["on"]:
                    after.pop(key, None)
                    continue
                if value is None:
                    continue
                limit = 50 if metric == "offline" else rule["limit"]
                if value < limit - (MARGIN if state and state["firing"] and metric != "offline" else 0):
                    after.pop(key, None)
                    if state and state["firing"] and state["told"]:
                        ended[metric].append((node, {**state, "value": value}))
                    continue
                if state is None:
                    state = after[key] = {"name": node["name"], "since": now, "last": now, "firing": 0, "told": 0, "value": value}
                    if metric == "offline" and node["id"] not in known:
                        # 第一次看到时就离线的不提醒，恢复时再说。
                        state |= {"since": min(now, _stamp(node.get("lastSeen")) or now), "firing": 1, "told": 1}
                elif metric != "offline" and not state["firing"] and now - state["last"] > GAP_SECONDS:
                    state["since"] = now
                state |= {"name": node["name"], "last": now, "value": value}
                if not state["firing"] and now - state["since"] >= rule["seconds"] - SLACK_SECONDS:
                    state["firing"] = 1
                if state["firing"] and not state["told"] and not paused:
                    state["told"] = 1
                    started[metric].append((node, state, rule))
            if own.get("paused") == -1 and not any(row["firing"] for key, row in after.items() if key[0] == node["id"]):
                self.repository.pause(service_id, node["id"], 0)
        if after != before:
            self.repository.replace_states(service_id, after)
        if not ids <= known or not known:
            self.repository.set_nodes(service_id, known | ids)
        for metric in METRICS:
            self._tell_started(service, metric, started[metric], rules, now)
            if base.get("recover", True):
                self._tell_ended(service, metric, ended[metric], rules, now)

    def _tell_started(self, service: dict[str, Any], metric: str, found: list, rules: dict[str, Any], now: int) -> None:
        label = METRICS[metric][0]
        # 每台都要记下来，合并成一条时也一样。
        opened = {}
        if metric == "offline" and self.incidents:
            opened = {node["id"]: self.incidents.opened(service, node, min(state["since"], _stamp(node.get("lastSeen")) or state["since"])) for node, state, _ in found}
        if len(found) > MERGE_ABOVE:
            title = f"{len(found)} 台节点离线" if metric == "offline" else f"{len(found)} 台节点{label}占用高"
            names = [node["name"] if metric == "offline" else f"{node['name']} {int(state['value'])}%" for node, state, _ in found]
            self._notify(service, title, "、".join(names), True, urgent=metric == "offline")
            return
        for node, state, rule in found:
            incident, affected = opened.get(node["id"], (None, ""))
            if metric == "offline":
                start = min(state["since"], _stamp(node.get("lastSeen")) or state["since"])
                title, body = f"{node['name']} 离线", affected or f"已离线 {duration_text(now - start)}"
            else:
                title = f"{node['name']} {label} {int(state['value'])}%"
                body = f"已用 {size_text(node['trafficUsed'])}，共 {size_text(node['trafficLimit'])}" if metric == "traffic" else f"超过了 {rule['limit']}%"
                if rule["seconds"]:
                    body = f"已持续 {duration_text(now - state['since'])}，{body}"
            self._notify(service, title, body, True, node, rules, incident=incident, urgent=metric == "offline")

    def _tell_ended(self, service: dict[str, Any], metric: str, found: list, rules: dict[str, Any], now: int) -> None:
        opened = {node["id"]: self.incidents.ended(service, node["id"]) for node, _ in found} if metric == "offline" and self.incidents else {}
        back = f"{METRICS[metric][0]}{' ' if metric == 'cpu' else ''}已恢复"
        if len(found) > MERGE_ABOVE:
            title = f"{len(found)} 台节点恢复在线" if metric == "offline" else f"{len(found)} 台节点{back}"
            self._notify(service, title, "、".join(node["name"] for node, _ in found), False)
            return
        for node, state in found:
            lasted = duration_text(now - state["since"])
            title, body = (f"{node['name']} 恢复在线", f"离线了 {lasted}") if metric == "offline" else (
                f"{node['name']} {back}", f"现在 {int(state['value'])}%，持续了 {lasted}")
            # 暂停期间的恢复只安静地放进通知栏。
            self._notify(service, title, body, False, node, rules, self._paused(rules.get(node["id"], {}), now), opened.get(node["id"]))

    def _notify(self, service: dict[str, Any], title: str, body: str, alert: bool, node: dict[str, Any] | None = None,
                rules: dict[str, Any] | None = None, silent: bool = False, incident: int | None = None, urgent: bool = False) -> None:
        source = self.hub_repository.ensure_source(service_source_id(service["id"]), service["kind"], service["name"])
        level = (rules or {}).get(node["id"], {}).get("level") if node else ""
        if level:
            source = {**source, "level": level, "own_level": level}
        about = {"type": "node", "service": service["id"], "id": node["id"], "name": node["name"]} if node else None
        if about and incident:
            about["incident"] = incident
        try:
            self.notices.receive(source, title, body, alert=alert, silent=silent, about=about, urgent=urgent)
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：service=%s title=%s", service["id"], title)
