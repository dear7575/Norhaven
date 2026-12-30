import logging
from collections.abc import Callable
from datetime import datetime, timedelta
from typing import Any

from app.db.settings_repository import SettingsRepository
from app.services.alerts import METRICS, size_text
from app.services.clock import due_today, local_zone
from app.services.hub import HubService, hub_service
from app.services.notices import NoticeRateError, NoticeService, notice_service


logger = logging.getLogger(__name__)
BRIEF_KEY, STATE_KEY, LAYOUT_KEY = "brief", "brief.state", "phone.layout"
DEFAULT = {"on": False, "at": "08:30", "skipQuiet": True}
# 到点时服务器没开，几小时内启动还会补发，再晚就不补了。
LATE_HOURS = 4
MAX_LINES = 6


class BriefService:
    """每天早上把要处理的事汇总成一条通知，只包含已添加的模块。"""

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service,
                 settings: SettingsRepository | None = None, now: Callable[..., datetime] = datetime.now) -> None:
        """初始化每日简报。"""

        self.hub = hub
        self.notices = notices
        self.settings = settings or SettingsRepository(hub.repository.engine)
        self.now = now

    def describe(self) -> dict[str, Any]:
        """现在的设置。"""

        return {**DEFAULT, **(self.settings.load(BRIEF_KEY) or {})}

    def save(self, on: bool, at: str, skip_quiet: bool) -> dict[str, Any]:
        """修改设置；今天的时间已经过了就从明天开始。"""

        self.settings.store(BRIEF_KEY, {"on": on, "at": at, "skipQuiet": skip_quiet})
        now = self.now(local_zone(self.settings))
        if on and due_today(now, at, ""):
            self.settings.store(STATE_KEY, {**(self.settings.load(STATE_KEY) or {}), "day": now.date().isoformat()})
        elif on:
            self.settings.store(STATE_KEY, {**(self.settings.load(STATE_KEY) or {}), "day": ""})
        return self.describe()

    def run_due(self) -> None:
        """到了时间就发，每天一次。"""

        found, now = self.describe(), self.now(local_zone(self.settings))
        state = self.settings.load(STATE_KEY) or {}
        if found["on"] and due_today(now, found["at"], state.get("day", ""), LATE_HOURS):
            self.settings.store(STATE_KEY, {**state, "day": now.date().isoformat()})
            self.send()

    def send(self, force: bool = False) -> None:
        """汇总并发送；没有要处理的事时按设置决定发不发。"""

        title, lines, busy = self.build(keep=not force)
        if not busy and self.describe()["skipQuiet"] and not force:
            return
        source = self.hub.repository.ensure_source("norhaven", "norhaven", "Norhaven")
        try:
            self.notices.receive(source, title, "\n".join(lines), alert=False, about={"type": "brief"})
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过每日简报")

    def build(self, keep: bool = True) -> tuple[str, list[str], bool]:
        """返回标题、内容和是否有要处理的事；[keep] 为真时记下今天的流量，明天用来比较。"""

        items = [item for item in self.hub.overview(fresh=True) if item["enabled"]]
        ignored = set((self.settings.load(LAYOUT_KEY) or {}).get("ignored") or [])
        names = {item["id"] for item in items}
        todo: list[str] = []
        for item in items:
            if item["state"] == "down" and f"down:{item['id']}:lost" not in ignored:
                todo.append(f"{item['name']} 连不上")
            elif item["state"] == "login" and f"down:{item['id']}:login" not in ignored:
                todo.append(f"{item['name']} 需要重新登录")
            todo += [issue["title"] for issue in item.get("issues") or [] if f"issue:{item['id']}:{issue['key']}" not in ignored]
        for row in self.hub.alerts.firing():
            # 与 App 里“需要处理”的编号一致，在手机上忽略过的不再提。
            key = f"node:{row['service']}:{row['node']}:" if row["metric"] == "offline" else f"alert:{row['service']}:{row['node']}:{row['metric']}"
            if row["service"] in names and not any(one.startswith(key) for one in ignored):
                todo.append(f"{row['name']} 离线" if row["metric"] == "offline" else f"{row['name']} {METRICS[row['metric']][0]} {row['value']}%")
        lines = todo[:MAX_LINES] + ([f"还有 {len(todo) - MAX_LINES} 件"] if len(todo) > MAX_LINES else [])
        facts = self._facts(items, keep)
        if facts:
            lines.append(" · ".join(facts))
        return (f"今天有 {len(todo)} 件事要处理" if todo else "今天没有要处理的事"), lines, bool(todo)

    def _facts(self, items: list[dict[str, Any]], keep: bool) -> list[str]:
        facts = []
        nodes = [(f"{item['id']}/{node['id']}", node) for item in items if item["kind"] == "komari" for node in item["nodes"]]
        if nodes:
            facts.append(f"{sum(node['online'] for _, node in nodes)} / {len(nodes)} 在线")
        state = self.settings.load(STATE_KEY) or {}
        today = self.now(local_zone(self.settings)).date()
        # 只和昨天的比，隔了几天的不能算“近一天”。
        before = (state.get("traffic") or {}) if state.get("trafficDay") == (today - timedelta(days=1)).isoformat() else {}
        totals = {key: node.get("trafficUp", 0) + node.get("trafficDown", 0) for key, node in nodes if node["online"]}
        # 到了新的流量周期，累计值会从头开始。
        used = sum(total - before[key] if total >= before[key] else total for key, total in totals.items() if key in before)
        if used:
            facts.append(f"近一天流量 {size_text(used)}")
        if keep and totals:
            self.settings.store(STATE_KEY, {**state, "traffic": totals, "trafficDay": today.isoformat()})
        mails = [(item.get("counts") or {}).get("unread") or 0 for item in items if item["kind"] in {"clawemail", "mailpit"} and item["state"] == "ok"]
        if mails:
            facts.append(f"{sum(mails)} 封未读" if sum(mails) else "没有未读邮件")
        return facts


brief_service = BriefService()
