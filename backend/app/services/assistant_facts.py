"""把各个模块的内容整理成简短的数据，给 Norhaven AI 助手用；要哪几种就只读哪几种。"""

import ipaddress
import logging
import re
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, tzinfo
from typing import Any

from agent.clean import MASK, clean
from app.services.docker import DockerService, docker_service
from app.services.hub import HubService, hub_service
from app.services.links import LinkService, link_service
from app.services.outside import parse_time
from app.services.renewlet_math import parse_day
from app.services.sites import SiteStore
from app.services.verification_code import CANDIDATE, KEYWORD


logger = logging.getLogger(__name__)
# 能查的几种内容，和分别来自哪些模块；为空的是 Norhaven 自己的。
SEES = {"nodes": ("komari",), "renew": ("renewlet",), "proxies": ("npm",), "watched": ("sites",), "containers": ("docker",), "notices": (), "mails": ("clawemail", "mailpit")}
TITLES = {"nodes": "节点", "outages": "节点离线记录", "renew": "续费", "due": "要付款的", "monthly": "每月花费", "proxies": "站点", "certs": "证书", "watched": "网址监测", "breaks": "网址断开记录",
          "containers": "容器", "notices": "通知", "mails": "邮件"}
HISTORY_HOURS = 168
HISTORY_SECONDS = 1800
BREAK_DAYS = 30
# 续费项目的实际状态；过了日期还没续的，Renewlet 里仍然写着使用中。
RENEW_STATES = {"active": "使用中", "trial": "试用中", "expired": "已过期，还没续费", "paused": "已暂停", "cancelled": "已取消"}
MAX_NODES, MAX_ROWS, MAX_MAILS, MAX_NOTICES = 40, 200, 20, 60
# Norhaven 自己的内容，不属于哪个模块。
NORHAVEN = {"id": "", "kind": "norhaven", "name": "Norhaven"}
GB = 1024 ** 3
_IPV4 = re.compile(r"(?<![\w.])(?:\d{1,3}\.){3}\d{1,3}(?![\w.]*\w)")
_IPV6 = re.compile(r"(?<![\w:])[0-9a-f]{0,4}(?::[0-9a-f]{0,4}){2,7}(?![\w:])", re.I)
_QUERY = re.compile(r"(https?://[^\s?#\"'<>）)]+)[?#][^\s\"'<>）)]*", re.I)
# 很长、字母数字混在一起的多半是密钥。
_LONG = re.compile(r"(?<![\w-])(?=[\w-]*\d)(?=[\w-]*[A-Za-z])[\w-]{32,}(?![\w-])", re.ASCII)


def _ip(match: re.Match[str]) -> str:
    try:
        ipaddress.ip_address(match.group())
    except ValueError:
        return match.group()
    return "[IP]"


def mask(text: str, limit: int = 100_000) -> str:
    """只去掉密码、密钥和 Token，以及网址后面的参数；其他的要用来管理，照原样留着。"""

    return _QUERY.sub(rf"\1?{MASK}", clean(text, limit))


def hide(text: str, limit: int = 100_000) -> str:
    """去掉验证码、密码、Token、IP 和网址后面的参数。靠规则识别，不保证认出每一种写法。"""

    text = _QUERY.sub(r"\1", text)
    text = _LONG.sub(MASK, clean(text, limit))
    text = _IPV6.sub(_ip, _IPV4.sub(_ip, text))
    # 提到验证码的文字里，像验证码的都去掉，宁可多去一点。
    return CANDIDATE.sub(MASK, text) if KEYWORD.search(text) else text


def percent(used: Any, total: Any) -> int | None:
    """占比，读不到时为空。"""

    return round(used / total * 100) if isinstance(used, (int, float)) and total else None


def _mean(values: list[Any]) -> float | None:
    found = [value for value in values if isinstance(value, (int, float))]
    return round(sum(found) / len(found), 1) if found else None


class Facts:
    """一次提问用到的数据；[refs] 是每个编号对应 App 里的什么，[charts] 是可以画成图的数字。"""

    def __init__(self) -> None:
        """从空的开始。"""

        self.sections: dict[str, list[dict[str, Any]]] = {}
        self.refs: dict[str, dict[str, str]] = {}
        self.charts: dict[str, dict[str, Any]] = {}
        self.failed: list[str] = []
        # 每个编号对应的地址，只在服务器上用。
        self.paths: dict[str, tuple[str, list[str]]] = {}

    def add(self, section: str, prefix: str, kind: str, service: dict[str, Any], target: str, name: str, values: dict[str, Any], path: list[str]) -> str:
        """加一项，返回它的编号；空的内容不写进去。[path] 是操作它时用的地址。"""

        key = self.number(prefix, kind, service, target, name, path)
        self.sections.setdefault(section, []).append({"编号": key, "名称": name, **{title: value for title, value in values.items() if value not in (None, "", [])}})
        return key

    def number(self, prefix: str, kind: str, service: dict[str, Any], target: str, name: str, path: list[str], sender: str = "") -> str:
        """给一项内容编号；同一项再次读到时用原来的编号。"""

        known = next((key for key, ref in self.refs.items() if (ref["type"], ref["service"], ref["id"]) == (kind, service["id"], target)), None)
        key = known or f"{prefix}{sum(one.startswith(prefix) and one[len(prefix):].isdigit() for one in self.refs) + 1}"
        self.refs[key] = {"type": kind, "service": service["id"], "serviceKind": service["kind"], "serviceName": service["name"], "id": target, "name": name, **({"from": sender} if sender else {})}
        self.paths[key] = (service["id"], path)
        return key

    def plot(self, metric: str, title: str, unit: str, key: str, value: float | None) -> None:
        """记下一个可以画图的数字。"""

        if value is not None:
            rows = self.charts.setdefault(metric, {"title": title, "unit": unit, "rows": []})["rows"]
            rows[:] = [row for row in rows if row["ref"] != key]
            rows.append({"ref": key, "name": self.refs[key]["name"], "value": value})

    def cleaned(self) -> dict[str, list[dict[str, Any]]]:
        """去掉密码和密钥以后要发出去的数据；取走以后就清空，编号接着往后排。"""

        def tidy(value: Any) -> Any:
            if isinstance(value, str):
                return mask(value)
            if isinstance(value, list):
                return [tidy(item) for item in value]
            return {mask(str(key)): tidy(item) for key, item in value.items()} if isinstance(value, dict) else value

        found, self.sections = self.sections, {}
        return {TITLES[name]: tidy(rows) for name, rows in found.items() if rows}


class FactReader:
    """从已添加的模块里读取数据，只读不改；一个模块连不上不影响其他的。"""

    def __init__(self, hub: HubService = hub_service, docker: DockerService = docker_service, links: LinkService = link_service, clock: Callable[[], float] = time.time) -> None:
        """初始化。"""

        self.hub = hub
        self.docker = docker
        self.links = links
        self.clock = clock
        self.sites = SiteStore(hub.repository.engine)
        self.history: dict[tuple[str, str], tuple[float, dict[str, Any]]] = {}

    def available(self) -> list[str]:
        """现在有内容可以查的几种。"""

        kinds = {service["kind"] for service in self.hub.repository.services() if service["enabled"]}
        return [name for name, needs in SEES.items() if not needs or kinds & set(needs)]

    def read(self, sees: set[str], zone: tzinfo, facts: Facts) -> None:
        """把要的几种内容读进 [facts]。"""

        facts.failed = []
        readers = {"komari": ("nodes", self._nodes), "renewlet": ("renew", self._renew), "npm": ("proxies", self._proxies), "sites": ("watched", self._sites), "docker": ("containers", self._containers),
                   "clawemail": ("mails", self._clawemail), "mailpit": ("mails", self._mailpit)}
        services = [service for service in self.hub.repository.services() if service["enabled"] and service["kind"] in readers and readers[service["kind"]][0] in sees]
        homes = self._homes(services)
        for service in services:
            try:
                readers[service["kind"]][1](facts, service, zone, homes)
            except Exception as exc:
                logger.info("AI 助手没有读到内容：service=%s error=%s", service["id"], exc)
                facts.failed.append(service["name"])
        if "nodes" in sees:
            self._outages(facts, zone)
        if "notices" in sees:
            for row in self.hub.repository.notices(MAX_NOTICES)[0]:
                at = parse_time(row["created_at"])
                facts.add("notices", "t", "notice", NORHAVEN, str(row["id"]), row["title"], {
                    "时间": self._date(at.timestamp() if at else None, zone), "来源": row["source_name"], "内容": row["body"][:200], "未读": "是" if row["read_at"] is None else None}, ["notices", str(row["id"])])

    @staticmethod
    def _date(at: float | None, zone: tzinfo, day: bool = False) -> str:
        if not at:
            return ""
        return datetime.fromtimestamp(at, zone).strftime("%Y-%m-%d" if day else "%m-%d %H:%M")

    def _homes(self, services: list[dict[str, Any]]) -> dict[str, str]:
        """站点、网址、容器所在机器和续费项目各属于哪个节点；没有节点时为空。"""

        if not any(service["kind"] in {"renewlet", "npm", "sites", "docker"} for service in services):
            return {}
        try:
            found = self.links.everything()
        except Exception as exc:
            logger.info("AI 助手没有读到关联：%s", exc)
            return {}
        names = {node["id"]: node["name"] for node in found["nodes"]}
        return {item["id"]: names[item["node"]] for item in found["objects"] if item["node"] in names}

    # ---------- 节点 ----------

    def _week(self, service_id: str, node_id: str) -> dict[str, Any]:
        """一个节点最近 7 天的平均值，半小时内不重复读。"""

        cached = self.history.get((service_id, node_id))
        if cached and self.clock() - cached[0] < HISTORY_SECONDS:
            return cached[1]
        try:
            found = self.hub.history(service_id, node_id, HISTORY_HOURS)
        except Exception as exc:
            logger.info("AI 助手没有读到历史：node=%s error=%s", node_id, exc)
            return {}
        cpu = [point["cpu"] for point in found["load"]]
        week = {"cpu": _mean(cpu), "cpuTop": max((value for value in cpu if value is not None), default=None), "ram": _mean([point["ram"] for point in found["load"]]),
                "pings": {item["name"]: {"平均": item["average"], "丢包%": item["loss"]} for item in found["pings"] if item["average"] is not None}}
        self.history[service_id, node_id] = (self.clock(), week)
        return week

    def _nodes(self, facts: Facts, service: dict[str, Any], zone: tzinfo, _homes: dict[str, str]) -> None:
        found = self.hub.watch(service)
        if found["state"] == "down":
            raise ValueError(found["error"])
        nodes = found["nodes"][:MAX_NODES]
        with ThreadPoolExecutor(max_workers=8) as executor:
            weeks = list(executor.map(lambda node: self._week(service["id"], node["id"]), nodes))
        for node, week in zip(nodes, weeks, strict=True):
            total, limit = node.get("ramTotal"), node.get("trafficLimit") or 0
            used = node.get("trafficUsed") or 0
            ram7 = percent(week.get("ram"), total)
            pings = week.get("pings") or {}
            key = facts.add("nodes", "n", "node", service, node["id"], node["name"], {
                "地区": node.get("region"), "状态": "在线" if node["online"] else "离线", "最后在线": "" if node["online"] else self._iso(node.get("lastSeen"), zone),
                "现在处理器%": node.get("cpu"), "现在内存%": percent(node.get("ram"), total), "硬盘%": percent(node.get("disk"), node.get("diskTotal")),
                "近7天处理器平均%": week.get("cpu"), "近7天处理器最高%": week.get("cpuTop"), "近7天内存平均%": ram7, "近7天延迟ms": pings or None,
                "本月流量GB": round(used / GB, 1), "流量上限GB": round(limit / GB) or None, "流量重置": self._iso(node.get("trafficResetAt"), zone, True), "到期": self._iso(node.get("expiredAt"), zone, True),
            }, ["nodes", node["id"]])
            facts.plot("cpu", "近 7 天处理器平均占用", "%", key, week.get("cpu"))
            facts.plot("ram", "近 7 天内存平均占用", "%", key, ram7)
            facts.plot("disk", "硬盘占用", "%", key, percent(node.get("disk"), node.get("diskTotal")))
            facts.plot("traffic", "本月流量", " GB", key, round(used / GB, 1))
            facts.plot("latency", "近 7 天平均延迟", " ms", key, _mean([item["平均"] for item in pings.values()]))

    def _iso(self, value: Any, zone: tzinfo, day: bool = False) -> str:
        found = parse_time(value) if value else None
        return self._date(found.timestamp(), zone, day) if found else ""

    def _outages(self, facts: Facts, zone: tzinfo) -> None:
        rows = self.sites.all("SELECT * FROM incidents WHERE started > :at ORDER BY started DESC LIMIT 50", at=int(self.clock()) - BREAK_DAYS * 86400)
        shown = []
        for row in rows:
            affected = self.sites.all("SELECT name FROM incident_items WHERE incident_id = :id", id=row["id"])
            shown.append({"节点": row["name"], "开始": self._date(row["started"], zone), "恢复": self._date(row["ended"], zone) or "还没恢复", "分钟": self._minutes(row), "影响": [item["name"] for item in affected]})
        facts.sections["outages"] = shown

    def _minutes(self, row: dict[str, Any]) -> int:
        return max(1, round(((row["ended"] or int(self.clock())) - row["started"]) / 60))

    # ---------- 续费 ----------

    def _renew(self, facts: Facts, service: dict[str, Any], _zone: tzinfo, homes: dict[str, str]) -> None:
        home = self.hub.outside(service).home()
        today = date.fromisoformat(home["today"])
        this_month, next_month = f"{today:%Y-%m}", f"{today.replace(day=1) + timedelta(days=32):%Y-%m}"
        # 直接把哪个月要付列好，不让模型自己从日期里挑。
        late: list[str] = []
        months: dict[str, list[str]] = {this_month: [], next_month: []}
        total, missing = 0.0, False
        for item in home["subscriptions"][:MAX_ROWS]:
            state, due = item["effective"], None if item["buyout"] else parse_day(item.get("nextBillingDate"))
            running = state in {"active", "trial"}
            price, currency = float(item.get("price") or 0), str(item.get("currency") or "")
            rate = item["worth"] / price if item["worth"] is not None and price else None
            month = round(item["monthly"] * rate, 2) if rate is not None else 0.0 if not price else None
            if running:
                total, missing = total + (month or 0), missing or month is None
            left = (due - today).days if due and (running or state == "expired") else None
            key = facts.add("renew", "r", "renew", service, str(item.get("id")), str(item.get("name") or ""), {
                "价格": f"{price:g} {currency}", "平均每月": f"{item['monthly']:g} {currency}" if item["monthly"] else None, "状态": RENEW_STATES.get(state, state), "到期日": "买断，不会到期" if item["buyout"] else due and due.isoformat(),
                "还剩几天": left if left is not None and left >= 0 else None, "过期几天": -left if left is not None and left < 0 else None,
                "续费方式": None if item["buyout"] else "自动续费" if item.get("autoRenew") else "手动续费", "所在节点": homes.get(f"{service['id']}/{item.get('id')}"),
            }, ["subscriptions", str(item.get("id"))])
            if running:
                facts.plot("cost", "平均每月花费", f" {home['currency']}", key, month or None)
            name = f"{key} {item.get('name') or ''}"
            if state == "expired":
                late.append(f"{name}，{due} 到期" if due else name)
            elif running and due:
                for day in sorted({due.isoformat(), *item["dates"]}):
                    if day[:7] in months:
                        months[day[:7]].append(f"{name}，{day}")
        facts.sections.setdefault("due", []).append({
            "模块": service["name"], "今天": home["today"], "过期还没续": late or "没有", f"本月（{this_month}）从今天起要付": months[this_month] or "没有", f"下个月（{next_month}）要付": months[next_month] or "没有"})
        facts.sections.setdefault("monthly", []).append({"合计": f"{total:.2f} {home['currency']}", "说明": "只算使用中的；" + ("有的货币没有汇率，没算进去" if missing else "按现在的汇率")})

    # ---------- 站点、网址和容器 ----------

    def _proxies(self, facts: Facts, service: dict[str, Any], _zone: tzinfo, homes: dict[str, str]) -> None:
        client = self.hub.outside(service)
        for item in client.linkables(stopped=True)[:MAX_ROWS]:
            facts.add("proxies", "p", "proxy", service, item["target"], item["name"], {"域名": item["domains"][1:], "证书": item["note"], "转发到": f"{item['host']}:{item['port']}", "状态": item["value"], "所在节点": homes.get(f"{service['id']}/{item['target']}")},
                      ["nginx", *item["target"].split("/")])

    def _sites(self, facts: Facts, service: dict[str, Any], zone: tzinfo, homes: dict[str, str]) -> None:
        now = int(self.clock())
        for site in self.sites.sites(service["id"])[:MAX_ROWS]:
            hours = self.sites.all("SELECT SUM(good) AS good, SUM(bad) AS bad FROM site_hours WHERE site_id = :id AND hour >= :hour", id=site["id"], hour=now // 3600 - HISTORY_HOURS)[0]
            checks = (hours["good"] or 0) + (hours["bad"] or 0)
            key = facts.add("watched", "s", "site", service, str(site["id"]), site["name"], {
                "网址": site["url"], "状态": "已暂停监测" if not site["enabled"] else {"down": "打不开", "up": "正常"}.get(site["state"], "还没检查"), "原因": site["error"], "响应ms": site["last_ms"],
                "近7天可用%": round((hours["good"] or 0) / checks * 100, 2) if checks else None, "证书到期": self._date(site["cert_until"], zone, True), "所在节点": homes.get(f"{service['id']}/{site['id']}"),
            }, ["sites", str(site["id"])])
            for row in self.sites.all("SELECT * FROM site_breaks WHERE site_id = :id AND started > :at ORDER BY started DESC LIMIT 20", id=site["id"], at=now - BREAK_DAYS * 86400):
                facts.sections.setdefault("breaks", []).append(
                    {"网址": key, "名称": site["name"], "开始": self._date(row["started"], zone), "恢复": self._date(row["ended"], zone) or "还没恢复", "分钟": self._minutes(row), "原因": row["error"]})

    def _containers(self, facts: Facts, service: dict[str, Any], _zone: tzinfo, homes: dict[str, str]) -> None:
        states = {"running": "运行中", "exited": "停了", "dead": "停了", "created": "没有启动", "paused": "暂停", "restarting": "正在重启"}
        for host in self.docker.store.hosts(service["id"]):
            for row in self.docker.store.containers(host["id"])[:MAX_ROWS]:
                body = row["body"]
                facts.add("containers", "c", "container", service, f"{host['id']}/{row['name']}", row["name"], {
                    "机器": host["name"], "状态": "机器没有连上" if host["down"] else states.get(body.get("state"), body.get("state")), "问题": row["note"] if row["trouble"] else None,
                    "镜像": body.get("image"), "有新镜像": "是" if body.get("update") is True else None, "所在节点": homes.get(f"{service['id']}/{host['id']}"),
                }, ["hosts", host["id"], "containers", row["name"]])

    # ---------- 邮件 ----------

    def _clawemail(self, facts: Facts, service: dict[str, Any], zone: tzinfo, _homes: dict[str, str]) -> None:
        # 只读列表，打开一封会把它标成已读。
        client = self.hub.outside(service)
        found = client.send(client.rule("GET", ["mails"]), ["mails"], {"limit": str(MAX_MAILS)}, None)
        for mail in (found.get("items") or [])[:MAX_MAILS]:
            key = facts.add("mails", "e", "mail", service, str(mail.get("id") or ""), str(mail.get("subject") or "没有主题"), {
                "时间": str(mail.get("received_at") or mail.get("created_at") or "")[:16], "发件人": mail.get("source"), "收件邮箱": mail.get("mailbox_email") or mail.get("address"), "模块": service["name"],
                "未读": None if mail.get("read_at") else "是", "开头": " ".join(str(mail.get("text") or "").split())[:300]}, ["mails", str(mail.get("id") or "")])
            facts.refs[key]["from"] = str(mail.get("source") or "")

    def _mailpit(self, facts: Facts, service: dict[str, Any], zone: tzinfo, _homes: dict[str, str]) -> None:
        for mail in self.hub.outside(service).messages({})["items"][:MAX_MAILS]:
            sender = mail["from"].get("name") or mail["from"].get("address") if isinstance(mail["from"], dict) else mail["from"]
            key = facts.add("mails", "e", "mail", service, str(mail["id"]), mail["subject"] or "没有主题", {
                "时间": self._iso(mail["at"], zone), "发件人": sender, "模块": service["name"], "未读": "是" if mail["unread"] else None, "开头": mail["preview"][:300]}, ["message", str(mail["id"])])
            facts.refs[key]["from"] = str(sender or "")
