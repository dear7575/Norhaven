import base64
import json
import logging
from datetime import datetime, timedelta, timezone
from typing import Any

from websockets.sync.client import connect

from app.services.hub import HubService, account_of
from app.services.mail_files import MailFiles
from app.services.mail_watcher import MERGE_ABOVE, MailWatcher
from app.services.mailpit import MailpitClient, recipients
from app.services.notices import NoticeService
from app.services.outside import LoginRequired, ServiceError, parse_time


logger = logging.getLogger(__name__)
# 一次看最近这么多封。
RECENT = 50
# 几乎同时到达的邮件，先后顺序可能与时间不一致，往前多看几秒；已经提醒过的不会重复。
OVERLAP = timedelta(seconds=10)
SETTLED = timedelta(hours=1)


class MailpitWatcher(MailWatcher):
    """通过 Mailpit 的实时连接得知新邮件。"""

    kind = MailpitClient.kind

    def __init__(self, service_id: str, hub: HubService, notices: NoticeService, opener: Any = connect) -> None:
        """初始化；[opener] 用来建立实时连接。"""

        super().__init__(service_id, hub, notices)
        self.opener = opener
        self.files = MailFiles(hub, notices)

    def listen(self, service: dict[str, Any]) -> None:
        """保持与 Mailpit 的实时连接。"""

        secret = account_of(service) or {}
        token = base64.b64encode(f"{secret.get('account') or ''}:{secret.get('password') or ''}".encode()).decode()
        with self.opener(
            f"ws{service['base_url'].removeprefix('http')}/api/events",
            additional_headers={"Authorization": f"Basic {token}"} if secret.get("account") else None,
            proxy=None, open_timeout=10, max_size=2**20,
        ) as socket:
            # 连上之前到达的邮件。
            self.check()
            idle = 0
            while not self.stop_event.is_set():
                try:
                    message = json.loads(socket.recv(timeout=1))
                except TimeoutError:
                    idle += 1
                    if idle >= self.CHECK_SECONDS:
                        idle = 0
                        self.check()
                    continue
                if isinstance(message, dict) and message.get("Type") == "new":
                    self.check()

    def check(self) -> None:
        """找出还没提醒过的邮件。第一次只记下位置，已有的邮件不提醒。"""

        repository = self.hub.repository
        service = self.service()
        if not service:
            return
        client = self.hub.outside(service)
        rows = [(at, row) for row in client.recent(RECENT) if (at := parse_time(row.get("Created")))]
        newest = max((at for at, _ in rows), default=None)
        seen = parse_time(service["seen"]) if service["seen"] else None
        if seen is None:
            # 还没有邮件时记下很早的时间，这样第一封也会提醒。
            repository.set_seen(self.service_id, service["base_url"], newest.isoformat() if newest else "2000-01-01T00:00:00+00:00")
            return
        source = self.source(service)
        fresh = [row for at, row in sorted(rows, key=lambda one: one[0]) if at > seen and not repository.has_mail_notice(source["id"], str(row["ID"]))]
        if fresh:
            self.hub.statuses.pop(self.service_id, None)
            self.files.arrived(client, fresh)
        if len(fresh) > MERGE_ABOVE:
            self.remind_many(source, len(fresh), [str(row.get("Subject") or "") for row in reversed(fresh)])
        else:
            for row in fresh:
                self._remind(client, source, row)
        if newest:
            # 提醒记录过些天会清理，所以邮件放久了就直接以它的时间为准。
            settled = len(fresh) > MERGE_ABOVE or datetime.now(timezone.utc) - newest > SETTLED
            reached = newest if settled else newest - OVERLAP
            if reached > seen:
                repository.set_seen(self.service_id, service["base_url"], reached.isoformat())

    def _remind(self, client: MailpitClient, source: dict[str, Any], row: dict[str, Any]) -> None:
        try:
            code = client.full_code(row)
        except (ServiceError, LoginRequired, LookupError, ValueError) as exc:
            # 看不了全文也要提醒，验证码点开后再看。
            logger.info("没有读到邮件全文：%s", exc)
            code = client.code(row)
        shown = client.shown(row)
        to = "、".join(recipients(row)) or "未知地址"
        self.remind(source, str(row["ID"]), shown["from"]["name"] or "未知发件人", shown["subject"], to, code)
