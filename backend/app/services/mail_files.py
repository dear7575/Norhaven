"""把某个发件人的附件自动存进网盘。目前只支持 Mailpit，因为读取它的原文不会把邮件标为已读。"""

import logging
import threading
from collections.abc import Callable
from email import message_from_bytes, policy
from typing import Any

from app.db.hub_repository import service_source_id
from app.services.hub import HubService, hub_service
from app.services.mailpit import MailpitClient
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.openlist import OpenListClient, full_path, safe_name


logger = logging.getLogger(__name__)
MAX_FILES = 20


def attachments(raw: bytes) -> list[tuple[str, bytes]]:
    """从邮件原文里取出附件，不包括正文里引用的图片。"""

    found = []
    for part in message_from_bytes(raw, policy=policy.default).iter_attachments():
        if part.get("Content-ID") and part.get_content_disposition() != "attachment":
            continue
        content = part.get_payload(decode=True)
        if isinstance(content, bytes):
            found.append((safe_name(part.get_filename() or "附件"), content))
    return found[:MAX_FILES]


class MailFiles:
    """记住哪个发件人的附件存到哪里，有新邮件时照做。"""

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service, start: Callable[[Callable[[], None]], Any] | None = None) -> None:
        """初始化；[start] 供测试替换，平时在后台执行，不耽误提醒。"""

        self.hub = hub
        self.notices = notices
        self.start = start or (lambda work: threading.Thread(target=work, name="mail-files", daemon=True).start())

    def _drive(self, service_id: str) -> dict[str, Any]:
        service = self.hub.repository.service(service_id)
        if not service or service["kind"] != OpenListClient.kind:
            raise LookupError("这个服务已被删除")
        return service

    def rules(self, service_id: str) -> list[dict[str, Any]]:
        """存进这个网盘的发件人。"""

        self._drive(service_id)
        return [{"id": row["id"], "mail": row["mail_id"], "sender": row["sender"], "folder": row["folder"]} for row in self.hub.repository.mail_saves(target_id=service_id)]

    def add(self, service_id: str, mail_id: str, sender: str, folder: str) -> list[dict[str, Any]]:
        """记住一个发件人；同一个发件人再次设置时以新的为准。"""

        self._drive(service_id)
        mail = self.hub.repository.service(mail_id)
        if not mail or mail["kind"] != MailpitClient.kind:
            raise ValueError("只有 Mailpit 的邮件可以自动存")
        sender = sender.strip().lower()
        if "@" not in sender:
            raise ValueError("发件地址不正确")
        self.hub.repository.add_mail_save(mail_id, sender, service_id, full_path(folder))
        self.hub.repository.add_action(service_id, "自动存附件", sender)
        return self.rules(service_id)

    def remove(self, service_id: str, rule_id: int) -> list[dict[str, Any]]:
        """不再自动存。"""

        self._drive(service_id)
        self.hub.repository.delete_mail_save(service_id, rule_id)
        return self.rules(service_id)

    def arrived(self, client: MailpitClient, rows: list[dict[str, Any]]) -> None:
        """有新邮件时调用；没有设置过的发件人什么都不做。"""

        wanted = {row["sender"]: row for row in self.hub.repository.mail_saves(mail_id=client.service_id)}
        if not wanted:
            return
        for row in rows:
            rule = wanted.get(str((row.get("From") or {}).get("Address") or "").lower())
            if rule and row.get("Attachments"):
                self.start(lambda rule=rule, row=row: self._save(client, rule, row))

    def _save(self, client: MailpitClient, rule: dict[str, Any], row: dict[str, Any]) -> None:
        repository, target_id = self.hub.repository, rule["target_id"]
        drive = repository.service(target_id)
        if not drive or not drive["enabled"]:
            return
        saved: list[str] = []
        try:
            files = attachments(client.raw(str(row["ID"])))
            target = self.hub.outside(drive)
            for name, content in files:
                saved.append(target.put(rule["folder"], name, content))
        except Exception as exc:
            if not isinstance(exc, (RuntimeError, LookupError, ValueError)):
                logger.exception("自动存附件出错：%s", exc)
            repository.add_action(target_id, "自动存附件", rule["sender"], str(exc) or type(exc).__name__)
            source = repository.ensure_source(service_source_id(target_id), drive["kind"], drive["name"])
            try:
                self.notices.receive(source, "附件没有存进网盘", f"{row.get('Subject') or '（无主题）'}\n{exc}", alert=True)
            except NoticeRateError:
                logger.warning("通知过于频繁，已跳过：附件没有存进网盘")
            return
        if saved:
            repository.add_action(target_id, "自动存附件", f"{'、'.join(saved)} 到 {rule['folder']}"[:200])


mail_files = MailFiles()
