import logging
import threading
from typing import Any

from app.db.hub_repository import service_source_id
from app.services.hub import HubService
from app.services.notices import NoticeRateError, NoticeService
from app.services.outside import LoginRequired, ServiceError


logger = logging.getLogger(__name__)
# 断开期间收到的新邮件超过这么多时，合并成一条提醒。
MERGE_ABOVE = 5


class MailWatcher:
    """守着一个邮件模块，有新邮件就提醒；怎么连接、怎么找新邮件由各模块实现。"""

    kind = ""
    # 连不上实时通知时，隔这么久查一次。
    RETRY_SECONDS = 30
    # 连着的时候也定时核对，防止漏掉。
    CHECK_SECONDS = 300

    def __init__(self, service_id: str, hub: HubService, notices: NoticeService) -> None:
        """初始化监听线程，由 MailMonitor 启动。"""

        self.service_id = service_id
        self.hub = hub
        self.notices = notices
        self.stop_event = threading.Event()
        self.thread = threading.Thread(target=self._run, name="mail-watch", daemon=True)

    def listen(self, service: dict[str, Any]) -> None:
        """保持实时连接，有动静时调用 [check]；断开后返回或抛出异常。"""

        raise NotImplementedError

    def check(self) -> None:
        """找出还没提醒过的邮件。第一次只记下位置，已有的邮件不提醒。"""

        raise NotImplementedError

    def service(self) -> dict[str, Any] | None:
        """读取现在的模块信息；已停用、移除或停止监听时为空。"""

        service = self.hub.repository.service(self.service_id)
        return service if service and service["enabled"] and service["kind"] == self.kind and not self.stop_event.is_set() else None

    def source(self, service: dict[str, Any]) -> dict[str, Any]:
        """这个模块的通知来源。"""

        return self.hub.repository.ensure_source(service_source_id(self.service_id), service["kind"], service["name"])

    def _run(self) -> None:
        while not self.stop_event.is_set():
            try:
                self.check()
                service = self.service()
                if service:
                    self.listen(service)
            except (LoginRequired, ServiceError, LookupError) as exc:
                # 连不上和登录失效由服务检查统一提醒。
                logger.info("暂时读不到新邮件：kind=%s service=%s error=%s", self.kind, self.service_id, exc)
            except Exception as exc:
                logger.warning("邮件实时连接断开，将重连：kind=%s service=%s errorType=%s", self.kind, self.service_id, type(exc).__name__)
            self.stop_event.wait(self.RETRY_SECONDS)

    def remind(self, source: dict[str, Any], mail_id: str, sender: str, subject: str, to: str, code: str | None) -> None:
        """提醒一封新邮件，识别到验证码时放在最前面。"""

        self._send(
            source, f"验证码 {code} · {sender}" if code else sender, f"{' '.join(subject.split())[:200] or '（无主题）'}\n发给 {to}",
            {"id": mail_id, "serviceId": self.service_id, "code": code},
        )

    def remind_many(self, source: dict[str, Any], count: int, subjects: list[str]) -> None:
        """一次收到很多封时合并成一条，[subjects] 为最近几封的主题，新的在前。"""

        lines = "\n".join(" ".join(subject.split())[:200] or "（无主题）" for subject in subjects[:MERGE_ABOVE])
        self._send(source, f"收到 {count} 封新邮件", lines, {"id": "", "serviceId": self.service_id, "code": None})

    def _send(self, source: dict[str, Any], title: str, body: str, mail: dict[str, Any]) -> None:
        try:
            self.notices.receive(source, title, body, alert=False, mail=mail)
        except NoticeRateError:
            logger.warning("新邮件太多，已跳过提醒：service=%s", self.service_id)
