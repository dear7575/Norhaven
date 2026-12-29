import logging
import time
from collections.abc import Callable
from email.utils import parseaddr
from typing import Any

import httpx

from app.db.hub_repository import service_source_id
from app.services.clawemail import ClawEmailClient
from app.services.hub import HubService
from app.services.mail_watcher import MERGE_ABOVE, MailWatcher
from app.services.notices import NoticeService
from app.services.outside import LoginRequired, ServiceError


logger = logging.getLogger(__name__)


class ClawEmailWatcher(MailWatcher):
    """通过 ClawEmail 的事件流得知新邮件。"""

    kind = ClawEmailClient.kind
    # ClawEmail 每 50 秒发一次心跳，超过这么久没有动静就当作断开。
    SILENCE_SECONDS = 90
    # 几封邮件前后脚到达时稍等一下，一起处理。
    SETTLE_SECONDS = 0.5

    def __init__(self, service_id: str, hub: HubService, notices: NoticeService, client_factory: Callable[..., httpx.Client] = httpx.Client) -> None:
        """初始化；[client_factory] 用来建立实时连接。"""

        super().__init__(service_id, hub, notices)
        self.client_factory = client_factory

    def listen(self, service: dict[str, Any]) -> None:
        """保持与 ClawEmail 的事件连接。"""

        timeout = httpx.Timeout(10, read=self.SILENCE_SECONDS)
        with (
            self.client_factory(timeout=timeout, follow_redirects=False, trust_env=False) as client,
            client.stream("GET", f"{service['base_url']}/api/events", headers=self.hub.outside(service).headers()) as stream,
        ):
            if stream.status_code == 401:
                raise LoginRequired("管理密码已更换，请重新填写")
            if stream.status_code != 200:
                raise ServiceError(f"没有连上实时通知（{stream.status_code}）")
            # 连上之前到达的邮件。
            self.check()
            checked = time.monotonic()
            for line in stream.iter_lines():
                if self.stop_event.is_set():
                    return
                if line.startswith("event: mail"):
                    self.stop_event.wait(self.SETTLE_SECONDS)
                elif not line.startswith(":") or time.monotonic() - checked < self.CHECK_SECONDS:
                    continue
                self.check()
                checked = time.monotonic()

    def check(self) -> None:
        """提醒新邮件，并收起在别处读过或删除的邮件的提醒。"""

        repository = self.hub.repository
        service = self.service()
        if not service:
            return
        seen = int(service["seen"]) if service["seen"].isdigit() else None
        source_id = service_source_id(self.service_id)
        pending = repository.unread_mails(source_id) if seen is not None else []
        found = self.hub.outside(service).news(seen, pending)
        latest, items = found["latest"], found.get("items") or []
        gone = [str(one) for one in found.get("gone") or []]
        if gone:
            self.notices.read_mails(source_id, gone)
        if seen is None or latest < seen:
            # 编号变小说明 ClawEmail 换过数据库，从现在的位置重新开始。
            repository.set_seen(self.service_id, service["base_url"], str(latest))
            return
        if items or gone:
            self.hub.statuses.pop(self.service_id, None)
        source = self.source(service)
        fresh = [one for one in items if not repository.has_mail_notice(source["id"], str(one["id"]))]
        total = int(found.get("total") or 0)
        if total > MERGE_ABOVE:
            if fresh:
                self.remind_many(source, total, [str(one.get("subject") or "") for one in reversed(fresh)])
        else:
            for one in fresh:
                name, address = parseaddr(str(one.get("source") or ""))
                self.remind(
                    source, str(one["id"]), name or address or str(one.get("source") or "") or "未知发件人", str(one.get("subject") or ""),
                    str(one.get("address") or one.get("mailbox_email") or "未知地址"), one.get("verification_code") or None,
                )
        if latest > seen:
            repository.set_seen(self.service_id, service["base_url"], str(latest))
