"""Norhaven AI 助手用的工具：查内容，和列出要做的事。

改变内容的事都不会直接做，先整理成一张单子交给用户确认；单子上写的是真正要提交的内容，不是模型自己的说法。
"""

import json
import logging
import re
import secrets
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import tzinfo
from typing import Any
from urllib.parse import parse_qsl, unquote, urlsplit

from agent.clean import MASK
from app.services.alerts import tidy as tidy_alerts
from app.services.assistant_facts import FactReader, Facts, mask
from app.services.assistant_ops import APP_GUIDE, DIRECT, FIELDS, GUIDE, KEPT, RISKY
from app.services.brief import BriefService, brief_service
from app.services.hub import account_of
from app.services.mail_files import MailFiles, mail_files
from app.services.outside import Rule, ServiceError
from app.services.rules import CLOCK, RuleService, rule_service, then_text, when_text
from app.services.rules import tidy as tidy_rule
from app.services.sse import sse_hub


logger = logging.getLogger(__name__)
BY = "AI"
MAX_RESULT, MAX_READ, MAX_TEXT = 24_000, 90_000, 12_000
MAX_STEPS = 20
WAIT_SECONDS = 900
PLAN_SECONDS = 3600
HISTORY_ROWS = 24
POLL_SECONDS = 1.0
SECRET_KEY = re.compile(r"pass(word|wd|phrase)?$|secret|token|credential|private|api[_-]?key|authorization|cookie", re.I)
# 节点的分享链接里带着密码。
_NODE_LINK = re.compile(r"\b(ss|ssr|vmess|vless|trojan|hysteria2?|hy2|tuic|socks5?|anytls|wireguard|snell)://[^\s\"'<>]+", re.I)
_UUID_FIELD = re.compile(r"(\buuid[\"']?\s*[:=]\s*[\"']?)[0-9a-f-]{32,36}", re.I)
_TAGS = re.compile(r"<(script|style)\b.*?</\1>|<[^>]+>", re.I | re.S)
# 这些内容里可以直接写编号，提交时换成真正的。
REF_FIELDS = {"mailId", "ids", "notice", "clients", "items"}
TITLES = {"clawemail": {"POST telegram/send": "发消息到 Telegram"}, "npm": {"POST nginx/certificates/test-http": "检查能不能申请证书"}}
SAYS = {"nodes": "节点和离线记录", "renew": "续费、订阅、哪天到期和每月花费", "proxies": "反向代理的站点和证书", "watched": "网址监测", "containers": "容器", "notices": "最近的通知", "mails": "最近的邮件"}
WORKING = {"start", "stop", "restart", "update"}


@dataclass
class Step:
    """单子上的一件事。"""

    id: str
    title: str
    target: str
    module: str
    run: Callable[[Callable[[], bool]], str]
    details: list[dict[str, str]] = field(default_factory=list)
    text: str = ""
    danger: bool = False
    direct: bool = False
    service: str = ""

    def public(self) -> dict[str, Any]:
        """给用户看的内容。"""

        return {"id": self.id, "title": self.title, "target": self.target, "module": self.module, "details": self.details, "text": self.text, "danger": self.danger}


@dataclass
class Plan:
    """等用户确认的单子，只能用一次。"""

    id: str
    at: float
    steps: list[Step] = field(default_factory=list)
    used: bool = False

    def public(self) -> dict[str, Any]:
        """给用户看的内容。"""

        return {"id": self.id, "steps": [step.public() for step in self.steps]}


class PlanBook:
    """保存等确认的单子；重启或过期后要重新说一次。"""

    def __init__(self, clock: Callable[[], float] = time.monotonic) -> None:
        """从空的开始。"""

        self.clock = clock
        self.items: dict[str, Plan] = {}
        self.lock = threading.Lock()

    def new(self) -> Plan:
        """新的一张。"""

        with self.lock:
            now = self.clock()
            self.items = {key: plan for key, plan in self.items.items() if now - plan.at < PLAN_SECONDS}
            plan = Plan(secrets.token_urlsafe(12), now)
            self.items[plan.id] = plan
            return plan

    def take(self, plan_id: str, chosen: list[str]) -> list[Step]:
        """取出用户选中的几件事，按原来的顺序；同一张不能执行两次。"""

        with self.lock:
            plan = self.items.get(plan_id)
            if not plan or self.clock() - plan.at > PLAN_SECONDS:
                raise LookupError("这次确认已过期，请再说一次")
            if plan.used:
                raise ValueError("已经执行过了")
            steps = [step for step in plan.steps if step.id in chosen]
            if not steps or len(steps) != len(set(chosen)):
                raise ValueError("没有选择要做的事")
            plan.used = True
            return steps


def _shown(value: Any) -> str:
    if isinstance(value, bool):
        return "是" if value else "否"
    if value is None:
        return "清空"
    if isinstance(value, list) and all(isinstance(item, (str, int, float)) for item in value):
        return "、".join(str(item) for item in value) or "清空"
    if isinstance(value, (dict, list)):
        return json.dumps(value, ensure_ascii=False)
    return str(value) if value != "" else "清空"


def describe_body(body: Any) -> list[dict[str, str]]:
    """把要提交的内容列出来，一项不漏。"""

    if not isinstance(body, dict):
        return [] if body in (None, []) else [{"label": "内容", "value": _shown(body)}]
    return [{"label": FIELDS.get(key, key), "value": _shown(value)} for key, value in body.items()]


def tidy_result(value: Any, kind: str = "") -> Any:
    """去掉密码、密钥、空的内容和网页格式，留下模型要看的。"""

    if isinstance(value, str):
        text = _UUID_FIELD.sub(rf"\g<1>{MASK}", _NODE_LINK.sub(rf"\1://{MASK}", mask(value)))
        return text if len(text) <= MAX_TEXT else f"{text[:MAX_TEXT]}…（太长，后面的省略）"
    if isinstance(value, list):
        return [tidy_result(item, kind) for item in value]
    if not isinstance(value, dict):
        return value
    found = {}
    for key, item in value.items():
        if item in (None, "", [], {}):
            continue
        if isinstance(item, str) and SECRET_KEY.search(key):
            item = MASK
        elif isinstance(item, str) and key == "html":
            if value.get("text"):
                continue
            key, item = "text", " ".join(_TAGS.sub(" ", item).split())
        elif isinstance(item, str) and key.lower() == "url" and (kind == "substore" or (kind == "komari" and "method" in value)):
            # 订阅和 Webhook 的链接本身就是密钥。
            item = "\n".join(f"{urlsplit(line.strip()).scheme}://{urlsplit(line.strip()).netloc}/{MASK}" for line in item.splitlines() if "://" in line) or MASK
        found[str(key)] = tidy_result(item, kind)
    return found


def fit(value: Any, limit: int = MAX_RESULT) -> str:
    """写成文字；太长时减少列表里的条数，并说明只有一部分。"""

    def shown(item: Any) -> str:
        return json.dumps(item, ensure_ascii=False, separators=(",", ":"))

    notes = []
    for _ in range(12):
        if len(text := shown(value)) <= limit:
            break
        rows = value if isinstance(value, list) else max((item for item in value.values() if isinstance(item, list)), key=lambda item: len(shown(item)), default=None) if isinstance(value, dict) else None
        if not rows or len(rows) < 2:
            break
        total, kept = len(rows), max(1, int(len(rows) * limit / len(text) * 0.9))
        name = next((key for key, item in value.items() if item is rows), "") if isinstance(value, dict) else ""
        value = rows[:kept] if value is rows else {**value, name: rows[:kept]}
        notes.append(f"{name or '内容'}有 {total} 项，只显示前 {kept} 项")
    text = shown(value)
    return ("（" + "；".join(notes) + "，要看别的请加条件）" if notes else "") + (text if len(text) <= limit else f"{text[:limit]}…（太长，后面的省略）")


class ToolBox:
    """一次提问里用到的工具；编号只在这一次有效。"""

    def __init__(self, reader: FactReader, plans: PlanBook, zone: tzinfo, hosts: set[str], act: bool, files: dict[str, Callable[[], bytes]] | None = None,
                 rules: RuleService = rule_service, brief: BriefService = brief_service, saves: MailFiles = mail_files, emit: Callable[[dict[str, Any]], None] = lambda _event: None) -> None:
        """[act] 表示可以操作；[files] 是用户这次发来的文件；[emit] 用来告诉 App 正在做什么。"""

        self.reader = reader
        self.hub = reader.hub
        self.plans = plans
        self.zone = zone
        self.hosts = hosts
        self.act = act
        self.files = files or {}
        self.rules = rules
        self.brief = brief
        self.saves = saves
        self.emit = emit
        self.facts = Facts()
        self.failed: list[str] = []
        self.plan: Plan | None = None
        self.size = 0
        self.modules = {f"m{index}": service for index, service in enumerate((one for one in self.hub.repository.services() if one["enabled"] and one["kind"] in GUIDE), 1)}

    # ---------- 给模型的说明 ----------

    def can_manage(self, service: dict[str, Any]) -> bool:
        """登录了才能管理；Komari 可以不登录只查看。"""

        return account_of(service) is not None

    def tools(self) -> list[dict[str, Any]]:
        """现在能用的工具。"""

        things = {"type": "array", "items": {"type": "string", "enum": self.reader.available()}, "description": "要看哪几种，只选需要的：" + "、".join(f"{name} {SAYS[name]}" for name in self.reader.available())}
        found = [
            {"name": "look", "description": "看各模块现在的情况，每一项都有编号。先用它，够回答就不用再查。", "schema": {"type": "object", "properties": {"things": things}, "required": ["things"]}},
            {"name": "ops", "description": "列出一个模块能查什么、能做什么、要填哪些内容。没有把握时先看。", "schema": {"type": "object", "properties": {"module": {"type": "string", "description": "m1 这样的模块编号，或者 app"}}, "required": ["module"]}},
            {"name": "read", "description": "查一项详细内容。地址以编号或模块开头，例如 c3/logs?lines=100、n1/history?hours=24、m2/nginx/certificates、app/rules。",
             "schema": {"type": "object", "properties": {"path": {"type": "string"}}, "required": ["path"]}},
        ]
        if self.act:
            step = {"type": "object", "properties": {"do": {"type": "string", "description": "方法和地址，例如 POST c3/restart"}, "body": {"type": "object", "description": "要填的内容；没有就不写"}}, "required": ["do"]}
            found.append({"name": "do", "description": "要改变内容、执行或发送时用。会列给用户确认，用户点了才执行；几件事一次写完，按顺序排。标记已读和马上检查这类不用确认。",
                          "schema": {"type": "object", "properties": {"steps": {"type": "array", "items": step}}, "required": ["steps"]}})
        return found

    def use(self, name: str, args: dict[str, Any] | None) -> str:
        """执行模型要用的工具；出错时把原因告诉它，不中断回答。"""

        if args is None:
            return "写的内容不完整，请重新写一次"
        try:
            if name == "look":
                found = self.look(args.get("things"))
            elif name == "ops":
                found = self.ops(str(args.get("module") or ""))
            elif name == "read":
                found = self.read(str(args.get("path") or ""))
            elif name == "do" and self.act:
                return self.do(args.get("steps"))
            else:
                return "没有这个工具"
        except (LookupError, ValueError, RuntimeError) as exc:
            return f"没有成功：{mask(str(exc))[:500]}"
        except Exception as exc:
            logger.exception("AI 助手的工具出错：%s", exc)
            return "没有成功：出错了"
        self.size += len(found)
        return found if self.size <= MAX_READ else "这次读得太多了，请用已经读到的内容回答"

    # ---------- 查 ----------

    def look(self, things: Any) -> str:
        """看几种内容现在的情况。"""

        wanted = set(things if isinstance(things, list) else [things]) & set(self.reader.available())
        if not wanted:
            raise ValueError(f"能看的有：{'、'.join(self.reader.available())}")
        self.emit({"type": "tool", "text": "正在查看"})
        self.reader.read(wanted, self.zone, self.facts)
        failed = self.facts.failed
        self.failed += [name for name in failed if name not in self.failed]
        note = f"（{'、'.join(failed)}没有连上，没有它的内容）" if failed else ""
        return note + fit(self.facts.cleaned())

    def ops(self, module: str) -> str:
        """一个模块能做的事。"""

        if module == "app":
            rows = [f"{key} {title}{f'：{doc}' if doc else ''}" for key, (title, doc, kind) in APP_GUIDE.items() if self.act or kind == "看"]
            sources = [f"{row['id']} {row['name']}" for row in self.hub.repository.sources()]
            return "\n".join([*rows, f"通知来源的编号：{'；'.join(sources)}"])
        service = self._module(module)
        kind = service["kind"]
        labels = {f"{rule.method} {rule.path}": rule.label for rule in self.hub.outside(service).RULES}
        rows = []
        for key, doc in GUIDE[kind].items():
            label = labels.get(key) or TITLES.get(kind, {}).get(key, "")
            if self.act or (key.startswith("GET ") and not label):
                rows.append(f"{key}{f' {label}' if label else ''}{f'：{doc}' if doc else ''}")
        return "\n".join(rows)

    def _module(self, name: str) -> dict[str, Any]:
        service = self.modules.get(name) or next((one for one in self.modules.values() if one["id"] == name), None)
        if not service:
            raise LookupError(f"没有 {name or '这个'} 模块")
        return service

    def _aim(self, path: str) -> tuple[dict[str, Any] | None, list[str], dict[str, str]]:
        """把模型写的地址换成真正的；开头是编号时补上它的位置。为空的模块表示 Norhaven 自己。"""

        where, _, query = path.strip().strip("/").partition("?")
        first, *rest = [unquote(part) for part in where.split("/")]
        params = dict(parse_qsl(query, keep_blank_values=True))
        if first == "app":
            return None, rest, params
        if first in self.facts.paths:
            service_id, known = self.facts.paths[first]
            return self._module(service_id) if service_id else None, [*known, *rest], params
        if first in self.modules:
            return self.modules[first], rest, params
        raise LookupError(f"没有编号 {first}，先用 look 查一下")

    def _rule(self, service: dict[str, Any], method: str, segments: list[str]) -> tuple[Rule, str]:
        """找到对应的接口；要用户自己做的说明原因。"""

        kind = service["kind"]
        if not self.can_manage(service):
            raise ValueError(f"{service['name']}现在是只查看，要在它的设置里登录后才能管理")
        try:
            rule = self.hub.outside(service).rule(method, segments)
        except LookupError as exc:
            raise LookupError(f"没有 {method} {'/'.join(segments)}，先用 ops 看有哪些") from exc
        key = f"{method} {rule.path}"
        if key in KEPT[kind] or key not in GUIDE[kind]:
            raise ValueError("这一项和登录、密码或密钥有关，要用户自己在 App 里做")
        return rule, key

    def read(self, path: str) -> str:
        """查一项内容。"""

        service, segments, query = self._aim(path)
        self.emit({"type": "tool", "text": f"正在查看{service['name'] if service else '设置和通知'}"})
        if not service:
            return fit(tidy_result(self._read_own(segments, query)))
        if service["kind"] == "komari" and len(segments) == 3 and segments[0] == "nodes" and segments[2] == "history":
            return fit(self._history(service["id"], segments[1], query))
        rule, _ = self._rule(service, "GET", segments)
        if rule.label:
            raise ValueError("这个会改变内容，要用 do")
        found = tidy_result(self._wait(self.hub.send(service["id"], "GET", segments, query, None, self.hosts)), service["kind"])
        return fit(self._numbered(service, rule, found))

    def _numbered(self, service: dict[str, Any], rule: Rule, found: Any) -> Any:
        """搜到的邮件也给编号，回复和删除时就知道是哪一封。"""

        listed = {"clawemail": "mails", "mailpit": "messages"}
        if rule.path != listed.get(service["kind"]) or not isinstance(found, dict):
            return found
        rows = []
        for row in found.get("items") or []:
            sender = row.get("source") or row.get("from") or ""
            sender = sender.get("address") or "" if isinstance(sender, dict) else str(sender)
            path = ["mails", str(row.get("id"))] if service["kind"] == "clawemail" else ["message", str(row.get("id"))]
            key = self.facts.number("e", "mail", service, str(row.get("id")), row.get("subject") or "没有主题", path, sender)
            rows.append({"编号": key, **{name: value[:300] if isinstance(value, str) and name in {"text", "preview"} else value for name, value in row.items()}})
        return {**found, "items": rows}

    def _history(self, service_id: str, node_id: str, query: dict[str, str]) -> dict[str, Any]:
        """一个节点最近的变化，合并成不多的几行。"""

        hours = int(query["hours"]) if query.get("hours") in {"1", "24", "168"} else 24
        found = self.hub.history(service_id, node_id, hours)

        def less(points: list[dict[str, Any]]) -> list[dict[str, Any]]:
            size = max(1, -(-len(points) // HISTORY_ROWS))
            rows = []
            for start in range(0, len(points), size):
                part = points[start:start + size]
                names = [name for name in part[0] if name not in {"at", "t", "time"}]
                values = {name: [point[name] for point in part if isinstance(point.get(name), (int, float))] for name in names}
                rows.append({name: round(sum(items) / len(items), 1) for name, items in values.items() if items})
            return rows

        span = f"从 {self.reader._date(found['start'], self.zone)} 到 {self.reader._date(found['end'], self.zone)}，每行是一样长的一段的平均值"
        return {"说明": span, "负载": less(found["load"]), "延迟": [{"名称": item["name"], "平均ms": item["average"], "丢包%": item["loss"], "变化": [row.get("value") for row in less(item["points"])]} for item in found["pings"]]}

    def _wait(self, result: dict[str, Any], stopped: Callable[[], bool] = lambda: False) -> Any:
        """等慢的操作做完。"""

        until = time.monotonic() + WAIT_SECONDS
        while "job" in result:
            if stopped() or time.monotonic() > until:
                raise ServiceError("还没有结果，请到对应的模块里看看")
            result = self.hub.jobs.result(result["job"])
        return result["data"]

    # ---------- 要做的事 ----------

    def do(self, steps: Any) -> str:
        """检查每一件事；不用确认的马上做，其余的列给用户确认。有一件写错时，一件都不列。"""

        if not isinstance(steps, list) or not steps:
            raise ValueError("没有写要做什么")
        if len(steps) + (len(self.plan.steps) if self.plan else 0) > MAX_STEPS:
            raise ValueError(f"一次最多 {MAX_STEPS} 件事")
        ready, problems = [], []
        for index, raw in enumerate(steps, 1):
            try:
                ready.append(self._prepare(raw if isinstance(raw, dict) else {}))
            except (LookupError, ValueError, ServiceError) as exc:
                problems.append(f"第 {index} 件：{mask(str(exc))[:300]}")
        if problems:
            return "有写得不对的，一件都没有列出来，请改好后全部重新写一次。" + "；".join(problems)
        said = []
        for step in (one for one in ready if one.direct):
            try:
                note = self.carry_out(step)
                said.append(f"已完成：{step.title} {step.target} {note}".strip())
                self.emit({"type": "did", "title": step.title, "target": step.target})
            except (LookupError, ValueError, RuntimeError) as exc:
                said.append(f"没有成功：{step.title}，{mask(str(exc))[:300]}")
        waiting = [one for one in ready if not one.direct]
        if waiting:
            self.plan = self.plan or self.plans.new()
            for step in waiting:
                step.id = f"s{len(self.plan.steps) + 1}"
                self.plan.steps.append(step)
            self.emit({"type": "plan", "plan": self.plan.public()})
            said.append(f"已经把 {len(waiting)} 件事列给用户确认，还没有执行。现在用一句话告诉用户看一下再确认，不要说已经做了，也不要重复列出内容")
        return "；".join(said)

    def carry_out(self, step: Step, stopped: Callable[[], bool] = lambda: False) -> str:
        """执行一件事，返回补充说明。"""

        logger.info("AI 助手执行：%s %s", step.title, step.target)
        return step.run(stopped)

    def _expand(self, value: Any, name: str = "") -> Any:
        """内容里写的编号换成真正的。"""

        if isinstance(value, dict):
            if isinstance(ref := value.get("ref"), str):
                if ref not in self.facts.refs:
                    raise LookupError(f"没有编号 {ref}，先用 look 查一下")
                found = self.facts.refs[ref]
                value = {**{key: item for key, item in value.items() if key != "ref"}, "service": found["service"], "id": found["id"], "name": found["name"]}
            return {key: self._expand(item, key) for key, item in value.items()}
        if isinstance(value, list):
            return [self._expand(item, name) for item in value]
        if name in REF_FIELDS and isinstance(value, str) and value in self.facts.refs:
            found = self.facts.refs[value]["id"]
            return int(found) if found.isdigit() and name in {"mailId", "notice"} else found
        return value

    def _check_body(self, value: Any, mail: bool) -> None:
        """不替用户填密码；也不把遮住的内容当成真的交上去。"""

        if isinstance(value, dict):
            for key, item in value.items():
                if SECRET_KEY.search(str(key)) and item not in (None, "", False, [], {}):
                    raise ValueError("密码和密钥要用户自己在 App 里填，去掉这一项")
                self._check_body(item, mail)
        elif isinstance(value, list):
            for item in value:
                self._check_body(item, mail)
        elif isinstance(value, str) and MASK in value and not mail:
            raise ValueError(f"内容里有遮住的部分（{MASK}），交上去会盖掉原来的；只写要改的几项，或者请用户自己在 App 里改")

    def _prepare(self, raw: dict[str, Any]) -> Step:
        method, _, path = str(raw.get("do") or "").strip().partition(" ")
        method = method.upper()
        if method not in {"GET", "POST", "PUT", "PATCH", "DELETE"} or not path:
            raise ValueError("do 要写成“方法 地址”，例如 POST c3/restart")
        body = raw.get("body")
        if isinstance(body, str):
            # 有的模型会把内容写成文字。
            try:
                body = json.loads(body) if body.strip() else None
            except ValueError as exc:
                raise ValueError("body 要写成对象") from exc
        body = self._expand(body)
        if isinstance(body, dict) and set(body) == {"list"}:
            body = body["list"]
        service, segments, query = self._aim(path)
        self._check_body(body, bool(service) and segments in (["send"], ["reply"]))
        if not service:
            return self._prepare_own(method, segments, body if isinstance(body, dict) else {})
        return self._prepare_module(service, method, segments, query, body)

    def _prepare_module(self, service: dict[str, Any], method: str, segments: list[str], query: dict[str, str], body: Any) -> Step:
        rule, key = self._rule(service, method, segments)
        kind = service["kind"]
        if method == "GET" and not rule.label:
            raise ValueError("这个只是查看，用 read")
        if key == "POST save":
            body = self._attachments(body)
        if kind in {"docker", "sites"} and method != "GET" and body is None:
            body = {}
        client = self.hub.outside(service)
        # 和用户自己操作时同样的检查，也能知道要改的是哪一个。
        target = client.guard(rule, segments, body, self.hosts) if rule.label else ""
        target = self._mail_name(service, segments, body) or target
        details, text = describe_body(body), ""
        if key in {"POST send", "POST reply"}:
            text = str((body or {}).get("body") or "")
            details = [one for one in details if one["label"] != FIELDS["body"]]
            if not text:
                raise ValueError("邮件没有正文")
        shown = {name: value for name, value in query.items() if name in rule.query}
        details = [*({"label": FIELDS.get(name, name), "value": value} for name, value in shown.items()), *details]
        if key in {"DELETE mails", "POST messages/clear", "POST mails/mark-read"} and not shown and not body:
            details = [{"label": "范围", "value": "全部邮件"}]

        def run(stopped: Callable[[], bool]) -> str:
            found = self._wait(self.hub.send(service["id"], method, segments, query, body, self.hosts, by=BY), stopped)
            return self._outcome(kind, key, segments, found, stopped)

        title = rule.label or TITLES.get(kind, {}).get(key) or {"POST mails/mark-read": "标记已读", "POST messages/read": "标记已读", "POST check": "检查新镜像", "POST sites/{id}/check": "检查网址"}.get(key, "刷新")
        danger = method == "DELETE" or key in RISKY.get(kind, set())
        return Step("", title, target, service["name"], run, details, text, danger, key in DIRECT.get(kind, set()), service["id"])

    def _mail_name(self, service: dict[str, Any], segments: list[str], body: Any) -> str:
        """回复和删除的是哪一封，写明主题和发件人。"""

        mail_id = str((body or {}).get("mailId") or "") if segments == ["reply"] and isinstance(body, dict) else segments[1] if segments[0] in {"mails", "message"} and len(segments) == 2 else ""
        ids = [mail_id] if mail_id else [str(one) for one in body.get("ids") or []] if isinstance(body, dict) and segments[0] == "messages" else []
        names = [f"{ref['name']}{f'（{ref['from']}）' if ref.get('from') else ''}" for one in ids for ref in self.facts.refs.values() if ref["type"] == "mail" and ref["service"] == service["id"] and ref["id"] == one][:20]
        return "、".join(dict.fromkeys(names)) + (f" 等 {len(ids)} 封" if len(ids) > 1 else "") if names else ""

    def _attachments(self, body: Any) -> dict[str, Any]:
        """把附件存进网盘：用编号说明是哪封邮件。"""

        body = body if isinstance(body, dict) else {}
        ref = self.facts.refs.get(str(body.get("mail") or ""))
        if not ref or ref["type"] != "mail":
            raise LookupError("mail 要写邮件的编号，例如 e3")
        return {"service": ref["service"], "message": ref["id"], "folder": body.get("folder"), "names": body.get("names")}

    def _outcome(self, kind: str, key: str, segments: list[str], found: Any, stopped: Callable[[], bool]) -> str:
        """等真正做完，并说明结果。"""

        if kind == "docker" and segments[-1] in WORKING and isinstance(found, dict) and found.get("id"):
            return self._task(found["id"], stopped)
        if key == "POST update-all":
            for task in found.get("tasks") or []:
                self._task(task["id"], stopped)
            return ""
        if kind == "sites" and isinstance(found, dict) and found.get("error") and key == "POST sites":
            raise ServiceError(f"{found['error']}，没有添加")
        if key == "POST save":
            return f"存成了 {'、'.join(found.get('names') or [])}"
        if isinstance(found, dict) and found.get("later"):
            return "正在后台进行，过一会儿才看得到"
        if isinstance(found, dict) and found.get("failed"):
            return f"有 {found['failed']} 封没有删掉"
        return ""

    def _task(self, task_id: str, stopped: Callable[[], bool]) -> str:
        until = time.monotonic() + WAIT_SECONDS
        while True:
            task = self.reader.docker.store.task(task_id)
            if not task:
                raise ServiceError("没有找到这个操作的结果")
            if task["state"] == "done":
                return task["note"] or ""
            if task["state"] == "failed":
                raise ServiceError("，".join(part for part in (task["error"], task["note"]) if part))
            if stopped() or time.monotonic() > until:
                raise ServiceError("还没有做完，请到容器里看看")
            time.sleep(POLL_SECONDS)

    # ---------- Norhaven 自己的功能 ----------

    @staticmethod
    def _own_key(method: str, segments: list[str]) -> str:
        found = next((key for key in APP_GUIDE if key.startswith(f"{method} ") and Rule(method, key.partition(" ")[2]).matches(method, segments)), None)
        if not found or any(part in {"", ".", ".."} for part in segments):
            raise LookupError(f"没有 {method} app/{'/'.join(segments)}，先用 ops 看有哪些")
        return found

    def _source(self, source_id: str) -> dict[str, Any]:
        source = self.hub.repository.source(source_id) or next((one for one in self.hub.repository.sources() if one["name"] == source_id), None)
        if not source:
            raise LookupError("没有这个通知来源，先读 app/sources")
        return source

    def _read_own(self, segments: list[str], query: dict[str, str]) -> Any:
        key = self._own_key("GET", segments)
        repository = self.hub.repository
        if key == "GET notices":
            limit = int(query["limit"]) if (query.get("limit") or "").isdigit() else 30
            offset = int(query["offset"]) if (query.get("offset") or "").isdigit() else 0
            rows, total = repository.notices(max(1, min(limit, 100)), offset, None, query.get("unread") == "true", False, query.get("source") or None, query.get("keyword", "")[:100])
            return {"total": total, "items": [{
                "编号": self.facts.number("t", "notice", {"id": "", "kind": "norhaven", "name": "Norhaven"}, str(row["id"]), row["title"], ["notices", str(row["id"])]),
                "时间": self.reader._iso(row["created_at"], self.zone), "来源": row["source_name"], "标题": row["title"], "内容": row["body"][:1000], "未读": row["read_at"] is None} for row in rows]}
        if key == "GET sources":
            return [{"id": row["id"], "name": row["name"], "kind": row["kind"], "level": row["level"], "nightMute": bool(row["night_mute"]), "enabled": bool(row["enabled"]), "menu": bool(row["menu"])} for row in repository.sources()]
        if key == "GET sources/{name}/menu":
            page = self.rules.menu(self._source(segments[1])).get("page") or {}
            return {"标题": page.get("title"), "内容": page.get("blocks"), "按钮": [[button["text"] for button in row if button.get("data")] for row in page.get("buttons") or []]}
        if key == "GET alerts/{name}":
            return self.hub.alerts.describe(self._module(segments[1])["id"])
        if key == "GET rules":
            return self.rules.describe()
        if key == "GET rules/choices":
            return self.rules.choices()
        if key == "GET brief":
            return self.brief.describe()
        if key == "GET saves/{name}":
            return self.saves.rules(self._module(segments[1])["id"])
        services = [self._module(query["module"])] if query.get("module") else list(self.modules.values())
        return [{"模块": service["name"], "时间": self.reader._iso(row["created_at"], self.zone), "操作": row["action"], "对象": row["target"], "失败": row["error"]} for service in services for row in repository.actions(service["id"], 40)]

    def _prepare_own(self, method: str, segments: list[str], body: dict[str, Any]) -> Step:
        key = self._own_key(method, segments)
        title, _, kind = APP_GUIDE[key]
        if kind == "看":
            raise ValueError("这个只是查看，用 read")
        target, details, action, service_id = self._own_action(key, segments, body)

        def run(_stopped: Callable[[], bool]) -> str:
            error = ""
            try:
                return str(action() or "")
            except Exception as exc:
                error = str(exc) or type(exc).__name__
                raise
            finally:
                if kind != "直接":
                    self.hub.repository.add_action(service_id, f"{title}（{BY}）", target, error)

        return Step("", title, target, "Norhaven", run, details if details is not None else describe_body(body), "", kind == "删除", kind == "直接", service_id)

    def _own_action(self, key: str, segments: list[str], body: dict[str, Any]) -> tuple[str, list[dict[str, str]] | None, Callable[[], Any], str]:
        """返回对象、要显示的内容（为空时按提交的内容列）、怎么执行，以及属于哪个模块。"""

        repository, rules = self.hub.repository, self.rules
        if key == "POST notices/read":
            notice, source = body.get("notice"), body.get("source")
            if notice is not None and not str(notice).isdigit():
                raise ValueError("notice 要写通知的编号，例如 t3")
            return "", None, lambda: self._read_notices(int(notice) if notice is not None else None, self._source(source)["id"] if source else None), ""
        if key == "DELETE notices/{name}":
            if not segments[1].isdigit():
                raise LookupError("要写通知的编号，例如 DELETE t3")
            name = next((ref["name"] for ref in self.facts.refs.values() if ref["type"] == "notice" and ref["id"] == segments[1]), f"通知 {segments[1]}")
            return name, None, lambda: repository.delete_notice(int(segments[1])), ""
        if key.partition(" ")[2].startswith("sources/"):
            return self._source_action(key, self._source(segments[1]), body)
        if key == "PUT alerts/{name}":
            service = self._module(segments[1])
            changes = tidy_alerts(body.get("rules") or {})
            now = self.hub.alerts.describe(service["id"])
            merged, recover = {**now["rules"], **changes}, bool(body.get("recover", now["recover"]))
            names = {"offline": "离线", "disk": "硬盘", "traffic": "流量", "ram": "内存", "cpu": "CPU"}
            shown = [{"label": names[metric], "value": ("提醒" if rule["on"] else "不提醒") + (f"，到 {rule['limit']}%" if rule["on"] and rule["limit"] else "") + (f"，持续 {rule['seconds']} 秒" if rule["on"] and rule["seconds"] else "")} for metric, rule in changes.items()]
            return service["name"], [*shown, {"label": "恢复时提醒", "value": _shown(recover)}], lambda: self._quietly(self.hub.alerts.save(service["id"], merged, recover)), service["id"]
        if key == "PUT pause":
            minutes = body.get("minutes")
            if not body.get("id") or not isinstance(minutes, int) or not -1 <= minutes <= 31 * 1440:
                raise ValueError("要写 {ref: 节点编号, minutes}")
            shown = "恢复提醒" if minutes == 0 else "到这次异常恢复为止" if minutes < 0 else f"{minutes} 分钟"
            return str(body["name"]), [{"label": "暂停", "value": shown}], lambda: self._quietly(self.hub.alerts.pause(body["service"], body["id"], int(self.hub.alerts.clock()) + minutes * 60 if minutes > 0 else minutes)), body["service"]
        if key in {"POST rules", "PUT rules/{name}"}:
            found = tidy_rule(body)
            old = rules.rule(segments[1])["id"] if len(segments) > 1 else None
            shown = [{"label": "如果", "value": when_text(found["when"])}, *({"label": "并且", "value": when_text(one)} for one in found["also"]), *({"label": "就", "value": then_text(one)} for one in found["then"]),
                     {"label": "执行方式", "value": "自动执行" if found["mode"] == "auto" else "先问我"}, {"label": "每天最多", "value": f"{found['limit']} 次"}]
            return found["name"], shown, lambda: self._quietly(rules.save(old, found)), ""
        if key in {"PATCH rules/{name}", "DELETE rules/{name}"}:
            rule = rules.rule(segments[1])
            if key.startswith("DELETE"):
                return rule["body"]["name"], [], lambda: rules.delete(rule["id"]), ""
            on = self._flag(body)
            return rule["body"]["name"], None, lambda: rules.turn(rule["id"], on), ""
        if key == "PUT quiet":
            start, end, on = self._clock(body.get("from")), self._clock(body.get("to")), self._flag(body)
            return "", [{"label": "时间", "value": f"{start} 到 {end}"}, {"label": "打开", "value": _shown(on)}], lambda: self._quietly(rules.save_quiet(on, start, end)), ""
        if key == "PUT brief":
            now = self.brief.describe()
            at, on, skip = self._clock(body.get("at", now["at"])), self._flag({"on": now["on"], **body}), bool(body.get("skipQuiet", now["skipQuiet"]))
            return "", [{"label": "时间", "value": at}, {"label": "打开", "value": _shown(on)}, {"label": "没事就不发", "value": _shown(skip)}], lambda: self._quietly(self.brief.save(on, at, skip)), ""
        service = self._any_module(segments[1])
        if key == "POST saves/{name}":
            mail = self._module(str(body.get("mail") or ""))
            sender, folder = str(body.get("sender") or ""), str(body.get("folder") or "")
            if "@" not in sender or not folder.startswith("/"):
                raise ValueError("要写发件地址，和 / 开头的文件夹")
            return sender, [{"label": "存到", "value": f"{service['name']} {folder}"}], lambda: self._quietly(self.saves.add(service["id"], mail["id"], sender, folder)), service["id"]
        if key == "DELETE saves/{name}/{id}":
            rule = next((one for one in self.saves.rules(service["id"]) if str(one["id"]) == segments[2]), None)
            if not rule:
                raise LookupError("没有这一条")
            return rule["sender"], [], lambda: self._quietly(self.saves.remove(service["id"], rule["id"])), service["id"]
        if key == "POST files/{name}":
            name, folder = str(body.get("file") or ""), str(body.get("folder") or "")
            if name not in self.files:
                raise LookupError(f"这次发来的文件有：{'、'.join(self.files) or '没有'}")
            if not folder.startswith("/"):
                raise ValueError("folder 要从 / 开始")
            return name, [{"label": "存到", "value": f"{service['name']} {folder}"}], lambda: f"存成了 {self.hub.drive(service['id']).put(folder, name, self.files[name]())}", service["id"]
        on = self._flag(body)
        return service["name"], [{"label": "改成", "value": "启用" if on else "停用"}], lambda: self._quietly(self.hub.enable(service["id"], on)), service["id"]

    def _source_action(self, key: str, source: dict[str, Any], body: dict[str, Any]) -> tuple[str, list[dict[str, str]] | None, Callable[[], Any], str]:
        repository, name = self.hub.repository, source["name"]
        if key.startswith("PATCH"):
            fields = {"level": "level", "nightMute": "night_mute", "enabled": "enabled"}
            changes = {column: int(body[field]) if isinstance(body[field], bool) else body[field] for field, column in fields.items() if field in body}
            if not changes or set(body) - set(fields) or changes.get("level", "ring") not in {"ring", "silent", "list"}:
                raise ValueError("只能改 level、nightMute、enabled")
            shown = describe_body({**body, **({"level": {"ring": "响", "silent": "不响", "list": "只进列表"}[body["level"]]} if "level" in body else {})})
            return name, shown, lambda: repository.update_source(source["id"], changes), ""
        if key.endswith("/test"):
            return name, [], lambda: self._quietly(self.hub.notices.receive(source, "测试通知", f"“{name}”的通知会这样显示。", alert=False, urgent=True)), ""
        if source["kind"] != "script":
            raise ValueError("这个来源不是脚本" if key.startswith("POST") else "这是模块的通知，要在模块的设置里移除")
        if key.startswith("DELETE"):
            return name, [], lambda: self._forget_source(source["id"]), ""
        # 和自动处理用同一套检查：确认和删除类的按钮只能用户自己按。
        step = tidy_rule({"when": {"type": "time", "at": "00:00"}, "then": [{"type": "script", "id": source["id"], "name": name, "command": body.get("command") or "/start",
                                                                            "steps": [{"text": str(one.get("text") if isinstance(one, dict) else one)} for one in body.get("steps") or []]}]})["then"][0]
        shown = [{"label": "指令", "value": step["command"]}, *([{"label": "依次按", "value": " → ".join(one["text"] for one in step["steps"])}] if step["steps"] else [])]
        return name, shown, lambda: self.rules.press(step), ""

    def _forget_source(self, source_id: str) -> None:
        self.hub.repository.delete_source(source_id)
        self.rules.menus.forget(source_id)

    def _read_notices(self, notice: int | None, source: str | None) -> str:
        updated = self.hub.repository.mark_read(notice, source)
        if updated:
            sse_hub.broadcast("notice", {"type": "notice_read", "data": {"noticeId": notice}})
        return f"{updated} 条"

    def _any_module(self, name: str) -> dict[str, Any]:
        """停用了的模块没有编号，可以写名称。"""

        try:
            return self._module(name)
        except LookupError:
            found = next((one for one in self.hub.repository.services() if name in {one["id"], one["name"]}), None)
            if not found:
                raise
            return found

    @staticmethod
    def _quietly(_result: Any) -> str:
        """结果不用显示。"""

        return ""

    @staticmethod
    def _flag(body: dict[str, Any]) -> bool:
        if not isinstance(body.get("on"), bool):
            raise ValueError("on 要写 true 或 false")
        return body["on"]

    @staticmethod
    def _clock(value: Any) -> str:
        if not CLOCK.fullmatch(str(value or "")):
            raise ValueError("时间要写成 08:30")
        return str(value)
