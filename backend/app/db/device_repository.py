import hashlib
import secrets
import time
import uuid
from typing import Any

from sqlalchemy import text
from sqlalchemy.engine import Engine

from app.db.settings_repository import create_settings_engine


# 最近使用时间不用每次请求都写数据库。
TOUCH_SECONDS = 300


class DeviceRepository:
    """登录过的手机。每台有自己的 Token，服务器只保存摘要。"""

    def __init__(self, engine: Engine | None = None) -> None:
        """初始化仓储并确保表结构存在。"""

        self.engine = engine or create_settings_engine()
        self.touched: dict[str, float] = {}
        with self.engine.begin() as connection:
            connection.execute(text("""
                CREATE TABLE IF NOT EXISTS devices (
                  id TEXT PRIMARY KEY,
                  name TEXT NOT NULL,
                  token_digest TEXT NOT NULL UNIQUE,
                  last_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
            """))

    @staticmethod
    def _digest(token: str) -> str:
        return hashlib.sha256(token.encode()).hexdigest()

    def add(self, name: str) -> dict[str, str]:
        """登记一台手机，返回只出现这一次的 Token。"""

        token, device_id = secrets.token_urlsafe(32), uuid.uuid4().hex[:12]
        with self.engine.begin() as connection:
            connection.execute(text("INSERT INTO devices (id, name, token_digest) VALUES (:id, :name, :digest)"),
                               {"id": device_id, "name": name, "digest": self._digest(token)})
        return {"id": device_id, "token": token}

    def find(self, token: str) -> str | None:
        """按 Token 查找手机，返回编号，并记下最近使用的时间。"""

        with self.engine.connect() as connection:
            device_id = connection.execute(text("SELECT id FROM devices WHERE token_digest = :digest"), {"digest": self._digest(token)}).scalar()
        now = time.monotonic()
        if device_id and now - self.touched.get(device_id, -TOUCH_SECONDS) >= TOUCH_SECONDS:
            self.touched[device_id] = now
            with self.engine.begin() as connection:
                connection.execute(text("UPDATE devices SET last_at = CURRENT_TIMESTAMP WHERE id = :id"), {"id": device_id})
        return device_id

    def list(self) -> list[dict[str, Any]]:
        """列出登录过的手机，最近用过的在前。"""

        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text("SELECT id, name, last_at, created_at FROM devices ORDER BY last_at DESC, rowid DESC")).mappings()]

    def rename(self, device_id: str, name: str) -> None:
        """修改名称。"""

        with self.engine.begin() as connection:
            connection.execute(text("UPDATE devices SET name = :name WHERE id = :id"), {"id": device_id, "name": name})

    def delete(self, device_id: str) -> None:
        """退出一台手机，它的 Token 立即失效。"""

        with self.engine.begin() as connection:
            connection.execute(text("DELETE FROM devices WHERE id = :id"), {"id": device_id})
        self.touched.pop(device_id, None)


device_repository = DeviceRepository()
