import asyncio
import hashlib
import json
import logging
import re
import secrets
import threading
import time
import uuid
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

from fastapi.concurrency import run_in_threadpool
from sqlalchemy import text
from sqlalchemy.engine import Engine

from app.db.hub_repository import service_source_id
from app.services.alerts import MERGE_ABOVE, duration_text
from app.services.hub import HubService, hub_service
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.outside import Outside, Rule, ServiceError, issue


logger = logging.getLogger(__name__)
SCRIPT = Path(__file__).resolve().parent.parent / "assets" / "norhaven-docker.sh"
ALLOWED = ("restart", "update")
# 每分钟上报一次，另外每 25 秒来取一次操作；这么久没来就算连不上。
QUIET_SECONDS = 180
# 没有领走的操作过了这么久就作废，免得很久以后突然执行。
PICK_SECONDS = 60
# 领走后最多等这么久的结果；更新要下载镜像，会慢一些。
WAIT_SECONDS = {"update": 45 * 60}
WAIT_DEFAULT = 300
LOG_WAIT_SECONDS = 50
LOG_LINES = 200
# 十分钟里自己重启了这么多次，算反复重启。
LOOP_SECONDS = 600
LOOP_TIMES = 3
KEEP_HOURS = 8 * 24
KEEP_TASKS = 90 * 86400
KEEP_REMOVED = 90 * 86400
MAX_HOSTS = 50
MAX_CONTAINERS = 300
# 143 和 130 是收到停止信号后正常退出，137 是没有及时退出被强行停止。
CALM_EXITS = {0, 130, 137, 143}
ACTIONS = {"start": "启动容器", "stop": "停止容器", "restart": "重启容器", "update": "更新容器"}
SOURCE = re.compile(r"https://github\.com/[\w.-]+/[\w.-]+")


def digest(token: str) -> str:
    """服务器只保存 Token 的摘要。"""

    return hashlib.sha256(token.encode()).hexdigest()


def trouble_of(row: dict[str, Any], looping: bool) -> tuple[str, str]:
    """容器出了什么问题，返回类型和说明；正常时都为空。"""

    state, code = row.get("state"), row.get("exitCode")
    if state == "restarting" or looping:
        return "loop", f"一直在重启，退出码 {code}" if code else "一直在重启"
    if state == "running":
        return ("sick", "没有通过健康检查") if row.get("health") == "unhealthy" else ("", "")
    if state not in {"exited", "dead", "created"}:
        return "", ""
    if row.get("oom"):
        return "exit", "内存不够，被系统停止"
    if row.get("error"):
        return "exit", str(row["error"])
    # 设置了一直重启的，自己退出后 Docker 会再启动；还停着就是有人停的。
    if state == "created" or code in CALM_EXITS or row.get("policy") in {"always", "unless-stopped"}:
        return "", ""
    return "exit", f"异常退出，退出码 {code}"


class DockerStore:
    """机器、容器和操作。表由 HubRepository 建立。"""

    def __init__(self, engine: Engine) -> None:
        """使用模块所在的数据库。"""

        self.engine = engine

    def all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        """查询。"""

        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def run(self, statement: str, **values: Any) -> int:
        """执行一条修改，返回改动的行数。"""

        with self.engine.begin() as connection:
            return connection.execute(text(statement), values).rowcount

    def hosts(self, service_id: str) -> list[dict[str, Any]]:
        """一个模块里的机器，先添加的在前。"""

        return self.all("SELECT * FROM docker_hosts WHERE service_id = :id AND removed = 0 ORDER BY created_at, rowid", id=service_id)

    def host(self, service_id: str, host_id: str) -> dict[str, Any]:
        """读取一台机器。"""

        rows = self.all("SELECT * FROM docker_hosts WHERE id = :host AND service_id = :id AND removed = 0", host=host_id, id=service_id)
        if not rows:
            raise LookupError("这台机器已被移除")
        return rows[0]

    def containers(self, host_id: str) -> list[dict[str, Any]]:
        """一台机器上的容器。"""

        rows = self.all("SELECT * FROM docker_containers WHERE host_id = :id ORDER BY name", id=host_id)
        return [{**row, "body": json.loads(row["body"])} for row in rows]

    def task(self, task_id: str) -> dict[str, Any] | None:
        """读取一个操作。"""

        rows = self.all("SELECT * FROM docker_tasks WHERE id = :id", id=task_id)
        return rows[0] if rows else None

    def active(self) -> list[dict[str, Any]]:
        """还没做完的操作。"""

        return self.all("SELECT * FROM docker_tasks WHERE state IN ('waiting', 'queued', 'running') ORDER BY created_at, rowid")


class DockerService:
    """各台机器上的小程序来这里上报状态、领取操作和回报结果。"""

    POLL_STEP = 0.3

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service, clock: Callable[[], float] = time.time) -> None:
        """初始化容器管理。"""

        self.hub = hub
        self.notices = notices
        self.clock = clock
        self.store = DockerStore(hub.repository.engine)
        # 日志只在内存里经过，不保存。
        self.reading: dict[str, dict[str, Any]] = {}
        self.lock = threading.RLock()
        # 可能有新操作的机器，等待中的只看这里，不用反复查数据库。
        self.waiting: set[str] = set()
        # 告警合并填在这里：同一台服务器离线引起的，不再单独提醒。
        self.hold: Callable[..., bool] = lambda *_args, **_values: False
        self.over: Callable[..., bool] = lambda *_args, **_values: False
        self.cleaned = 0.0

    # ---------- 机器 ----------

    def add_host(self, service_id: str, name: str, allow: list[str]) -> dict[str, Any]:
        """添加一台机器；Token 只在这时返回。"""

        if len(self.store.hosts(service_id)) >= MAX_HOSTS:
            raise ValueError(f"最多添加 {MAX_HOSTS} 台")
        token, host_id = secrets.token_urlsafe(32), uuid.uuid4().hex[:12]
        self.store.run("INSERT INTO docker_hosts (id, service_id, name, token_digest, created_at) VALUES (:id, :service, :name, :digest, :now)",
                       id=host_id, service=service_id, name=name, digest=digest(token), now=int(self.clock()))
        return {"id": host_id, "name": name, "token": token, "allow": allow}

    def renew(self, host: dict[str, Any], allow: list[str]) -> dict[str, Any]:
        """重新生成安装命令；用新的装好之前，原来的照常使用。"""

        token = secrets.token_urlsafe(32)
        self.store.run("UPDATE docker_hosts SET next_digest = :digest WHERE id = :id", digest=digest(token), id=host["id"])
        return {"id": host["id"], "name": host["name"], "token": token, "allow": allow}

    def remove_host(self, host: dict[str, Any]) -> None:
        """移除一台机器；留下记录，它下次来时告诉它可以卸载了。"""

        for table in ("docker_containers", "docker_hours", "docker_tasks"):
            self.store.run(f"DELETE FROM {table} WHERE host_id = :id", id=host["id"])
        self.store.run("UPDATE docker_hosts SET removed = :now WHERE id = :id", now=int(self.clock()), id=host["id"])
        self.store.run("DELETE FROM hub_links WHERE object = :object", object=f"{host['service_id']}/{host['id']}")

    def find(self, token: str) -> tuple[dict[str, Any] | None, bool]:
        """按 Token 查找机器；第二项表示它已经在 App 里移除。

        只有确实移除过的才让它卸载；数据库换新的、还没恢复备份时，机器上的小程序会一直等着。
        """

        if not token:
            return None, False
        found = digest(token)
        rows = self.store.all("SELECT * FROM docker_hosts WHERE token_digest = :digest OR next_digest = :digest", digest=found)
        if not rows:
            return None, False
        host = rows[0]
        if host["removed"]:
            return None, True
        if host["next_digest"] == found:
            self.store.run("UPDATE docker_hosts SET token_digest = :digest, next_digest = NULL WHERE id = :id", digest=found, id=host["id"])
        service = self.hub.repository.service(host["service_id"])
        return (host, False) if service else (None, True)

    # ---------- 上报 ----------

    def report(self, host: dict[str, Any], body: dict[str, Any]) -> None:
        """保存这次的状态，出了新问题就提醒。"""

        now = int(self.clock())
        self.seen(host)
        allow = [name for name in ALLOWED if name in (body.get("allow") or [])]
        self.store.run("UPDATE docker_hosts SET version = :version, allow = :allow, reported = :now WHERE id = :id",
                       version=str(body.get("version") or "")[:20], allow=",".join(allow), now=now, id=host["id"])
        rows = [row for row in body.get("containers") or [] if isinstance(row, dict) and row.get("name")][:MAX_CONTAINERS]
        with self.lock:
            started, ended = self._save(host, rows, now)
        service = self.hub.repository.service(host["service_id"])
        self.hub.statuses.pop(host["service_id"], None)
        if service and service["enabled"]:
            self._tell(service, host, started, True)
            self._tell(service, host, ended, False)

    def _save(self, host: dict[str, Any], rows: list[dict[str, Any]], now: int) -> tuple[list, list]:
        before = {row["name"]: row for row in self.store.containers(host["id"])}
        busy = {task["container"] for task in self.store.active() if task["host_id"] == host["id"]}
        started, ended, first = [], [], not host["reported"]
        with self.store.engine.begin() as connection:
            for row in rows:
                name = str(row["name"])[:200]
                old = before.get(name)
                restarts = int(row.get("restarts") or 0)
                base, base_at = (old["restarts"], old["restarts_at"]) if old else (restarts, now)
                if restarts < base or now - base_at > LOOP_SECONDS:
                    # 重建过，或者过了十分钟，重新数。
                    base, base_at = restarts, now
                kind, note = trouble_of(row, restarts - base >= LOOP_TIMES)
                was, since, told = (old["trouble"], old["since"], old["told"]) if old else ("", now, 0)
                if name in busy:
                    # 正在按你的要求操作，中间的变化不算问题。
                    kind, note = was, old["note"] if old else ""
                elif kind != was:
                    since = now
                    if kind and not was and not first:
                        started.append({"name": name, "note": note})
                        told = 1
                    elif not kind:
                        if told:
                            ended.append({"name": name, "note": f"持续了 {duration_text(now - old['since'])}"})
                        told = 0
                connection.execute(text(
                    "INSERT OR REPLACE INTO docker_containers (host_id, name, body, trouble, note, since, told, restarts, restarts_at) "
                    "VALUES (:host, :name, :body, :trouble, :note, :since, :told, :restarts, :restarts_at)"
                ), {"host": host["id"], "name": name, "body": json.dumps(row, ensure_ascii=False), "trouble": kind, "note": note, "since": since, "told": told,
                    "restarts": base, "restarts_at": base_at})
                if row.get("memory") is not None:
                    connection.execute(text(
                        "INSERT INTO docker_hours (host_id, name, hour, memory) VALUES (:host, :name, :hour, :memory) "
                        "ON CONFLICT(host_id, name, hour) DO UPDATE SET memory = MAX(memory, excluded.memory)"
                    ), {"host": host["id"], "name": name, "hour": now // 3600, "memory": int(row["memory"])})
            # 更新时会有一会儿不在，先留着。
            for name in set(before) - {str(row["name"])[:200] for row in rows} - busy:
                connection.execute(text("DELETE FROM docker_containers WHERE host_id = :host AND name = :name"), {"host": host["id"], "name": name})
        return started, ended

    def seen(self, host: dict[str, Any]) -> None:
        """记下它来过；之前连不上的告诉用户恢复了。"""

        self.store.run("UPDATE docker_hosts SET last_at = :now WHERE id = :id", now=int(self.clock()), id=host["id"])
        # 上报和取操作可能同时到，只有改到的那次发通知。
        if host["down"] and self.store.run("UPDATE docker_hosts SET down = 0 WHERE id = :id AND down = 1", id=host["id"]):
            self.hub.statuses.pop(host["service_id"], None)
            if not self.over("docker", f"{host['service_id']}/{host['id']}"):
                self._notify(host, f"{host['name']} 的容器小程序已恢复连接", "", False)

    def _about(self, host: dict[str, Any], name: str = "") -> dict[str, Any]:
        return {"type": "docker", "service": host["service_id"], "id": f"{host['id']}/{name}" if name else host["id"], "name": name or host["name"]}

    def _tell(self, service: dict[str, Any], host: dict[str, Any], found: list[dict[str, str]], bad: bool) -> None:
        if len(found) > MERGE_ABOVE:
            self._notify(host, f"{host['name']} 有 {len(found)} 个容器{'出了问题' if bad else '恢复了'}", "、".join(item["name"] for item in found), bad)
            return
        for item in found:
            self._notify(host, f"{item['name']} {'出了问题' if bad else '恢复了'}", f"{host['name']}，{item['note']}", bad, item["name"])

    def _notify(self, host: dict[str, Any], title: str, body: str, alert: bool, name: str = "") -> None:
        service = self.hub.repository.service(host["service_id"])
        if not service or not service["enabled"]:
            return
        source = self.hub.repository.ensure_source(service_source_id(service["id"]), service["kind"], service["name"])
        try:
            self.notices.receive(source, title, body, alert=alert, about=self._about(host, name))
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：title=%s", title)

    # ---------- 操作 ----------

    def order(self, host: dict[str, Any], container: str, action: str, batch: str = "", state: str = "queued") -> dict[str, Any]:
        """排一个操作，返回它的编号。"""

        with self.lock:
            now = int(self.clock())
            if action != "logs":
                if host["down"] or now - host["last_at"] > QUIET_SECONDS:
                    raise ServiceError("这台机器没有连上，请看看上面的小程序")
                if any(task["host_id"] == host["id"] and task["container"] == container for task in self.store.active()):
                    raise ValueError("上一个操作还没做完")
            row = next((row for row in self.store.containers(host["id"]) if row["name"] == container), None)
            task_id = secrets.token_urlsafe(12)
            self.store.run(
                "INSERT INTO docker_tasks (id, service_id, host_id, container, action, state, batch, old_version, created_at, updated_at) "
                "VALUES (:id, :service, :host, :container, :action, :state, :batch, :version, :now, :now)",
                id=task_id, service=host["service_id"], host=host["id"], container=container, action=action, state=state, batch=batch,
                version=str(row["body"].get("version") or "") if row else "", now=now,
            )
        self.waiting.add(host["id"])
        return self.store.task(task_id) or {}

    def claim(self, host_id: str) -> dict[str, Any] | None:
        """领取这台机器的下一个操作。"""

        with self.lock:
            for key, item in self.reading.items():
                if item["host"] == host_id and not item["picked"]:
                    item["picked"] = True
                    return {"id": key, "action": "logs", "container": item["container"], "lines": item["lines"]}
            now = int(self.clock())
            for row in self.store.all("SELECT * FROM docker_tasks WHERE host_id = :id AND state = 'queued' ORDER BY created_at, rowid", id=host_id):
                if now - row["updated_at"] > PICK_SECONDS:
                    self._fail(row, "这台机器没有回应，已取消")
                    continue
                self.store.run("UPDATE docker_tasks SET state = 'running', updated_at = :now WHERE id = :id", now=now, id=row["id"])
                return {"id": row["id"], "action": row["action"], "container": row["container"]}
            return None

    async def poll(self, host_id: str, seconds: float, gone: Callable[[], Awaitable[bool]]) -> dict[str, Any] | None:
        """等到有操作或超时；等待时不占用线程，机器再多也不影响 App。"""

        until = time.monotonic() + seconds
        self.waiting.add(host_id)
        while True:
            # 断开后不能再领，否则操作会丢掉。
            if host_id in self.waiting and not await gone():
                self.waiting.discard(host_id)
                if found := await run_in_threadpool(self.claim, host_id):
                    # 可能还有下一个。
                    self.waiting.add(host_id)
                    return found
            if time.monotonic() >= until:
                return None
            await asyncio.sleep(self.POLL_STEP)

    def result(self, host: dict[str, Any], task_id: str, body: dict[str, Any]) -> None:
        """小程序回报进度或结果。"""

        if item := self.reading.get(task_id):
            if item["host"] == host["id"]:
                item |= {"lines_found": body.get("lines"), "error": str(body.get("error") or "")}
                item["done"].set()
            return
        task = self.store.task(task_id)
        if not task or task["host_id"] != host["id"]:
            raise LookupError("没有这个操作")
        now, state = int(self.clock()), body.get("state")
        if state == "running":
            steps = [step for step in json.loads(task["steps"]) if step["step"] != body.get("step")]
            steps.append({"step": str(body.get("step") or "")[:20], "at": now})
            self.store.run("UPDATE docker_tasks SET steps = :steps, updated_at = :now WHERE id = :id AND state IN ('queued', 'running')",
                           steps=json.dumps(steps), now=now, id=task_id)
            return
        # 更新 Norhaven 自己时会断开一阵，超时作废后才到的结果仍然以它为准。
        if task["state"] == "done" or (task["state"] == "failed" and not task["expired"]):
            return
        if state == "failed":
            restored = body.get("restored")
            note = "" if restored is None or task["action"] != "update" else "已换回旧版本" if restored else "旧版本也没有启动，请到机器上看看"
            self._fail(task, str(body.get("error") or "没有成功")[:300], note)
            return
        self.store.run("UPDATE docker_tasks SET state = 'done', expired = 0, error = '', note = :note, new_version = :version, updated_at = :now WHERE id = :id",
                       note="" if body.get("changed", True) else "已经是最新的", version=str(body.get("version") or "")[:40], now=now, id=task_id)
        self._next(task)

    def _fail(self, task: dict[str, Any], error: str, note: str = "", expired: bool = False) -> None:
        self.store.run("UPDATE docker_tasks SET state = 'failed', error = :error, note = :note, expired = :expired, updated_at = :now WHERE id = :id",
                       error=error, note=note, expired=int(expired), now=int(self.clock()), id=task["id"])
        self.hub.repository.add_action(task["service_id"], ACTIONS.get(task["action"], "检查新版本"), task["container"], f"{error}{f'，{note}' if note else ''}")
        if task["batch"]:
            self.store.run("UPDATE docker_tasks SET state = 'failed', error = '前面的没有成功，已停下', updated_at = :now WHERE batch = :batch AND state = 'waiting'",
                           now=int(self.clock()), batch=task["batch"])
        if task["action"] == "update":
            rows = self.store.all("SELECT * FROM docker_hosts WHERE id = :id AND removed = 0", id=task["host_id"])
            if rows:
                self._notify(rows[0], f"{task['container']} 没有更新成功", f"{rows[0]['name']}，{error}{f'。{note}。' if note else ''}", True, task["container"])

    def _next(self, task: dict[str, Any]) -> None:
        """全部更新时一个一个来。"""

        if not task["batch"]:
            return
        rows = self.store.all("SELECT * FROM docker_tasks WHERE batch = :batch AND state = 'waiting' ORDER BY created_at, rowid LIMIT 1", batch=task["batch"])
        if rows:
            self.store.run("UPDATE docker_tasks SET state = 'queued', updated_at = :now WHERE id = :id", now=int(self.clock()), id=rows[0]["id"])
            self.waiting.add(rows[0]["host_id"])

    def read_logs(self, host: dict[str, Any], container: str, lines: int) -> dict[str, Any]:
        """现在去机器上读日志，读到后直接返回，不保存。"""

        if self.clock() - host["last_at"] > QUIET_SECONDS:
            raise ServiceError("这台机器没有连上，读不到日志")
        key = f"log-{secrets.token_urlsafe(12)}"
        item = self.reading[key] = {"host": host["id"], "container": container, "lines": lines, "picked": False, "done": threading.Event(), "lines_found": None, "error": ""}
        self.waiting.add(host["id"])
        try:
            if not item["done"].wait(LOG_WAIT_SECONDS):
                raise ServiceError("这台机器没有及时回应")
        finally:
            self.reading.pop(key, None)
        if item["error"]:
            raise ServiceError(item["error"])
        found = [line for line in item["lines_found"] or [] if isinstance(line, dict)]
        return {"lines": [{"at": str(line.get("at") or ""), "error": bool(line.get("error")), "text": str(line.get("text") or "")[:500]} for line in found]}

    # ---------- 定时 ----------

    def check(self) -> None:
        """找出很久没来的机器和没有结果的操作。"""

        now = int(self.clock())
        for service in self.hub.repository.services():
            if service["kind"] != DockerClient.kind or not service["enabled"]:
                continue
            for host in self.store.hosts(service["id"]):
                if host["last_at"] and not host["down"] and now - host["last_at"] > QUIET_SECONDS:
                    self.store.run("UPDATE docker_hosts SET down = 1 WHERE id = :id", id=host["id"])
                    self.hub.statuses.pop(service["id"], None)
                    title, body = f"{host['name']} 的容器小程序连不上", "可能是那台机器关机或断网。"
                    if not self.hold("docker", f"{service['id']}/{host['id']}", host["name"], title, body, self._about(host)):
                        self._notify(host, title, body, True)
        for task in self.store.active():
            spent = now - task["updated_at"]
            if task["state"] == "queued" and spent > PICK_SECONDS:
                self._fail(task, "这台机器没有回应，已取消")
            elif task["state"] == "running" and spent > WAIT_SECONDS.get(task["action"], WAIT_DEFAULT):
                self._fail(task, "没有等到结果，请看看容器现在的状态", expired=True)
        if now - self.cleaned > 86400:
            self.cleaned = now
            self.store.run("DELETE FROM docker_hours WHERE hour < :hour", hour=now // 3600 - KEEP_HOURS)
            self.store.run("DELETE FROM docker_tasks WHERE updated_at < :at", at=now - KEEP_TASKS)
            self.store.run("DELETE FROM docker_hosts WHERE removed > 0 AND removed < :at", at=now - KEEP_REMOVED)


class DockerClient(Outside):
    """容器管理。没有外面的服务，内容由各台机器上的小程序送来；做成模块的样子，添加、停用和移除与其他模块一致。"""

    kind = "docker"
    label = "容器"
    RULES = [
        Rule("GET", "containers"),
        Rule("GET", "hosts/{name}/containers/{name}"),
        Rule("GET", "hosts/{name}/containers/{name}/logs", query=frozenset({"lines"}), slow=True),
        *(Rule("POST", f"hosts/{{name}}/containers/{{name}}/{action}", label) for action, label in ACTIONS.items()),
        Rule("POST", "update-all", "更新全部容器"),
        Rule("GET", "tasks/{name}"),
        Rule("POST", "check"),
        Rule("POST", "hosts", "添加机器"),
        Rule("PUT", "hosts/{name}", "修改机器"),
        Rule("POST", "hosts/{name}/token", "重新生成安装命令"),
        Rule("DELETE", "hosts/{name}", "移除机器"),
    ]

    def __init__(self, base_url: str, secret: dict[str, Any] | None = None, save: Callable[[dict[str, Any]], None] = lambda _secret: None,
                 service: DockerService | None = None) -> None:
        """初始化；所属的模块由 HubService 填在 service_id 里。"""

        super().__init__(base_url, secret, save)
        self.docker = service or docker_service
        self.store = self.docker.store

    def sign_in(self, form: dict[str, str]) -> None:
        """不需要登录。"""

        self.secret = {}

    # ---------- 概况 ----------

    def _rows(self) -> list[tuple[dict[str, Any], list[dict[str, Any]]]]:
        return [(host, self.store.containers(host["id"])) for host in self.store.hosts(self.service_id)]

    def overview(self) -> dict[str, Any]:
        """有几个容器、几个停了，以及出问题的。"""

        found = self._rows()
        rows = [(host, row) for host, items in found for row in items]
        running = sum(row["body"]["state"] == "running" for _, row in rows)
        updates = sum(row["body"].get("update") is True for _, row in rows)
        # 自己已经提醒过，不再提醒一次。
        issues = [
            {**issue(f"down-{host['id']}", f"{host['name']} 的小程序连不上", "", "hosts", True), "told": True} for host, _ in found if host["down"]
        ] + [
            {**issue(f"{row['trouble']}-{host['id']}-{row['name']}-{row['since']}", f"{row['name']} 出了问题", f"{host['name']}，{row['note']}",
                     f"hosts/{host['id']}/containers/{row['name']}", True), "told": True}
            for host, row in rows if row["trouble"] and not host["down"]
        ]
        shown = "还没有机器" if not found else f"{len(rows)} 个容器" + (f" · {len(rows) - running} 个停了" if running < len(rows) else "") + (f" · {updates} 个可更新" if updates else "")
        return {"summary": shown, "issues": issues, "counts": {"total": len(rows), "running": running, "stopped": len(rows) - running, "updates": updates, "hosts": len(found)}}

    def linkables(self) -> list[dict[str, Any]]:
        """装了小程序的机器，可以关联到服务器。"""

        return [
            {"kind": "docker", "target": host["id"], "name": host["name"], "note": f"{len(rows)} 个容器", "value": "连不上" if host["down"] else "",
             "state": "bad" if host["down"] else "ok", "host": ""}
            for host, rows in self._rows()
        ]

    # ---------- App 的操作 ----------

    def guard(self, rule: Rule, segments: list[str], body: Any, hosts: set[str]) -> str:
        """返回容器或机器的名称，用于操作记录。"""

        if rule.path == "hosts":
            return str((body or {}).get("name") or "")
        if rule.path == "update-all":
            return ""
        host = self.store.host(self.service_id, segments[1])
        return f"{segments[3]}（{host['name']}）" if len(segments) > 3 else host["name"]

    def send(self, rule: Rule, segments: list[str], query: dict[str, str], body: Any) -> Any:
        """执行 App 发来的操作。"""

        body = body or {}
        if rule.path == "containers":
            return self._list()
        if rule.path == "update-all":
            return self._update_all(body)
        if rule.path == "check":
            return {"tasks": [self.docker.order(host, "", "check")["id"] for host in self.store.hosts(self.service_id) if self._idle(host)]}
        if segments[0] == "tasks":
            task = self.store.task(segments[1])
            if not task or task["service_id"] != self.service_id:
                raise LookupError("没有找到这个操作")
            return self._task(task)
        if rule.path == "hosts":
            return self.docker.add_host(self.service_id, self._name(body), self._allow(body))
        host = self.store.host(self.service_id, segments[1])
        if len(segments) == 2:
            if rule.method == "DELETE":
                self.docker.remove_host(host)
            else:
                self.store.run("UPDATE docker_hosts SET name = :name WHERE id = :id", name=self._name(body), id=host["id"])
            return {"success": True}
        if segments[2] == "token":
            return self.docker.renew(host, self._allow(body))
        row = next((row for row in self.store.containers(host["id"]) if row["name"] == segments[3]), None)
        if not row:
            raise LookupError("这个容器已经不在了")
        if len(segments) == 4:
            return self._detail(host, row)
        if segments[4] == "logs":
            lines = query.get("lines", "")
            return self.docker.read_logs(host, row["name"], min(int(lines), 500) if lines.isascii() and lines.isdigit() else LOG_LINES)
        self._check_allowed(host, row, segments[4])
        return self._task(self.docker.order(host, row["name"], segments[4]))

    def _idle(self, host: dict[str, Any]) -> bool:
        busy = {(task["host_id"], task["container"]) for task in self.store.active()}
        return bool(host["last_at"]) and not host["down"] and (host["id"], "") not in busy

    @staticmethod
    def _name(body: dict[str, Any]) -> str:
        name = str(body.get("name") or "").strip()[:40]
        if not name:
            raise ValueError("请填写名称")
        return name

    @staticmethod
    def _allow(body: dict[str, Any]) -> list[str]:
        return [name for name in ALLOWED if name in (body.get("allow") or [])]

    @staticmethod
    def _check_allowed(host: dict[str, Any], row: dict[str, Any], action: str) -> None:
        """小程序自己也会检查，这里先说清楚原因。"""

        need = "update" if action == "update" else "restart"
        if need not in host["allow"].split(","):
            raise ValueError("安装时没有允许这个操作，要用的话请重新生成安装命令")
        role = row["body"].get("role")
        if role == "agent" and action != "update":
            raise ValueError("这是小程序自己，不能在这里停止")
        if role == "server" and action == "stop":
            raise ValueError("停掉 Norhaven 后，App 就连不上了")
        if action == "update" and row["body"].get("blocked"):
            raise ValueError(f"不能在这里更新：{row['body']['blocked']}")

    def _update_all(self, body: dict[str, Any]) -> dict[str, Any]:
        """只更新 App 里列出来的那些，避免多更新了刚出现的。"""

        wanted = {str(item) for item in body.get("items") or []}
        found = []
        for host, rows in self._rows():
            for row in rows:
                if f"{host['id']}/{row['name']}" in wanted and row["body"].get("update") is True:
                    self._check_allowed(host, row, "update")
                    # Norhaven 和小程序自己放在最后，免得中途断开。
                    found.append(({"": 0, "server": 1, "agent": 2}.get(row["body"].get("role") or "", 0), host, row["name"]))
        if not found:
            raise ValueError("没有可以更新的")
        batch = secrets.token_urlsafe(8)
        found.sort(key=lambda item: item[0])
        tasks = [self.docker.order(host, name, "update", batch, "waiting" if index else "queued") for index, (_, host, name) in enumerate(found)]
        return {"tasks": [self._task(task) for task in tasks]}

    # ---------- 返回给 App 的内容 ----------

    def _host(self, host: dict[str, Any]) -> dict[str, Any]:
        now = int(self.docker.clock())
        return {
            "id": host["id"], "name": host["name"], "version": host["version"], "allow": [name for name in host["allow"].split(",") if name],
            "ago": max(0, now - host["last_at"]) if host["last_at"] else None, "down": bool(host["down"]),
        }

    def _public(self, host: dict[str, Any], row: dict[str, Any], busy: dict[tuple[str, str], str]) -> dict[str, Any]:
        body, now = row["body"], int(self.docker.clock())
        source = str(body.get("source") or "")
        return {
            **{key: body.get(key) for key in ("image", "state", "health", "exitCode", "startedAt", "finishedAt", "cpu", "memory", "ports", "project", "version", "blocked", "role", "policy")},
            "host": host["id"], "hostName": host["name"], "name": row["name"], "update": body.get("update") is True, "updateNote": body.get("note") or "",
            "source": source if SOURCE.fullmatch(source) else "", "trouble": row["trouble"], "note": row["note"],
            "seconds": max(0, now - row["since"]) if row["trouble"] else None, "task": busy.get((host["id"], row["name"]), ""),
        }

    def _task(self, task: dict[str, Any]) -> dict[str, Any]:
        now = int(self.docker.clock())
        names = {host["id"]: host["name"] for host in self.store.hosts(self.service_id)}
        return {
            "id": task["id"], "host": task["host_id"], "hostName": names.get(task["host_id"], ""), "container": task["container"], "action": task["action"], "state": task["state"],
            "steps": json.loads(task["steps"]), "error": task["error"], "note": task["note"], "oldVersion": task["old_version"], "newVersion": task["new_version"],
            "at": task["created_at"], "ago": max(0, now - task["updated_at"]), "batch": task["batch"],
        }

    def _busy(self) -> dict[tuple[str, str], str]:
        return {(task["host_id"], task["container"]): task["id"] for task in self.store.active() if task["service_id"] == self.service_id}

    def _list(self) -> dict[str, Any]:
        found, busy = self._rows(), self._busy()
        tasks = self.store.all("SELECT * FROM docker_tasks WHERE service_id = :id AND action != 'check' ORDER BY created_at DESC, rowid DESC LIMIT 20", id=self.service_id)
        return {
            "hosts": [{**self._host(host), "total": len(rows)} for host, rows in found],
            "containers": [self._public(host, row, busy) for host, rows in found for row in rows],
            "tasks": [self._task(task) for task in tasks],
        }

    def _detail(self, host: dict[str, Any], row: dict[str, Any]) -> dict[str, Any]:
        now = int(self.docker.clock()) // 3600
        hours = {item["hour"]: item["memory"] for item in self.store.all(
            "SELECT * FROM docker_hours WHERE host_id = :host AND name = :name AND hour > :since", host=host["id"], name=row["name"], since=now - 24)}
        tasks = self.store.all("SELECT * FROM docker_tasks WHERE host_id = :host AND container = :name ORDER BY created_at DESC, rowid DESC LIMIT 5", host=host["id"], name=row["name"])
        return {
            **self._public(host, row, self._busy()), "allow": self._host(host)["allow"], "down": bool(host["down"]),
            "hours": [hours.get(now - 23 + index) for index in range(24)], "tasks": [self._task(task) for task in tasks],
        }


docker_service = DockerService()
hub_service.kinds[DockerClient.kind] = DockerClient
