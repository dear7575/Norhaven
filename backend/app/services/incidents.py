import json
import logging
import threading
import time
from collections.abc import Callable
from typing import Any

from sqlalchemy import text

from app.db.hub_repository import service_source_id
from app.services.bot_menu import BotMenus, bot_menus
from app.services.docker import DockerService, docker_service
from app.services.hub import HubMonitor, HubService, hub_monitor, hub_service
from app.services.links import LinkService, link_service
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.sites import SiteMonitor, site_monitor


logger = logging.getLogger(__name__)
# 服务器还在线时过一会儿再看一次，仍然在线就单独提醒。
AGAIN_SECONDS = 30
# 读不到服务器状态时，最多等这么久。
LONGEST_SECONDS = 90
# 服务器恢复后，上面的东西要一点时间才能起来。
BACK_SECONDS = 180
KEEP_SECONDS = 90 * 86400
PLACES_SECONDS = 600
KINDS = {"site": "网址", "script": "脚本", "docker": "容器小程序"}


class IncidentService:
    """告警合并：一台服务器离线时，它上面的网址、脚本跟着出问题，合成一条说；恢复时也只说一次。

    只看用户确认过的关联；没有关联到服务器的照常单独提醒。等待中的内容存在数据库里，重启后接着处理。
    """

    TICK_SECONDS = 3

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service, links: LinkService = link_service,
                 menus: BotMenus = bot_menus, clock: Callable[[], float] = time.time) -> None:
        """初始化告警合并。"""

        self.hub = hub
        self.alerts = hub.alerts
        self.notices = notices
        self.links = links
        self.menus = menus
        self.clock = clock
        self.engine = hub.repository.engine
        self.places: dict[str, str] = {}
        self.placed_at = float("-inf")
        self.lock = threading.RLock()
        self.stop_event = threading.Event()
        self.thread: threading.Thread | None = None

    def wire(self, monitor: HubMonitor, sites: SiteMonitor, docker: DockerService) -> None:
        """接到各处的提醒上。"""

        self.alerts = monitor.alerts
        monitor.alerts.incidents = self
        for one in (monitor, sites, docker):
            one.hold, one.over = self.hold, self.over

    def start(self) -> None:
        """启动后台处理。"""

        self.stop_event.clear()
        self.thread = threading.Thread(target=self._run_loop, name="incidents", daemon=True)
        self.thread.start()

    def shutdown(self) -> None:
        """停止后台处理。"""

        self.stop_event.set()
        if self.thread:
            self.thread.join(timeout=2)

    def _run_loop(self) -> None:
        while not self.stop_event.wait(self.TICK_SECONDS):
            try:
                self.step()
            except Exception as exc:
                logger.exception("合并告警出错：%s", exc)

    def _all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def _run(self, statement: str, **values: Any) -> int:
        with self.engine.begin() as connection:
            result = connection.execute(text(statement), values)
            return result.lastrowid if statement.startswith("INSERT") else result.rowcount

    # ---------- 在哪台服务器上 ----------

    def refresh(self) -> None:
        """定时记下各个内容在哪台服务器上，出问题时那台服务器多半已经读不到了。"""

        if self.clock() - self.placed_at < PLACES_SECONDS:
            return
        self._place()
        self._run("DELETE FROM incident_items WHERE started < :at AND state = 'over'", at=int(self.clock()) - KEEP_SECONDS)
        self._run("DELETE FROM incidents WHERE closed = 1 AND started < :at", at=int(self.clock()) - KEEP_SECONDS)

    def _place(self) -> None:
        self.placed_at = self.clock()
        self.places = {item["id"]: item["node"] for item in self.links.everything()["objects"] if item["node"]}

    def node_of(self, key: str) -> str:
        """这个内容在哪台服务器上，不知道时为空。"""

        saved = self.links.saved()
        if key in saved:
            return saved[key]
        if self.placed_at == float("-inf"):
            self._place()
        return self.places.get(key, "")

    def _komari(self, node: str) -> tuple[dict[str, Any], str] | None:
        """能用来判断的服务器；关掉了离线提醒或正在暂停的不算，否则合并后就没有提醒了。"""

        service_id, _, node_id = node.partition("/")
        service = self.hub.repository.service(service_id)
        if not service or service["kind"] != "komari" or not service["enabled"] or not self.alerts.watching(service_id, node_id):
            return None
        return service, node_id

    def _open(self, node: str) -> dict[str, Any] | None:
        service_id, _, node_id = node.partition("/")
        rows = self._all("SELECT * FROM incidents WHERE service_id = :service AND node_id = :node AND closed = 0 ORDER BY id DESC LIMIT 1", service=service_id, node=node_id)
        return rows[0] if rows else None

    # ---------- 各处来问 ----------

    def hold(self, kind: str, key: str, name: str, title: str, body: str, about: dict[str, Any] | None) -> bool:
        """这个内容连不上了；返回 True 表示由这里处理，先不要提醒。"""

        node = self.node_of(key)
        if not node or not self._komari(node):
            return False
        with self.lock:
            now, found = int(self.clock()), self._open(node)
            if self._all("SELECT id FROM incident_items WHERE object = :key AND state IN ('waiting', 'joined')", key=key):
                return True
            self._run("DELETE FROM incident_items WHERE object = :key AND state = 'sent'", key=key)
            self._run(
                "INSERT INTO incident_items (incident_id, node, kind, object, name, title, note, about, state, started, next_at) "
                "VALUES (:incident, :node, :kind, :object, :name, :title, :note, :about, :state, :now, :now)",
                incident=found["id"] if found else None, node=node, kind=kind, object=key, name=name, title=title, note=body,
                about=json.dumps(about, ensure_ascii=False) if about else None, state="joined" if found else "waiting", now=now,
            )
        return True

    def over(self, kind: str, key: str) -> bool:
        """这个内容恢复了；返回 True 表示不用单独说。"""

        with self.lock:
            rows = self._all("SELECT * FROM incident_items WHERE object = :key AND kind = :kind AND state != 'over'", key=key, kind=kind)
            if not rows:
                return False
            self._run("UPDATE incident_items SET state = 'over', ended = :now WHERE object = :key AND state != 'over'", now=int(self.clock()), key=key)
            # 单独提醒过、又没有并进来的，恢复时也要单独说。
            return any(row["state"] != "sent" for row in rows)

    def opened(self, service: dict[str, Any], node: dict[str, Any], since: int) -> tuple[int, str]:
        """服务器离线了，返回编号和“影响 3 个网址”这样的说明。"""

        with self.lock:
            key, now = f"{service['id']}/{node['id']}", int(self.clock())
            found = self._open(key)
            if found and found["ended"]:
                # 刚恢复又断开，没恢复的并到新的里。
                self._run("UPDATE incidents SET closed = 1 WHERE id = :id", id=found["id"])
                found = None
            incident = found["id"] if found else self._run(
                "INSERT INTO incidents (service_id, node_id, name, started, told) VALUES (:service, :node, :name, :since, :now)",
                service=service["id"], node=node["id"], name=node["name"], since=since, now=now)
            # 先单独提醒过的也算进来，恢复时就只说一次。
            self._run("UPDATE incident_items SET incident_id = :id, state = 'joined' WHERE node = :node AND state IN ('waiting', 'joined', 'sent')", id=incident, node=key)
            rows = self._all("SELECT * FROM incident_items WHERE incident_id = :id AND state = 'joined' ORDER BY id", id=incident)
        return incident, self._affected(rows)

    @staticmethod
    def _affected(rows: list[dict[str, Any]]) -> str:
        counts = {label: sum(row["kind"] == kind for row in rows) for kind, label in KINDS.items() if kind != "docker"}
        shown = "、".join(f"{count} 个{label}" for label, count in counts.items() if count)
        return f"影响 {shown}" if shown else ""

    def ended(self, service: dict[str, Any], node_id: str) -> int | None:
        """服务器恢复在线，返回编号；上面的内容再等一会儿，还没恢复的单独说。"""

        with self.lock:
            found = self._open(f"{service['id']}/{node_id}")
            if not found:
                return None
            if not found["ended"]:
                self._run("UPDATE incidents SET ended = :now WHERE id = :id", now=int(self.clock()), id=found["id"])
            return found["id"]

    # ---------- 后台处理 ----------

    def step(self) -> None:
        """看看等待中的该怎么处理。"""

        now = int(self.clock())
        waiting: dict[str, list[dict[str, Any]]] = {}
        for row in self._all("SELECT * FROM incident_items WHERE state = 'waiting' ORDER BY id"):
            waiting.setdefault(row["node"], []).append(row)
        for node, rows in waiting.items():
            if any(row["next_at"] <= now for row in rows):
                self._decide(node, rows, now)
        for found in self._all("SELECT * FROM incidents WHERE closed = 0"):
            if found["ended"]:
                if now - found["ended"] >= BACK_SECONDS:
                    self._finish(found)
            elif not self.alerts.is_offline(found["service_id"], found["node_id"]) and now - found["told"] > self.TICK_SECONDS:
                # 关掉了规则，或者节点被删除，不会再有恢复的消息。
                self._run("UPDATE incidents SET ended = :now WHERE id = :id AND ended IS NULL", now=now, id=found["id"])

    def _decide(self, node: str, rows: list[dict[str, Any]], now: int) -> None:
        komari = self._komari(node)
        state = None
        if komari:
            service, node_id = komari
            found = self.hub.watch(service, fresh=True)
            state = next((item for item in found["nodes"] if item["id"] == node_id), None) if found["state"] != "down" else None
            if state and not state["online"]:
                self.alerts.confirm_offline(service, state)
                return
        for row in rows:
            if row["next_at"] > now:
                continue
            spent = now - row["started"]
            # 在线的看两次；读不到的多等一会儿。
            if komari and spent < (AGAIN_SECONDS if state else LONGEST_SECONDS):
                self._run("UPDATE incident_items SET next_at = :at WHERE id = :id AND state = 'waiting'", at=now + AGAIN_SECONDS, id=row["id"])
            else:
                self._alone(row, "waiting")

    def _alone(self, row: dict[str, Any], state: str) -> None:
        """单独提醒；已经恢复或不用管了的不说。"""

        with self.lock:
            still = self._still(row)
            if not self._run("UPDATE incident_items SET state = :new, incident_id = CASE WHEN :new = 'sent' THEN NULL ELSE incident_id END, ended = :ended "
                             "WHERE id = :id AND state = :old", new="sent" if still else "over", ended=None if still else int(self.clock()), id=row["id"], old=state):
                return
        source = self._source(row) if still else None
        if source:
            try:
                self.notices.receive(source, row["title"], row["note"], alert=True, about=json.loads(row["about"]) if row["about"] else None)
            except NoticeRateError:
                logger.warning("通知过于频繁，已跳过：title=%s", row["title"])

    def _source(self, row: dict[str, Any]) -> dict[str, Any] | None:
        owner, _, target = row["object"].partition("/")
        if row["kind"] == "script":
            return self.notices.repository.source(target)
        service = self.hub.repository.service(owner)
        return self.hub.repository.ensure_source(service_source_id(owner), service["kind"], service["name"]) if service and service["enabled"] else None

    def _still(self, row: dict[str, Any]) -> bool:
        owner, _, target = row["object"].partition("/")
        if row["kind"] == "site":
            return bool(self._all("SELECT id FROM sites WHERE id = :id AND service_id = :service AND state = 'down' AND enabled = 1", id=int(target), service=owner))
        if row["kind"] == "docker":
            return bool(self._all("SELECT id FROM docker_hosts WHERE id = :id AND down = 1 AND removed = 0", id=target))
        source = self.notices.repository.source(target)
        return bool(source and source["menu"] and source["enabled"] and not self.menus.online(target))

    def _finish(self, found: dict[str, Any]) -> None:
        for row in self._all("SELECT * FROM incident_items WHERE incident_id = :id AND state = 'joined'", id=found["id"]):
            self._alone(row, "joined")
        self._run("UPDATE incidents SET closed = 1 WHERE id = :id", id=found["id"])

    # ---------- 给 App 看 ----------

    def describe(self, incident_id: int) -> dict[str, Any]:
        """一次离线的经过和受影响的内容。"""

        rows = self._all("SELECT * FROM incidents WHERE id = :id", id=incident_id)
        if not rows:
            raise LookupError("这条记录已经清理")
        found, now = rows[0], int(self.clock())
        items = self._all("SELECT * FROM incident_items WHERE incident_id = :id ORDER BY started, id", id=incident_id)
        return {
            "id": found["id"], "service": found["service_id"], "node": found["node_id"], "name": found["name"], "started": found["started"], "told": found["told"],
            "ended": found["ended"], "seconds": max(0, (found["ended"] or now) - found["started"]),
            "items": [
                {"kind": row["kind"], "id": row["object"], "name": row["name"], "note": row["note"], "started": row["started"], "ended": row["ended"],
                 "about": json.loads(row["about"]) if row["about"] else None}
                for row in items
            ],
        }


incident_service = IncidentService()
incident_service.wire(hub_monitor, site_monitor, docker_service)
