import base64
import hashlib
import logging
import secrets
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any

from sqlalchemy import text

from app.db.hub_repository import HubRepository, hub_repository
from app.services.alerts import duration_text
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.web_push import WebPushService, web_push_service


logger = logging.getLogger(__name__)
SCRIPT = Path(__file__).resolve().parent.parent / "assets" / "norhaven-watch.sh"
# 推送服务最多接受有效期 24 小时的签名，留一点余量。
PACK_LIFETIME = 23 * 3600
PACK_REFRESH = 3600
# 检查机器这么久没有来过，说明检查本身停了。
QUIET_SECONDS = 600


class Watchdog:
    """失联检查：另一台机器每分钟来一次，连续几次连不上时，由它把提前准备好的提醒直接发到手机。

    那台机器只有一个检查用的 Token 和几条加密好的提醒，没有后台密码和各模块的登录信息。
    """

    def __init__(
        self, repository: HubRepository = hub_repository, push: WebPushService = web_push_service,
        notices: NoticeService = notice_service, clock: Callable[[], float] = time.time,
    ) -> None:
        """初始化失联检查。"""

        self.repository = repository
        self.push = push
        self.notices = notices
        self.clock = clock
        self.packs: dict[str, tuple[float, tuple[str, ...], str]] = {}

    def _all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        with self.repository.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def _run(self, statement: str, **values: Any) -> None:
        with self.repository.engine.begin() as connection:
            connection.execute(text(statement), values)

    # ---------- 管理 ----------

    def list(self) -> list[dict[str, Any]]:
        """列出检查的机器。"""

        now = int(self.clock())
        return [
            {
                "id": row["id"], "name": row["name"], "testing": bool(row["testing"]),
                # 距离上次检查多少秒；还没来过时为 null。
                "ago": max(0, now - row["last_at"]) if row["last_at"] else None, "quiet": bool(row["quiet"]),
            }
            for row in self._all("SELECT * FROM watchers ORDER BY created_at, rowid")
        ]

    def add(self, name: str) -> dict[str, str]:
        """添加一台机器；Token 只在这时返回，服务器只保存摘要。"""

        token, watcher_id = secrets.token_urlsafe(32), uuid.uuid4().hex[:12]
        self._run("INSERT INTO watchers (id, name, token_digest) VALUES (:id, :name, :digest)", id=watcher_id, name=name, digest=self._digest(token))
        logger.info("已添加失联检查：id=%s", watcher_id)
        return {"id": watcher_id, "name": name, "token": token}

    def remove(self, watcher_id: str) -> None:
        """移除一台机器；它下次来时发现 Token 失效，会自己卸载。"""

        self._run("DELETE FROM watchers WHERE id = :id", id=watcher_id)
        self.packs.pop(watcher_id, None)

    def test(self, watcher_id: str) -> None:
        """让这台机器下次来时发一条试试。"""

        if not self._all("SELECT id FROM watchers WHERE id = :id", id=watcher_id):
            raise LookupError("这台机器已被移除")
        if not self.push.repository.list():
            raise ValueError("还没有手机开启系统推送")
        self._run("UPDATE watchers SET testing = 1 WHERE id = :id", id=watcher_id)

    @staticmethod
    def _digest(token: str) -> str:
        return hashlib.sha256(token.encode()).hexdigest()

    # ---------- 检查的机器来取 ----------

    def find(self, token: str) -> dict[str, Any] | None:
        """按 Token 查找机器。"""

        rows = self._all("SELECT * FROM watchers WHERE token_digest = :digest", digest=self._digest(token)) if token else []
        return rows[0] if rows else None

    def visit(self, watcher: dict[str, Any], down: int = 0) -> tuple[str, bool]:
        """记下它来过，返回准备好的提醒和是否为测试；[down] 为之前连不上的秒数，已经提醒过时才有。"""

        self._run("UPDATE watchers SET last_at = :now, quiet = 0, testing = 0 WHERE id = :id", now=int(self.clock()), id=watcher["id"])
        if down > 0:
            self._notify("Norhaven 已恢复", f"「{watcher['name']}」有 {duration_text(down)}连不上服务器。", False)
        elif watcher["quiet"]:
            self._notify(f"{watcher['name']} 的失联检查已恢复", "", False)
        if watcher["testing"]:
            return self._pack("失联检查正常", f"「{watcher['name']}」能把提醒发到这台手机。", False), True
        devices = tuple(device["id"] for device in self.push.repository.list())
        made = self.packs.get(watcher["id"])
        if not made or made[1] != devices or self.clock() - made[0] > PACK_REFRESH:
            text_value = self._pack("Norhaven 连不上", f"「{watcher['name']}」连续 3 次没有连上服务器，期间的其他提醒也收不到。", True)
            made = self.packs[watcher["id"]] = (self.clock(), devices, text_value)
        return made[2], False

    def _pack(self, title: str, body: str, alert: bool) -> str:
        payload = {"title": title, "body": body, "kind": "norhaven", "sourceName": "Norhaven", "alert": alert, "silent": False, "nightMute": False}
        lines = []
        for device in self.push.repository.list():
            endpoint, authorization, content = self.push.prepare(device, payload, PACK_LIFETIME)
            lines.append("\t".join((endpoint, authorization, base64.b64encode(content).decode())) + "\n")
        return "".join(lines)

    def check_quiet(self) -> None:
        """检查的机器很久没来时说一声，免得以为一直有人看着。"""

        limit = int(self.clock()) - QUIET_SECONDS
        for row in self._all("SELECT * FROM watchers WHERE quiet = 0 AND last_at > 0 AND last_at < :limit", limit=limit):
            self._run("UPDATE watchers SET quiet = 1 WHERE id = :id", id=row["id"])
            self._notify(f"{row['name']} 的失联检查停了", "它有 10 分钟没有来检查，可能是那台机器关机或断网。", True)

    def _notify(self, title: str, body: str, alert: bool) -> None:
        try:
            self.notices.receive(self.repository.ensure_source("norhaven", "norhaven", "Norhaven"), title, body, alert=alert)
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：title=%s", title)


watchdog = Watchdog()
