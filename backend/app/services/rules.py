"""自动处理：如果……就……。

每分钟判断一次。条件从不满足变成满足时只触发一次；所有操作都走 HubService.send，和手动操作用同一套检查和记录。
脚本自己要求确认的，停在确认那一步等用户按，这里从不替用户确认。
"""

import asyncio
import json
import logging
import re
import secrets
import threading
import time
from collections.abc import Callable
from datetime import datetime
from typing import Any

from sqlalchemy import text

from app.db.settings_repository import SettingsRepository
from app.services.alerts import MARGIN, METRICS, SLACK_SECONDS, duration_text, measure
from app.services.bot_menu import BotMenuError, BotMenus, bot_menus
from app.services.clock import local_zone
from app.services.docker import DockerService, docker_service
from app.services.hub import HubService, hub_service
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.outside import LoginRequired, ServiceError
from app.services.sites import SiteStore


logger = logging.getLogger(__name__)
QUIET_KEY = "rules.quiet"
QUIET = {"on": False, "from": "23:00", "to": "07:00"}
MAX_RULES = 50
MAX_PARTS = 6
# 等用户点“执行”的时间，过了就作废。
ASK_SECONDS = 24 * 3600
KEEP_RUNS = 30 * 86400
SHOWN_RUNS = 30
# 证书和续费变化慢，隔一会儿再读。
SLOW_SECONDS = 600
RENEW_SECONDS = 600
# 到点时服务器没开，这么久以内还会补上。
LATE_MINUTES = 15
SCRIPT_SECONDS = 30
POLL_SECONDS = 1.0
MODES, FAILS, LEVELS = {"ask", "auto"}, {"stop", "go"}, {"ring", "silent"}
CLOCK = re.compile(r"([01]\d|2[0-3]):[0-5]\d")
CONTAINER_STATES = {"stopped": "停了", "trouble": "出了问题", "update": "有新镜像"}
CONTAINER_ACTIONS = {"start": "启动", "restart": "重启", "update": "更新"}
# 脚本里这样的按钮要用户自己按。
CONFIRM = re.compile(r"确认|确定|是的|\bconfirm|\byes\b", re.I)
# 按下以后出现这样的新按钮，说明脚本在等确认。
WAITING = re.compile(r"确认|确定|是的|继续|执行|^\W*是\W*$|\bconfirm|\byes\b", re.I)
DANGER = re.compile(r"删除|清空|卸载|重装|格式化|\bdelete\b|\bremove\b|\bwipe\b", re.I)
OPEN_STATES = ("asking", "queued", "running")


class _Stopping(Exception):
    """服务器正在关闭，这次运行留到启动后继续。"""


class _Waiting(Exception):
    """脚本停在确认那一步。"""


def _text(value: Any, limit: int = 200) -> str:
    return str(value or "").strip()[:limit]


def _number(value: Any, low: int, high: int, label: str) -> int:
    try:
        found = int(value or 0)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"{label}不正确") from exc
    if not low <= found <= high:
        raise ValueError(f"{label}不正确")
    return found


def _clock(value: Any) -> str:
    if not CLOCK.fullmatch(str(value or "")):
        raise ValueError("时间不正确")
    return str(value)


def tidy_condition(raw: Any, extra: bool = False) -> dict[str, Any]:
    """检查一个条件，只留下认识的内容；[extra] 表示这是“并且”里的。"""

    if not isinstance(raw, dict):
        raise ValueError("没有这种条件")
    kind = raw.get("type")
    if kind == "time" and not extra:
        return {"type": "time", "at": _clock(raw.get("at"))}
    if kind == "hours" and extra:
        return {"type": "hours", "from": _clock(raw.get("from")), "to": _clock(raw.get("to"))}
    base = {"type": kind, "service": _text(raw.get("service"), 40), "id": _text(raw.get("id")), "name": _text(raw.get("name"))}
    if kind == "reset" and extra:
        # id 为空表示触发的那个节点。
        return {**base, "days": _number(raw.get("days"), 1, 31, "天数")}
    if kind not in {"node", "container", "site", "cert", "renew"}:
        raise ValueError("没有这种条件")
    if not base["service"] or (not base["id"] and extra):
        raise ValueError("请先选好条件")
    if kind in {"cert", "renew"}:
        return {**base, "days": _number(raw.get("days"), 0, 90, "天数")}
    seconds = {} if extra else {"seconds": _number(raw.get("seconds"), 0, 86400, "时间")}
    if kind == "node":
        metric = raw.get("metric")
        if metric not in METRICS:
            raise ValueError("没有这种条件")
        return {**base, "metric": metric, "limit": 0 if metric == "offline" else _number(raw.get("limit"), 10, 100, "百分比"), **seconds}
    if kind == "container":
        if raw.get("state") not in CONTAINER_STATES:
            raise ValueError("没有这种条件")
        return {**base, "state": raw["state"], **seconds}
    return {**base, **seconds}


def tidy_action(raw: Any, when: dict[str, Any]) -> dict[str, Any]:
    """检查要做的一件事；没有列出的操作一律拒绝，包括删除类的。"""

    if not isinstance(raw, dict):
        raise ValueError("不能自动做这件事")
    kind = raw.get("type")
    if kind == "notify":
        level = raw.get("level") or "ring"
        if level not in LEVELS:
            raise ValueError("没有这种提醒方式")
        return {"type": "notify", "level": level}
    if kind == "script":
        source, command = _text(raw.get("id"), 40), _text(raw.get("command"), 100) or "/start"
        steps = [{"text": _text(step.get("text"), 100), "data": _text(step.get("data"), 200)} for step in raw.get("steps") or [] if isinstance(step, dict)][:10]
        if not source or not command.startswith("/"):
            raise ValueError("请先选好脚本")
        for step in steps:
            if CONFIRM.search(step["text"]):
                raise ValueError(f"“{step['text']}”要你自己按，不能自动执行")
            if DANGER.search(step["text"]):
                raise ValueError(f"“{step['text']}”像是删除类的操作，不能自动执行")
        return {"type": "script", "id": source, "name": _text(raw.get("name")), "command": command, "steps": steps}
    if kind not in {"container", "cert"}:
        raise ValueError("不能自动做这件事")
    found = {"type": kind, "service": _text(raw.get("service"), 40), "id": _text(raw.get("id")), "name": _text(raw.get("name"))}
    if not found["id"]:
        # 不指定时就是触发的那个。
        if when["type"] != kind:
            raise ValueError("请选择要处理哪一个")
        found |= {"service": when["service"], "name": ""}
    elif not found["service"]:
        raise ValueError("请选择要处理哪一个")
    if kind == "container":
        if raw.get("action") not in CONTAINER_ACTIONS:
            raise ValueError("不能自动做这件事")
        found["action"] = raw["action"]
    return found


def tidy(body: dict[str, Any]) -> dict[str, Any]:
    """检查提交的规则。"""

    when = tidy_condition(body.get("when"))
    also = [tidy_condition(item, extra=True) for item in body.get("also") or []]
    then = [tidy_action(item, when) for item in body.get("then") or []]
    if not then:
        raise ValueError("请选择要做什么")
    if len(also) > MAX_PARTS or len(then) > MAX_PARTS:
        raise ValueError(f"最多加 {MAX_PARTS} 个")
    for item in also:
        if item["type"] == "reset" and not item["id"] and when["type"] != "node":
            raise ValueError("请选择哪个节点")
    mode, fail = body.get("mode") or "ask", body.get("fail") or "stop"
    if mode not in MODES or fail not in FAILS:
        raise ValueError("执行方式不正确")
    name = _text(body.get("name"), 40) or when_text(when)[:40]
    return {"name": name, "when": when, "also": also, "then": then, "mode": mode, "fail": fail, "limit": _number(body.get("limit") or 1, 1, 50, "次数")}


def when_text(item: dict[str, Any]) -> str:
    """把条件写成一句话。"""

    kind, name = item["type"], item.get("name") or ""
    lasted = f" {duration_text(item['seconds'])}" if item.get("seconds") else ""
    if kind == "time":
        return f"每天 {item['at']}"
    if kind == "hours":
        return f"{item['from']} 到 {item['to']}"
    if kind == "reset":
        return f"离流量重置还有 {item['days']} 天以上"
    if kind == "node":
        who = name or "任何节点"
        return f"{who} 离线{lasted}" if item["metric"] == "offline" else f"{who} 的{METRICS[item['metric']][0]}到 {item['limit']}%{'，持续' + lasted if lasted else ''}"
    if kind == "container":
        return f"{name or '任何容器'} {CONTAINER_STATES[item['state']]}{lasted}"
    if kind == "site":
        return f"{name or '任何网址'} 打不开{lasted}"
    return f"{name or '任何证书'} 的证书剩 {item['days']} 天" if kind == "cert" else f"{name or '任何项目'} 剩 {item['days']} 天到期"


def then_text(item: dict[str, Any], target: str = "") -> str:
    """把要做的事写成一句话；[target] 是触发的那个。"""

    if item["type"] == "notify":
        return "通知我"
    if item["type"] == "script":
        return f"运行“{item['steps'][-1]['text'] if item['steps'] else item['command']}”"
    name = item["name"] or target
    return f"续期{f' {name} 的' if name else ''}证书" if item["type"] == "cert" else f"{CONTAINER_ACTIONS[item['action']]} {name or '这个容器'}"


class Facts:
    """一次判断里读到的内容，同一个模块只读一遍；没有读到时为 None，不当作条件不满足。"""

    def __init__(self, service: "RuleService") -> None:
        """准备读取。"""

        self.owner = service
        self.read: dict[tuple[str, str], list[dict[str, Any]] | None] = {}

    def rows(self, kind: str, service_id: str) -> list[dict[str, Any]] | None:
        """这个模块里的节点、容器、网址、证书或续费项目。"""

        key = (kind, service_id)
        if key not in self.read:
            self.read[key] = self.owner.load(kind, service_id)
        return self.read[key]


class RuleService:
    """保存规则、判断条件并执行。"""

    KINDS = {"node": "komari", "container": "docker", "site": "sites", "cert": "npm", "renew": "renewlet"}

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service, docker: DockerService = docker_service,
                 menus: BotMenus = bot_menus, clock: Callable[[], float] = time.time) -> None:
        """初始化自动处理。"""

        self.hub = hub
        self.notices = notices
        self.docker = docker
        self.menus = menus
        self.clock = clock
        self.engine = hub.repository.engine
        self.settings = SettingsRepository(self.engine)
        self.sites = SiteStore(self.engine)
        # 脚本菜单只在事件循环里使用。
        self.loop: asyncio.AbstractEventLoop | None = None
        self.stop_event = threading.Event()
        self.lock = threading.RLock()
        # 正在执行的规则；同一条规则触发几次时一个一个来。
        self.busy: set[str] = set()
        self.slow: dict[tuple[str, str], tuple[float, list[dict[str, Any]]]] = {}
        self.cleaned = 0.0

    def start(self, loop: asyncio.AbstractEventLoop | None = None) -> None:
        """开始执行；上次没做完的接着做。"""

        self.loop = loop
        self.stop_event.clear()
        for row in self._all("SELECT DISTINCT rule_id FROM rule_runs WHERE state IN ('queued', 'running')"):
            self._kick(row["rule_id"])

    def shutdown(self) -> None:
        """停止执行，没做完的留到下次。"""

        self.stop_event.set()

    def _all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def _run(self, statement: str, **values: Any) -> int:
        with self.engine.begin() as connection:
            return connection.execute(text(statement), values).rowcount

    def _now(self) -> datetime:
        return datetime.fromtimestamp(self.clock(), local_zone(self.settings))

    # ---------- 夜里不响 ----------

    def quiet(self) -> dict[str, Any]:
        """夜里不响的设置。"""

        return {**QUIET, **(self.settings.load(QUIET_KEY) or {})}

    def save_quiet(self, on: bool, start: str, end: str) -> dict[str, Any]:
        """修改夜里不响。"""

        if _clock(start) == _clock(end):
            raise ValueError("开始和结束不能相同")
        self.settings.store(QUIET_KEY, {"on": on, "from": start, "to": end})
        return self.quiet()

    def is_quiet(self) -> bool:
        """现在是不是只有离线才响。"""

        found = self.quiet()
        return bool(found["on"]) and self._between(found["from"], found["to"])

    def _between(self, start: str, end: str) -> bool:
        now = f"{self._now():%H:%M}"
        return start <= now < end if start < end else now >= start or now < end

    # ---------- 规则 ----------

    def rules(self) -> list[dict[str, Any]]:
        """全部规则，先添加的在前。"""

        return [{**row, "body": json.loads(row["body"])} for row in self._all("SELECT * FROM rules ORDER BY created_at, rowid")]

    def rule(self, rule_id: str) -> dict[str, Any]:
        """读取一条规则。"""

        found = next((rule for rule in self.rules() if rule["id"] == rule_id), None)
        if not found:
            raise LookupError("这条规则已被删除")
        return found

    def describe(self) -> dict[str, Any]:
        """规则、最近的运行和夜里不响。"""

        rules = self.rules()
        ready = {service["id"] for service in self.hub.repository.services() if service["enabled"]}
        scripts = {source["id"] for source in self.hub.repository.sources() if source["kind"] == "script"}
        runs = self._all("SELECT * FROM rule_runs ORDER BY created_at DESC, rowid DESC LIMIT :limit", limit=SHOWN_RUNS)
        # 等你确认的再久也要看得到。
        shown = {run["id"] for run in runs}
        runs += [run for run in self._all("SELECT * FROM rule_runs WHERE state IN ('asking', 'confirm') ORDER BY created_at DESC") if run["id"] not in shown]
        return {"items": [self._public(rule, ready, scripts) for rule in rules], "runs": [self.public_run(run) for run in runs], "quiet": self.quiet()}

    def _public(self, rule: dict[str, Any], ready: set[str], scripts: set[str]) -> dict[str, Any]:
        body = rule["body"]
        used = [item for item in (body["when"], *body["also"], *body["then"]) if item["type"] != "notify"]
        lost = any(item["id"] not in scripts if item["type"] == "script" else item.get("service") and item["service"] not in ready for item in used)
        return {
            **body, "id": rule["id"], "on": bool(rule["enabled"]), "note": rule["note"], "lost": lost, "today": self._today(rule["id"]),
            "summary": "，".join([when_text(body["when"]), *(then_text(item) for item in body["then"])]),
        }

    def save(self, rule_id: str | None, body: dict[str, Any]) -> dict[str, Any]:
        """新建或修改规则。"""

        found = tidy(body)
        with self.lock:
            old = self.rule(rule_id) if rule_id else None
            if not old and len(self.rules()) >= MAX_RULES:
                raise ValueError(f"最多 {MAX_RULES} 条")
            # 只改名称或执行方式时，已经触发过的不再触发一次。
            same = old and all(old["body"][key] == found[key] for key in ("when", "also"))
            state = old["state"] if old and same else self._fresh(found)
            rule_id = rule_id or uuid_text()
            values = {"id": rule_id, "body": json.dumps(found, ensure_ascii=False), "state": state}
            if old:
                self._run("UPDATE rules SET body = :body, state = :state, note = '' WHERE id = :id", **values)
            else:
                self._run("INSERT INTO rules (id, body, enabled, state, created_at) VALUES (:id, :body, :on, :state, :now)",
                          **values, on=int(bool(body.get("on", True))), now=int(self.clock()))
        return next(item for item in self.describe()["items"] if item["id"] == rule_id)

    def _fresh(self, body: dict[str, Any]) -> str:
        """新规则从头判断；今天的时间已经过了，就从明天开始。"""

        if body["when"]["type"] != "time":
            return "{}"
        return json.dumps({self._now().date().isoformat(): {"since": int(self.clock()), "fired": True}}) if f"{self._now():%H:%M}" >= body["when"]["at"] else "{}"

    def turn(self, rule_id: str, on: bool) -> None:
        """打开或停用规则；停用时，排着还没做的也取消。"""

        with self.lock:
            rule = self.rule(rule_id)
            self._run("UPDATE rules SET enabled = :on, note = '', state = :state WHERE id = :id", on=int(on), state=self._fresh(rule["body"]), id=rule_id)
            if not on:
                self._run("UPDATE rule_runs SET state = 'skipped', updated_at = :now WHERE rule_id = :id AND state IN ('asking', 'queued')", id=rule_id, now=int(self.clock()))

    def delete(self, rule_id: str) -> None:
        """删除规则，运行记录留着。"""

        with self.lock:
            self._run("UPDATE rule_runs SET state = 'skipped', updated_at = :now WHERE rule_id = :id AND state IN ('asking', 'queued')", id=rule_id, now=int(self.clock()))
            self._run("DELETE FROM rules WHERE id = :id", id=rule_id)

    # ---------- 读取 ----------

    def _service(self, service_id: str, kind: str = "") -> dict[str, Any] | None:
        found = self.hub.repository.service(service_id)
        return found if found and found["enabled"] and (not kind or found["kind"] == kind) else None

    def load(self, kind: str, service_id: str) -> list[dict[str, Any]] | None:
        """读取一个模块的内容；连不上时返回 None。每一项带 id、name，读不到状态的 unknown 为真。"""

        service = self._service(service_id, self.KINDS[kind])
        if not service:
            return None
        try:
            if kind == "node":
                found = self.hub.watch(service)
                # 登录失效时看到的可能不全。
                return found["nodes"] if found["state"] == "ok" else None
            if kind == "container":
                return self._containers(service_id)
            if kind == "site":
                return [
                    {"id": str(site["id"]), "name": site["name"], "unknown": not site["state"], "down": site["state"] == "down", "since": site["since"], "error": site["error"]}
                    for site in self.sites.sites(service_id) if site["enabled"]
                ]
            cached = self.slow.get((kind, service_id))
            if cached and self.clock() - cached[0] < SLOW_SECONDS:
                return cached[1]
            client = self.hub.outside(service)
            rows = client.certificates() if kind == "cert" else client.upcoming()
            self.slow[kind, service_id] = (self.clock(), rows)
            return rows
        except (LoginRequired, ServiceError, LookupError, ValueError) as exc:
            logger.info("自动处理没有读到内容：service=%s error=%s", service_id, exc)
        except Exception as exc:
            logger.exception("自动处理读取内容出错：service=%s error=%s", service_id, exc)
        return None

    def _containers(self, service_id: str) -> list[dict[str, Any]]:
        found = []
        for host in self.docker.store.hosts(service_id):
            for row in self.docker.store.containers(host["id"]):
                body = row["body"]
                found.append({
                    "id": f"{host['id']}/{row['name']}", "name": row["name"], "host": host["name"], "unknown": bool(host["down"]), "own": bool(body.get("role")),
                    "stopped": body.get("state") in {"exited", "dead", "created"} and not self._stopped_by_user(host["id"], row["name"]),
                    "trouble": bool(row["trouble"]), "update": body.get("update") is True, "error": row["note"], "allow": host["allow"].split(","),
                })
        return found

    def _stopped_by_user(self, host_id: str, name: str) -> bool:
        """在 App 里点过停止的，不算自己停了。"""

        rows = self.docker.store.all("SELECT action FROM docker_tasks WHERE host_id = :host AND container = :name AND action IN ('start', 'stop', 'restart', 'update') AND state = 'done' "
                                     "ORDER BY created_at DESC, rowid DESC LIMIT 1", host=host_id, name=name)
        return bool(rows) and rows[0]["action"] == "stop"

    def choices(self) -> dict[str, Any]:
        """新建规则时可以选的内容，只包含添加了的模块。"""

        facts, found = Facts(self), {f"{kind}s": [] for kind in self.KINDS}
        kinds = {value: key for key, value in self.KINDS.items()}
        failed = []
        for service in self.hub.repository.services():
            kind = kinds.get(service["kind"])
            if not kind or not service["enabled"]:
                continue
            rows = facts.rows(kind, service["id"])
            if rows is None:
                failed.append(service["name"])
                continue
            for row in rows:
                item = {"service": service["id"], "serviceName": service["name"], "id": row["id"], "name": row["name"], "note": self._now_text(kind, row)}
                if kind == "container":
                    item["allow"] = [name for name in row["allow"] if name]
                found[f"{kind}s"].append(item)
        found["scripts"] = [
            {"service": "", "serviceName": "", "id": source["id"], "name": source["name"], "note": "" if self.menus.online(source["id"]) else "没有连上"}
            for source in self.hub.repository.sources() if source["kind"] == "script" and source["menu"] and source["enabled"]
        ]
        return {**found, "failed": failed}

    @staticmethod
    def _now_text(kind: str, row: dict[str, Any]) -> str:
        if kind == "node":
            return "在线" if row["online"] else "离线"
        if kind == "container":
            return row["host"]
        if kind == "site":
            return "打不开" if row["down"] else ""
        return "" if row["days"] is None else f"还有 {row['days']} 天" if row["days"] >= 0 else f"过期 {-row['days']} 天"

    # ---------- 判断 ----------

    def look(self, item: dict[str, Any], facts: Facts, held: frozenset[str] = frozenset()) -> tuple[dict[str, dict[str, Any]], set[str] | None, str]:
        """返回满足条件的、这次没有读到的（None 为全部没读到）和现在的情况；[held] 是之前就满足的，降够了才算不满足。"""

        kind = item["type"]
        if kind == "time":
            now = self._now()
            at = now.replace(hour=int(item["at"][:2]), minute=int(item["at"][3:]), second=0, microsecond=0)
            reached = 0 <= (now - at).total_seconds() < LATE_MINUTES * 60
            return ({now.date().isoformat(): {"id": "", "service": "", "name": "", "note": f"到了 {item['at']}"}} if reached else {}), set(), f"现在 {now:%H:%M}"
        rows = facts.rows(kind, item["service"])
        if rows is None:
            return {}, None, "没有读到"
        if item["id"]:
            rows = [row for row in rows if row["id"] == item["id"]]
            if not rows:
                return {}, set(), "没有找到，可能已经删除"
        elif kind == "container":
            # 更新自己会断开，要的话单独选。
            rows = [row for row in rows if not row["own"]]
        found, unknown, notes = {}, set(), []
        for row in rows:
            met, note = self._met(item, row, row["id"] in held)
            notes.append(note)
            if met is None:
                unknown.add(row["id"])
            elif met:
                found[row["id"]] = {"id": row["id"], "service": item["service"], "name": row["name"], "note": note, "since": row.get("since") if kind == "site" else None}
        return found, unknown, notes[0] if item["id"] else f"{len(found)} 个满足"

    @staticmethod
    def _met(item: dict[str, Any], row: dict[str, Any], held: bool) -> tuple[bool | None, str]:
        kind, name = item["type"], row["name"]
        if kind == "node":
            value, label = measure(row, item["metric"]), METRICS[item["metric"]][0]
            if item["metric"] == "offline":
                return not row["online"], f"{name} {'在线' if row['online'] else '离线'}"
            if value is None:
                return None if not row["online"] else False, f"{name} 没有读到{label}"
            return value >= item["limit"] - (MARGIN if held else 0), f"{name} 的{label} {int(value)}%"
        if row.get("unknown"):
            return None, f"{name} 没有读到"
        if kind == "container":
            met = row[item["state"]]
            return met, f"{name} {CONTAINER_STATES[item['state']]}" if met else f"{name} {'正常' if item['state'] != 'update' else '没有新镜像'}"
        if kind == "site":
            return row["down"], f"{name} {'打不开' if row['down'] else '能打开'}"
        if row["days"] is None:
            return False, f"{name} 没有到期日"
        left = f"还有 {row['days']} 天到期" if row["days"] >= 0 else f"已过期 {-row['days']} 天"
        return row["days"] <= item["days"], f"{name} 的证书{left}" if kind == "cert" else f"{name} {left}"

    def _also(self, item: dict[str, Any], target: dict[str, Any], facts: Facts) -> tuple[bool | None, str]:
        """“并且”里的一个条件现在满不满足；None 为没有读到。"""

        if item["type"] == "hours":
            return self._between(item["from"], item["to"]), f"现在 {self._now():%H:%M}"
        if item["type"] == "reset":
            node_id, service_id = (item["id"], item["service"]) if item["id"] else (target["id"], target["service"])
            rows = facts.rows("node", service_id)
            node = next((row for row in rows or [] if row["id"] == node_id), None)
            if not node:
                return (None, "没有读到") if rows is None else (False, "没有找到这个节点")
            try:
                left = (datetime.fromisoformat(str(node.get("trafficResetAt"))).timestamp() - self.clock()) / 86400
            except ValueError:
                return False, f"{node['name']} 没有重置时间"
            return left >= item["days"], f"离重置还有 {max(0, int(left))} 天"
        found, unknown, note = self.look(item, facts)
        return (None if unknown is None or item["id"] in unknown else bool(found)), note

    def check(self) -> None:
        """判断一遍全部规则。"""

        facts = Facts(self)
        for rule in self.rules():
            if self.stop_event.is_set():
                return
            if not rule["enabled"]:
                continue
            try:
                self._judge(rule, facts)
            except Exception as exc:
                logger.exception("判断规则出错：rule=%s error=%s", rule["id"], exc)
        now = int(self.clock())
        self._run("UPDATE rule_runs SET state = 'expired', updated_at = :now WHERE state IN ('asking', 'confirm') AND created_at < :at", now=now, at=now - ASK_SECONDS)
        if now - self.cleaned > 86400:
            self.cleaned = now
            self._run("DELETE FROM rule_runs WHERE created_at < :at", at=now - KEEP_RUNS)

    def _judge(self, rule: dict[str, Any], facts: Facts) -> None:
        body, now = rule["body"], int(self.clock())
        # 恢复备份后没有进度，先记下现在的，之后变化了才触发。
        first = not rule["state"]
        before = json.loads(rule["state"] or "{}")
        found, unknown, _ = self.look(body["when"], facts, frozenset(before))
        if unknown is None:
            return
        after = {key: value for key, value in before.items() if key in unknown}
        started = []
        for key, target in found.items():
            old = before.get(key) or {"since": min(now, target.get("since") or now), "fired": False}
            after[key] = old
            met: bool | None = now - old["since"] >= body["when"].get("seconds", 0) - (SLACK_SECONDS if body["when"].get("seconds") else 0)
            for item in body["also"] if met else []:
                one = self._also(item, target, facts)[0]
                met = False if one is False or met is False else None if one is None else met
            if met is None:
                continue
            fired = old["fired"]
            if not met:
                fired = False
            elif not fired:
                fired = first or self._waiting(rule["id"], key) or None
                if fired is None:
                    started.append((key, target))
                    fired = True
            after[key] = {**old, "fired": fired}
        with self.lock:
            # 判断期间可能刚改过或停用。
            fresh = self._all("SELECT * FROM rules WHERE id = :id AND enabled = 1 AND body = :body AND state = :state",
                              id=rule["id"], body=json.dumps(body, ensure_ascii=False), state=rule["state"])
            if not fresh:
                return
            left = body["limit"] - self._today(rule["id"])
            for index, (key, target) in enumerate(started):
                if index < left:
                    self._begin(rule, key, target)
                else:
                    # 今天的次数用完了，明天还满足再说。
                    after[key] = {**after[key], "fired": False}
            state = json.dumps(after, ensure_ascii=False)
            if state != rule["state"]:
                self._run("UPDATE rules SET state = :state WHERE id = :id", state=state, id=rule["id"])
            if body["when"]["type"] != "time":
                for run in self._all("SELECT id, object FROM rule_runs WHERE rule_id = :id AND state = 'asking'", id=rule["id"]):
                    if run["object"] not in after:
                        # 已经恢复了，不用再处理。
                        self._run("UPDATE rule_runs SET state = 'gone', updated_at = :now WHERE id = :id AND state = 'asking'", now=now, id=run["id"])

    def _waiting(self, rule_id: str, key: str) -> bool:
        return bool(self._all("SELECT 1 FROM rule_runs WHERE rule_id = :id AND object = :key AND state IN ('asking', 'queued', 'running') LIMIT 1", id=rule_id, key=key))

    def _today(self, rule_id: str) -> int:
        midnight = int(self._now().replace(hour=0, minute=0, second=0, microsecond=0).timestamp())
        return self._all("SELECT COUNT(*) AS total FROM rule_runs WHERE rule_id = :id AND created_at >= :at", id=rule_id, at=midnight)[0]["total"]

    def attempt(self, body: dict[str, Any]) -> dict[str, Any]:
        """试运行：只说现在会不会触发、会做什么，不执行。"""

        rule, facts = tidy(body), Facts(self)
        found, unknown, note = self.look(rule["when"], facts)
        checks = [{"text": when_text(rule["when"]), "met": None if unknown is None or (rule["when"]["id"] in unknown if rule["when"].get("id") else False) else bool(found), "note": note}]
        target = next(iter(found.values()), {"id": rule["when"].get("id", ""), "service": rule["when"].get("service", ""), "name": rule["when"].get("name", "")})
        for item in rule["also"]:
            met, note = self._also(item, target, facts)
            checks.append({"text": when_text(item), "met": met, "note": note})
        names = [one["name"] for one in found.values() if one["name"]]
        shown = target["name"] if len(names) < 2 else f"{names[0]} 等 {len(names)} 个"
        return {
            "met": all(item["met"] for item in checks), "checks": checks, "seconds": rule["when"].get("seconds", 0),
            "plan": [then_text(item, shown) for item in rule["then"]], "ask": rule["mode"] == "ask" and any(item["type"] != "notify" for item in rule["then"]),
        }

    # ---------- 运行 ----------

    def _begin(self, rule: dict[str, Any], key: str, target: dict[str, Any]) -> None:
        body, now, run_id = rule["body"], int(self.clock()), uuid_text()
        # 只是通知时不用先问。
        asking = body["mode"] == "ask" and any(item["type"] != "notify" for item in body["then"])
        steps = [{**item, "label": then_text(item, target["name"]), "state": ""} for item in body["then"]]
        for step in steps:
            if step["type"] in {"container", "cert"} and not step["id"]:
                step |= {"id": target["id"], "service": target["service"], "name": target["name"]}
        self._run("INSERT INTO rule_runs (id, rule_id, name, object, reason, state, steps, fail, created_at, updated_at) "
                  "VALUES (:id, :rule, :name, :object, :reason, :state, :steps, :fail, :now, :now)",
                  id=run_id, rule=rule["id"], name=body["name"], object=key, reason=target["note"], state="asking" if asking else "queued",
                  steps=json.dumps(steps, ensure_ascii=False), fail=body["fail"], now=now)
        logger.info("规则已触发：rule=%s run=%s asking=%s", rule["id"], run_id, asking)
        if asking:
            self._notify(run_id, body["name"], f"{target['note']}。要{'、'.join(step['label'] for step in steps if step['type'] != 'notify')}吗？", True)
        else:
            self._kick(rule["id"])

    def run(self, run_id: str) -> dict[str, Any]:
        """读取一次运行。"""

        rows = self._all("SELECT * FROM rule_runs WHERE id = :id", id=run_id)
        if not rows:
            raise LookupError("没有找到这次运行")
        return rows[0]

    def public_run(self, run: dict[str, Any]) -> dict[str, Any]:
        """返回给 App 的内容。"""

        steps = json.loads(run["steps"])
        waiting = next((step for step in steps if step["state"] == "confirm"), None)
        return {
            "id": run["id"], "rule": run["rule_id"], "name": run["name"], "reason": run["reason"], "state": run["state"], "error": run["error"], "at": run["created_at"],
            "steps": [{"label": step["label"], "state": step["state"], "note": step.get("note", "")} for step in steps],
            # 脚本停在哪一页等确认。
            "script": waiting["id"] if waiting else "", "message": waiting.get("message") if waiting else None,
        }

    def answer(self, run_id: str, go: bool) -> dict[str, Any]:
        """用户点了“执行”或“不用”。"""

        run = self.run(run_id)
        with self.lock:
            changed = self._run("UPDATE rule_runs SET state = :state, updated_at = :now WHERE id = :id AND state = 'asking'",
                                state="queued" if go else "skipped", now=int(self.clock()), id=run_id)
        if not changed:
            raise ValueError("这次已经处理过了" if run["state"] not in {"expired", "gone"} else "已经恢复，不用处理了" if run["state"] == "gone" else "已经过了 24 小时，不再执行")
        if go:
            self._kick(run["rule_id"])
        return self.public_run(self.run(run_id))

    def seen(self, run_id: str) -> dict[str, Any]:
        """用户已经去脚本里确认，不再提示。"""

        self._run("UPDATE rule_runs SET state = 'done', updated_at = :now WHERE id = :id AND state = 'confirm'", now=int(self.clock()), id=run_id)
        return self.public_run(self.run(run_id))

    def _kick(self, rule_id: str) -> None:
        with self.lock:
            if rule_id in self.busy:
                return
            self.busy.add(rule_id)
        threading.Thread(target=self._work, args=(rule_id,), name="rule-run", daemon=True).start()

    def _next(self, rule_id: str) -> dict[str, Any] | None:
        with self.lock:
            rows = [] if self.stop_event.is_set() else self._all(
                "SELECT * FROM rule_runs WHERE rule_id = :id AND state IN ('running', 'queued') ORDER BY state = 'queued', created_at, rowid LIMIT 1", id=rule_id)
            if not rows:
                self.busy.discard(rule_id)
                return None
            return rows[0]

    def _work(self, rule_id: str) -> None:
        while run := self._next(rule_id):
            try:
                self._perform(run)
            except _Stopping:
                with self.lock:
                    self.busy.discard(rule_id)
                return
            except Exception as exc:
                logger.exception("执行规则出错：run=%s error=%s", run["id"], exc)
                self._fail(run, json.loads(run["steps"]), "执行时出错")

    def _keep(self, run: dict[str, Any], steps: list[dict[str, Any]], state: str, error: str = "") -> None:
        self._run("UPDATE rule_runs SET state = :state, steps = :steps, error = :error, updated_at = :now WHERE id = :id",
                  state=state, steps=json.dumps(steps, ensure_ascii=False), error=error[:300], now=int(self.clock()), id=run["id"])

    def _perform(self, run: dict[str, Any]) -> None:
        steps, done = json.loads(run["steps"]), []
        for step in steps:
            if step["state"] == "done":
                done.append(step["label"])
                continue
            if step["state"] == "running" and not step.get("task"):
                # 执行到一半重启了，不知道有没有做，不能再来一次。
                step |= {"state": "failed", "note": "服务器重启过，不知道有没有做完"}
                self._fail(run, steps, step["note"])
                return
            step["state"] = "running"
            self._keep(run, steps, "running")
            try:
                step["note"] = self._do(run, steps, step, done)
            except _Waiting:
                step |= {"state": "confirm", "note": "脚本在等你确认"}
                for later in steps[steps.index(step) + 1:]:
                    later["state"] = "skipped"
                self._keep(run, steps, "confirm")
                self._notify(run["id"], f"{run['name']} 等你确认", f"{step['label']}已经点到最后一步，脚本要你确认才会执行。", True)
                return
            except (ServiceError, BotMenuError, LookupError, ValueError) as exc:
                step |= {"state": "failed", "note": str(exc)}
                self._fail(run, steps, str(exc) or "没有成功")
                return
            step["state"] = "done"
            done.append(step["label"])
        self._keep(run, steps, "done")

    def _fail(self, run: dict[str, Any], steps: list[dict[str, Any]], error: str) -> None:
        for step in steps:
            if step["state"] in {"", "running"}:
                step["state"] = "skipped"
        self._keep(run, steps, "failed", error)
        note = ""
        if run["fail"] == "stop":
            with self.lock:
                if self._run("UPDATE rules SET enabled = 0, note = :note WHERE id = :id AND enabled = 1", note=error[:200], id=run["rule_id"]):
                    note = "。规则已停用"
                self._run("UPDATE rule_runs SET state = 'skipped', updated_at = :now WHERE rule_id = :id AND state = 'queued'", now=int(self.clock()), id=run["rule_id"])
        self._notify(run["id"], f"{run['name']} 没有成功", f"{run['reason']}，{error.rstrip('。')}{note}。", True)

    def _do(self, run: dict[str, Any], steps: list[dict[str, Any]], step: dict[str, Any], done: list[str]) -> str:
        """做一件事，返回补充说明；失败时抛出异常。"""

        if step["type"] == "notify":
            did = f"。已{'、'.join(done)}" if done else ""
            self._notify(run["id"], run["name"], f"{run['reason']}{did}。", step["level"] == "ring", step["level"])
            return ""
        if step["type"] == "script":
            return self._script(step)
        if not self._service(step["service"]):
            raise ServiceError("用到的模块已停用或移除")
        if step["type"] == "cert":
            result = self.hub.send(step["service"], "POST", ["nginx", "certificates", step["id"], "renew"], {}, None, set(), by="自动")
            until = time.monotonic() + RENEW_SECONDS
            while "job" in result:
                if self.stop_event.is_set():
                    raise _Stopping
                if time.monotonic() > until:
                    raise ServiceError("等了很久没有结果，请到反向代理里看看")
                result = self.hub.jobs.result(result["job"])
            self.slow.pop(("cert", step["service"]), None)
            return ""
        if not step.get("task"):
            host, _, name = step["id"].partition("/")
            step["task"] = self.hub.send(step["service"], "POST", ["hosts", host, "containers", name, step["action"]], {}, None, set(), by="自动")["data"]["id"]
            # 更新 Norhaven 自己时会重启，记下编号，启动后接着等结果。
            self._keep(run, steps, "running")
        while True:
            task = self.docker.store.task(step["task"])
            if not task:
                raise ServiceError("没有找到这个操作的结果")
            if task["state"] == "done":
                return task["note"]
            if task["state"] == "failed":
                raise ServiceError(f"{task['error']}{f'，{task['note']}' if task['note'] else ''}")
            if self.stop_event.wait(POLL_SECONDS):
                raise _Stopping

    def _script(self, step: dict[str, Any]) -> str:
        source = self.hub.repository.source(step["id"])
        return self._on_loop(source, lambda ready: self.walk(ready, step), len(step["steps"]) + 1)

    def menu(self, source: dict[str, Any]) -> dict[str, Any]:
        """打开脚本的菜单，看有哪些按钮。"""

        if source["kind"] != "script":
            raise ServiceError("这个来源没有菜单")
        return self._on_loop(source, lambda ready: self.menus.command(ready, int(ready["chat_id"]), "/start"), 1)

    def press(self, step: dict[str, Any]) -> str:
        """按脚本的菜单；停在确认那一步时，让用户自己去按。"""

        try:
            return self._script(step)
        except _Waiting:
            return "停在确认那一步，请到通知里打开这个脚本，自己按确认"

    def _on_loop(self, source: dict[str, Any] | None, start: Callable[[dict[str, Any]], Any], times: int) -> Any:
        """在事件循环里和脚本说话，等它回应。"""

        if not source or not source["enabled"]:
            raise ServiceError("脚本已停用或移除")
        if not source["chat_id"]:
            raise ServiceError("还没有填写这个脚本的 Chat ID")
        if not self.loop:
            raise ServiceError("现在不能运行脚本")
        work = asyncio.run_coroutine_threadsafe(start(source), self.loop)
        try:
            return work.result(SCRIPT_SECONDS * times)
        except TimeoutError as exc:
            work.cancel()
            raise ServiceError("脚本没有回应") from exc

    async def walk(self, source: dict[str, Any], step: dict[str, Any]) -> str:
        """打开脚本的菜单，按文字找到按钮依次按下。脚本每次给的按钮编号可能不同，所以每次都从头打开。"""

        chat_id = int(source["chat_id"])
        found = await self.menus.command(source, chat_id, step["command"])
        for one in step["steps"]:
            page = found.get("page")
            if not page or not page.get("messageId"):
                raise ServiceError("脚本没有打开菜单")
            before = [button for row in page.get("buttons") or [] for button in row if button.get("data")]
            button = next((item for item in before if item["text"].strip() == one["text"]), None) or next((item for item in before if one["data"] and item["data"] == one["data"]), None)
            if not button:
                raise ServiceError(f"菜单里没有“{one['text']}”了")
            if CONFIRM.search(button["text"]) or DANGER.search(button["text"]):
                raise ServiceError(f"“{button['text']}”要你自己按")
            found = await self.menus.press(source, chat_id, page["messageId"], button["data"])
            page = found.get("page")
            if one is step["steps"][-1] and page:
                known = {item["data"] for item in before}
                if any(WAITING.search(item["text"]) for row in page.get("buttons") or [] for item in row if item.get("data") and item["data"] not in known):
                    step["message"] = page["messageId"]
                    raise _Waiting
        return found.get("toast") or (found.get("page") or {}).get("title") or ""

    def _notify(self, run_id: str, title: str, body: str, alert: bool, level: str = "") -> None:
        source = self.hub.repository.ensure_source("norhaven", "norhaven", "Norhaven")
        if level:
            source = {**source, "level": level, "own_level": level}
        try:
            self.notices.receive(source, title, body, alert=alert, about={"type": "rule", "service": "", "id": run_id, "name": title})
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：title=%s", title)


def uuid_text() -> str:
    """规则和运行的编号。"""

    return secrets.token_hex(6)


rule_service = RuleService()
