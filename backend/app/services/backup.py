import gzip
import json
import logging
import os
import re
import threading
from collections.abc import Callable
from datetime import datetime
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.scrypt import Scrypt
from sqlalchemy import text

from app import __version__
from app.core.credentials import decrypt_credential, encrypt_credential, encryption_enabled
from app.db.hub_repository import HubRepository, hub_repository
from app.db.hub_schema import paint_scripts
from app.db.settings_repository import SENSITIVE_SETTING_KEYS, SettingsRepository
from app.services.clock import due_today, local_zone
from app.services.hub import hub_monitor, hub_service
from app.services.links import link_service
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.webdav import WebDav, WebDavError


logger = logging.getLogger(__name__)
MAGIC = b"NHBK1"
# 备份文件的名称里只有时间和数量，方便挑选，不带任何具体内容。
NAME = re.compile(r"^norhaven-(\d{8})-(\d{6})-m(\d+)-s(\d+)\.nhb$")
RUN_AT = "03:00"
SERVER_KEEP = 7
MAX_BYTES = 16 * 1024 * 1024
PASSWORD_KEY, DAV_KEY, AUTO_KEY, STATE_KEY = "backup.password", "backup.dav", "backup.auto", "backup.state"
# 备份里包含的表和加密保存的列。通知、操作记录、登录过的手机不在里面：恢复旧备份不能让退出过的手机重新可用。
TABLES: dict[str, tuple[str, ...]] = {
    "hub_services": ("secret",), "notice_sources": ("token",), "source_pictures": (), "alert_rules": (), "hub_links": (), "watchers": (), "sites": (), "docker_hosts": (), "mail_saves": (), "rules": (),
}
# 恢复后从头开始记录的内容。
FRESH = {"hub_services": ("seen",), "sites": ("state", "since", "last_at", "last_ms", "error", "cert_until"), "alert_rules": ("paused",), "watchers": ("quiet", "testing", "last_at"),
         "docker_hosts": ("last_at", "reported", "down"), "rules": ("state", "note")}
CLEARED = ("hub_alerts", "hub_watch", "alert_states", "site_hours", "site_breaks", "docker_containers", "docker_hours", "docker_tasks", "incidents", "incident_items", "rule_runs", "assistant_log", "assistant_usage")
# 推送密钥跟着服务器走；进度和上次的结果也不恢复。
SKIPPED_SETTINGS = {"push.vapidPrivateKey", STATE_KEY, "brief.state", "assistant.count", "assistant.tools"}
# 正在用来恢复的 WebDAV 和密码，比备份里的更新。
KEPT_SETTINGS = {DAV_KEY, PASSWORD_KEY}


class BackupError(RuntimeError):
    """备份或恢复失败，消息可直接显示给用户。"""


def _cipher(password: str, salt: bytes) -> AESGCM:
    return AESGCM(Scrypt(salt=salt, length=32, n=2**15, r=8, p=1).derive(password.encode()))


def seal(content: dict[str, Any], password: str) -> bytes:
    """压缩并用备份密码加密。"""

    salt, nonce = os.urandom(16), os.urandom(12)
    packed = gzip.compress(json.dumps(content, ensure_ascii=False).encode())
    return MAGIC + salt + nonce + _cipher(password, salt).encrypt(nonce, packed, MAGIC)


def unseal(raw: bytes, password: str) -> dict[str, Any]:
    """用备份密码解开。"""

    if not raw.startswith(MAGIC) or len(raw) < 50:
        raise BackupError("这不是 Norhaven 的备份文件")
    salt, nonce, body = raw[5:21], raw[21:33], raw[33:]
    try:
        return json.loads(gzip.decompress(_cipher(password, salt).decrypt(nonce, body, MAGIC)))
    except InvalidTag as exc:
        raise BackupError("备份密码不正确，或者文件已损坏") from exc


class BackupService:
    """每天把设置加密备份到服务器和 WebDAV，也可以导出、恢复。"""

    def __init__(
        self, repository: HubRepository = hub_repository, notices: NoticeService = notice_service, folder: Path | None = None,
        dav: Callable[..., WebDav] = WebDav, now: Callable[..., datetime] = datetime.now,
    ) -> None:
        """初始化备份；默认存在数据库旁边的 backups 文件夹。"""

        self.repository = repository
        self.engine = repository.engine
        self.settings = SettingsRepository(self.engine)
        self.notices = notices
        path = self.engine.url.database
        self.folder = folder or (Path(path).parent / "backups" if path and path != ":memory:" else None)
        self.dav = dav
        self.now = now
        self.lock = threading.Lock()
        # 恢复后要做的事，例如清空缓存。
        self.restored: list[Callable[[], None]] = []

    # ---------- 设置 ----------

    def describe(self) -> dict[str, Any]:
        """备份的设置和上次的结果，不包含密码。"""

        dav = self.settings.load(DAV_KEY)
        return {
            "auto": self.settings.get(AUTO_KEY) == "1", "password": bool(self.settings.get(PASSWORD_KEY)), "serverKeep": SERVER_KEEP,
            "dav": {key: dav[key] for key in ("url", "user", "folder", "keep")} if dav else None,
            "state": self.settings.load(STATE_KEY) or {},
        }

    def save(self, auto: bool | None, password: str | None) -> dict[str, Any]:
        """修改自动备份和备份密码。"""

        if password is not None:
            if not encryption_enabled():
                raise ValueError("请先在服务器上设置 CREDENTIAL_ENCRYPTION_KEY")
            if len(password) < 8:
                raise ValueError("备份密码至少 8 位")
            self.settings.set(PASSWORD_KEY, password)
        if auto is not None:
            if auto and not self.settings.get(PASSWORD_KEY):
                raise ValueError("请先设置备份密码")
            self.settings.set(AUTO_KEY, "1" if auto else "0")
        return self.describe()

    def save_dav(self, url: str, user: str, password: str | None, folder: str, keep: int) -> dict[str, Any]:
        """检查能不能用，然后保存；不带密码表示用原来的，但不会把它发给新地址。"""

        if not encryption_enabled():
            raise ValueError("请先在服务器上设置 CREDENTIAL_ENCRYPTION_KEY")
        url = url.strip().rstrip("/")
        url = url if "://" in url else f"https://{url}"
        if not re.match(r"https?://[^/\s@?#]+(/[^\s?#]*)?$", url):
            raise ValueError("地址格式不正确")
        before = self.settings.load(DAV_KEY) or {}
        if password is None:
            if not before or before["url"].removesuffix("/dav") != url.removesuffix("/dav") or before["user"] != user.strip():
                raise ValueError("请填写密码")
            password = before["password"]
        dav = self.dav(url, user.strip(), password, folder)
        dav.check()
        self.settings.store(DAV_KEY, {"url": dav.url, "user": user.strip(), "password": password, "folder": "/".join(dav.folder), "keep": keep})
        state = self.settings.load(STATE_KEY) or {}
        self.settings.store(STATE_KEY, {key: value for key, value in state.items() if key != "dav"})
        return self.describe()

    def remove_dav(self) -> dict[str, Any]:
        """不再使用 WebDAV，已经上传的备份留在那里。"""

        self.settings.remove(DAV_KEY)
        return self.describe()

    def _dav(self) -> tuple[WebDav, int]:
        found = self.settings.load(DAV_KEY)
        if not found:
            raise ValueError("还没有设置 WebDAV")
        return self.dav(found["url"], found["user"], found["password"], found["folder"]), found["keep"]

    # ---------- 备份 ----------

    def collect(self) -> dict[str, Any]:
        """取出要备份的内容，登录信息先解密，再整体用备份密码加密。"""

        content: dict[str, Any] = {"version": __version__, "tables": {}}
        with self.engine.connect() as connection:
            for table, secrets_in in TABLES.items():
                rows = [dict(row) for row in connection.execute(text(f"SELECT * FROM {table}")).mappings()]
                content["tables"][table] = [{**row, **{name: decrypt_credential(row[name]) for name in secrets_in}} for row in rows]
            settings = connection.execute(text("SELECT key, value FROM app_settings")).mappings().all()
        content["settings"] = {
            row["key"]: decrypt_credential(row["value"]) if row["key"] in SENSITIVE_SETTING_KEYS else row["value"]
            for row in settings if row["key"] not in SKIPPED_SETTINGS
        }
        return content

    def export(self) -> tuple[str, bytes]:
        """生成一份备份，返回文件名和内容。"""

        password = self.settings.get(PASSWORD_KEY)
        if not password:
            raise ValueError("请先设置备份密码")
        content = self.collect()
        modules = len(content["tables"]["hub_services"])
        scripts = sum(row["kind"] == "script" for row in content["tables"]["notice_sources"])
        now = self.now(local_zone(self.settings))
        return f"norhaven-{now:%Y%m%d-%H%M%S}-m{modules}-s{scripts}.nhb", seal(content, password)

    def run(self) -> dict[str, Any]:
        """备份到服务器和 WebDAV；一处失败不影响另一处。"""

        with self.lock:
            name, content = self.export()
            state = dict(self.settings.load(STATE_KEY) or {})
            places: dict[str, Callable[[], None]] = {"server": lambda: self._keep_local(name, content)}
            if self.settings.load(DAV_KEY):
                places["dav"] = lambda: self._keep_dav(name, content)
            for place, action in places.items():
                before = (state.get(place) or {}).get("error")
                try:
                    action()
                    error = ""
                except (OSError, WebDavError, ValueError) as exc:
                    error = str(exc) if isinstance(exc, (WebDavError, ValueError)) else f"写不进服务器的数据文件夹（{type(exc).__name__}）"
                    logger.error("备份失败：place=%s error=%s", place, error)
                if error and not before:
                    self._notify(f"备份到 {'WebDAV' if place == 'dav' else '服务器'} 失败", error)
                state[place] = {"at": int(self.now().timestamp()) if not error else (state.get(place) or {}).get("at"), "error": error}
            self.settings.store(STATE_KEY, state)
        return self.describe()

    def run_due(self) -> None:
        """每天凌晨备份一次；到点时服务器没开，启动后补上。"""

        now = self.now(local_zone(self.settings))
        state = self.settings.load(STATE_KEY) or {}
        if self.settings.get(AUTO_KEY) != "1" or not due_today(now, RUN_AT, state.get("day", "")):
            return
        # 先记下日期，失败时不会每分钟重试。
        self.settings.store(STATE_KEY, {**state, "day": now.date().isoformat()})
        self.run()

    def _keep_local(self, name: str, content: bytes) -> None:
        if self.folder is None:
            raise ValueError("服务器没有保存数据的文件夹")
        self.folder.mkdir(parents=True, exist_ok=True)
        partial = self.folder / f"{name}.part"
        partial.write_bytes(content)
        partial.replace(self.folder / name)
        for old in self._names("server")[SERVER_KEEP:]:
            (self.folder / old).unlink(missing_ok=True)

    def _keep_dav(self, name: str, content: bytes) -> None:
        dav, keep = self._dav()
        dav.prepare()
        dav.put(name, content)
        # 只清理 Norhaven 自己传的，不碰文件夹里的其他文件。
        names = sorted({name, *(found for found, _ in dav.names() if NAME.match(found))}, reverse=True)
        for old in names[keep:]:
            dav.delete(old)

    def _notify(self, title: str, body: str) -> None:
        try:
            self.notices.receive(self.repository.ensure_source("norhaven", "norhaven", "Norhaven"), title, body, alert=True)
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：title=%s", title)

    # ---------- 恢复 ----------

    def _names(self, place: str) -> list[str]:
        if place == "dav":
            found = [name for name, _ in self._dav()[0].names()]
        elif place == "server":
            found = [path.name for path in self.folder.iterdir()] if self.folder and self.folder.is_dir() else []
        else:
            raise ValueError("没有这个位置")
        return sorted((name for name in found if NAME.match(name)), reverse=True)

    def files(self, place: str) -> list[dict[str, Any]]:
        """列出备份，新的在前。"""

        items = []
        for name in self._names(place):
            day, clock, modules, scripts = NAME.match(name).groups()
            items.append({
                "name": name, "at": f"{day[:4]}-{day[4:6]}-{day[6:]}T{clock[:2]}:{clock[2:4]}:{clock[4:]}", "modules": int(modules), "scripts": int(scripts),
            })
        return items

    def restore_from(self, place: str, name: str, password: str) -> dict[str, int]:
        """从服务器或 WebDAV 上的一份备份恢复。"""

        if not NAME.match(name) or name not in self._names(place):
            raise LookupError("没有找到这份备份")
        return self.restore(self._dav()[0].get(name) if place == "dav" else (self.folder / name).read_bytes(), password)

    def restore(self, raw: bytes, password: str) -> dict[str, int]:
        """用备份替换现在的模块、脚本和设置。"""

        if not encryption_enabled():
            raise ValueError("请先在服务器上设置 CREDENTIAL_ENCRYPTION_KEY")
        content = unseal(raw, password)
        tables, settings = content.get("tables"), content.get("settings")
        if not isinstance(tables, dict) or not isinstance(settings, dict):
            raise BackupError("这份备份的内容不完整")
        with self.lock, self.engine.begin() as connection:
            for table in CLEARED:
                connection.execute(text(f"DELETE FROM {table}"))
            for table, secrets_in in TABLES.items():
                # 旧备份里没有的表保持现在的内容。
                if table not in tables:
                    continue
                known = {row["name"] for row in connection.execute(text(f"PRAGMA table_info({table})")).mappings()}
                connection.execute(text(f"DELETE FROM {table}"))
                for row in tables[table]:
                    values = {key: value for key, value in row.items() if key in known and key not in FRESH.get(table, ())}
                    values |= {name: encrypt_credential(values.get(name)) or "" for name in secrets_in}
                    connection.execute(text(f"INSERT INTO {table} ({', '.join(values)}) VALUES ({', '.join(f':{key}' for key in values)})"), values)
            # 旧备份里的脚本还没有颜色。
            paint_scripts(connection)
            current = set(connection.execute(text("SELECT key FROM app_settings")).scalars())
            for key, value in settings.items():
                if key in SKIPPED_SETTINGS or (key in KEPT_SETTINGS and key in current):
                    continue
                connection.execute(text("INSERT INTO app_settings (key, value) VALUES (:key, :value) "
                                        "ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = CURRENT_TIMESTAMP"),
                                   {"key": key, "value": encrypt_credential(value) if key in SENSITIVE_SETTING_KEYS else value})
        for action in self.restored:
            action()
        logger.info("已从备份恢复：version=%s", content.get("version"))
        return {"modules": len(tables.get("hub_services", [])), "scripts": sum(row.get("kind") == "script" for row in tables.get("notice_sources", []))}


def _start_over() -> None:
    """恢复后，之前读到的内容和检查进度都不能再用。"""

    for cache in (hub_service.cache, hub_service.trend_cache, hub_service.statuses, hub_monitor.states, link_service.cache):
        cache.clear()


backup_service = BackupService()
backup_service.restored.append(_start_over)
