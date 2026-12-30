import logging
import threading
from typing import Any

from app.services.clawemail_watcher import ClawEmailWatcher
from app.services.hub import HubService, account_of, hub_service
from app.services.mail_watcher import MailWatcher
from app.services.mailpit_watcher import MailpitWatcher
from app.services.notices import NoticeService, notice_service


logger = logging.getLogger(__name__)


class MailMonitor:
    """为每个启用的邮件模块各开一个监听，模块有变动时跟着调整。"""

    INTERVAL_SECONDS = 5

    def __init__(self, hub: HubService, watchers: dict[str, Any], notices: NoticeService = notice_service) -> None:
        """初始化监听；[watchers] 为各类模块对应的监听方式。"""

        self.hub = hub
        self.notices = notices
        self.kinds = watchers
        self.stop_event = threading.Event()
        self.thread: threading.Thread | None = None
        self.watchers: dict[str, tuple[tuple[str, str, str], MailWatcher]] = {}

    def start(self) -> None:
        """启动监听。"""

        self.stop_event.clear()
        self.thread = threading.Thread(target=self._run, name="mail-monitor", daemon=True)
        self.thread.start()

    def shutdown(self) -> None:
        """停止全部监听。"""

        self.stop_event.set()
        if self.thread:
            self.thread.join(timeout=2)
        for service_id in list(self.watchers):
            self._stop(service_id)

    def _run(self) -> None:
        while not self.stop_event.is_set():
            try:
                self.refresh()
            except Exception as exc:
                logger.exception("调整邮件监听出错：%s", exc)
            self.stop_event.wait(self.INTERVAL_SECONDS)

    def refresh(self) -> None:
        """按现在的模块列表开始或停止监听。"""

        wanted, kinds = {}, {}
        for service in self.hub.repository.services():
            if service["kind"] in self.kinds and service["enabled"]:
                secret = account_of(service) or {}
                wanted[service["id"]] = (service["base_url"], secret.get("account") or "", secret.get("password") or "")
                kinds[service["id"]] = service["kind"]
        for service_id, (key, _) in list(self.watchers.items()):
            if wanted.get(service_id) != key:
                self._stop(service_id)
        for service_id, key in wanted.items():
            if service_id not in self.watchers:
                watcher = self.kinds[kinds[service_id]](service_id, self.hub, self.notices)
                self.watchers[service_id] = (key, watcher)
                watcher.thread.start()

    def _stop(self, service_id: str) -> None:
        self.watchers.pop(service_id)[1].stop_event.set()


mail_monitor = MailMonitor(hub_service, {watcher.kind: watcher for watcher in (ClawEmailWatcher, MailpitWatcher)})
