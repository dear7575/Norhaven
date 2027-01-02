import base64
from datetime import datetime, timedelta

import pytest
from sqlalchemy import text

from app.core.config import get_settings
from app.db.device_repository import DeviceRepository
from app.db.hub_repository import HubRepository
from app.db.settings_repository import create_settings_engine
from app.services.backup import NAME, BackupError, BackupService, unseal
from app.services.notices import NoticeService
from app.services.webdav import WebDav, WebDavError
from tests.fake_webdav import FakeWebDav
from tests.test_hub import RecordingEvents, RecordingPush, RecordingTelegram


@pytest.fixture
def dav():
    return FakeWebDav()


@pytest.fixture
def make(tmp_path, dav, monkeypatch):
    """建立一台服务器；每台的加密密钥相同，数据库各自独立。"""

    monkeypatch.setenv("CREDENTIAL_ENCRYPTION_KEY", "unit-test-encryption-key")
    get_settings.cache_clear()

    def build(name: str) -> BackupService:
        repository = HubRepository(create_settings_engine(f"sqlite:///{tmp_path / name / 'hub.db'}"))
        DeviceRepository(repository.engine)
        service = BackupService(
            repository, NoticeService(repository, RecordingPush(), RecordingTelegram(), RecordingEvents()),
            dav=lambda *args: WebDav(*args, client_factory=dav.client, wait=lambda _seconds: None), now=lambda _zone=None: service.time,
        )
        service.time = datetime(2026, 12, 29, 2, 0, 0)
        return service

    yield build
    monkeypatch.undo()
    get_settings.cache_clear()


def fill(service: BackupService) -> dict:
    repository = service.repository
    komari = repository.add_service("komari", "Komari", "https://status.example.com", "komari-secret")
    source = repository.source(repository.add_source("SSH 安全中心"))
    repository.set_seen(komari, "https://status.example.com", "123")
    DeviceRepository(repository.engine).add("旧手机")
    with repository.engine.begin() as connection:
        connection.execute(text("INSERT INTO alert_rules (service_id, node_id, body, paused) VALUES (:id, '', '{}', 99)"), {"id": komari})
        connection.execute(text("INSERT INTO sites (service_id, name, url, state, since) VALUES (:id, '博客', 'https://blog.example.com', 'down', 5)"), {"id": komari})
        connection.execute(text("INSERT INTO hub_links (object, node) VALUES ('a/b', 'c/d')"))
    service.settings.store("phone.layout", {"order": ["a"]})
    return {"service": komari, "token": source["token"]}


def test_backup_moves_to_a_new_server(make, dav) -> None:
    old, new = make("old"), make("new")
    known = fill(old)
    with pytest.raises(ValueError, match="先设置备份密码"):
        old.export()
    with pytest.raises(ValueError, match="至少 8 位"):
        old.save(None, "short")
    old.save(True, "my backup password")
    # 填的是 OpenList 网页的地址，自动找到 WebDAV。
    assert old.save_dav("nas.example.com", "backup", "p@ss", "备份/norhaven", 2)["dav"]["url"] == "https://nas.example.com/dav"
    assert dav.folders == {"/dav", "/dav/备份", "/dav/备份/norhaven"} and dav.files == {}
    state = old.run()["state"]
    assert state["server"]["error"] == state["dav"]["error"] == ""

    raw = next(iter(dav.files.values()))
    assert b"komari-secret" not in raw and b"Komari" not in raw
    # 换服务器：填同一个 WebDAV，选一份恢复。
    new.repository.add_service("npm", "会被替换", "https://npm.example.com", "x")
    new.save(None, "another password")
    new.save_dav("https://nas.example.com/dav", "backup", "p@ss", "备份/norhaven", 5)
    cleared = []
    new.restored.append(lambda: cleared.append(1))
    listed = new.files("dav")
    assert (listed[0]["at"], listed[0]["modules"], listed[0]["scripts"]) == ("2026-12-29T02:00:00", 1, 1)
    with pytest.raises(BackupError, match="密码不正确"):
        new.restore_from("dav", listed[0]["name"], "wrong password")
    assert new.repository.services()[0]["name"] == "会被替换"
    assert new.restore_from("dav", listed[0]["name"], "my backup password") == {"modules": 1, "scripts": 1}
    service = new.repository.service(known["service"])
    assert (service["name"], service["secret"], service["seen"]) == ("Komari", "komari-secret", "")
    assert new.repository.source_by_token(known["token"])["name"] == "SSH 安全中心"
    with new.engine.connect() as connection:
        assert connection.execute(text("SELECT state, since FROM sites")).first() == ("", 0)
        assert connection.execute(text("SELECT paused FROM alert_rules")).scalar() == 0
        assert connection.execute(text("SELECT secret FROM hub_services")).scalar().startswith("enc:")
        # 登录过的手机不跟着恢复。
        assert connection.execute(text("SELECT COUNT(*) FROM devices")).scalar() == 0
    # 正在用的 WebDAV 和密码不被旧备份覆盖，其他设置恢复。
    assert new.describe()["dav"]["keep"] == 5 and new.settings.get("backup.password") == "another password"
    assert new.settings.load("phone.layout") == {"order": ["a"]} and new.settings.get("backup.auto") == "1" and cleared == [1]


def test_icons_and_colours_are_restored(make, dav) -> None:
    old, new = make("old"), make("new")
    fill(old)
    chosen, plain = old.repository.sources()[0]["id"], old.repository.add_source("路由器")
    old.repository.update_source(chosen, {"icon": "globe", "hue": "pink"})
    with old.engine.begin() as connection:
        # 4.7.0 以前的备份没有颜色。
        connection.execute(text("UPDATE notice_sources SET auto_hue = ''"))
    old.save(True, "my backup password")
    old.save_dav("https://nas.example.com/dav", "backup", "p@ss", "备份", 2)
    old.run()
    new.restore(next(iter(dav.files.values())), "my backup password")
    assert (new.repository.source(chosen)["icon"], new.repository.source(chosen)["hue"]) == ("globe", "pink")
    assert new.repository.source(plain)["auto_hue"]


def test_only_own_old_files_are_cleaned(make, dav) -> None:
    service = make("one")
    service.save(True, "my backup password")
    service.save_dav("https://nas.example.com", "backup", "p@ss", "norhaven", 2)
    dav.files["/dav/norhaven/照片.jpg"] = b"x"
    dav.files["/dav/norhaven/norhaven-notes.nhb"] = b"x"
    for _ in range(9):
        service.run()
        service.time += timedelta(days=1)
    assert len(service.files("dav")) == 2 and len(service.files("server")) == 7
    assert {"/dav/norhaven/照片.jpg", "/dav/norhaven/norhaven-notes.nhb"} <= dav.files.keys()
    assert all(NAME.match(path.name) for path in service.folder.iterdir())


def test_runs_once_a_day_and_reports_failure_once(make, dav) -> None:
    service = make("one")
    service.run_due()
    service.save(True, "my backup password")
    service.save_dav("https://nas.example.com", "backup", "p@ss", "norhaven", 2)
    service.run_due()
    assert service.files("server") == []
    service.time = service.time.replace(hour=5)
    service.run_due()
    service.run_due()
    assert len(service.files("server")) == 1
    dav.away = True
    for _ in range(2):
        service.time += timedelta(days=1)
        service.run_due()
    state = service.describe()["state"]
    assert len(service.files("server")) == 3 and "连不上 WebDAV" in state["dav"]["error"] and state["server"]["error"] == "" and state["dav"]["at"]
    assert [row["title"] for row in service.repository.notices(5)[0]] == ["备份到 WebDAV 失败"]


@pytest.mark.parametrize(("denied", "message"), [
    ("PROPFIND", "WebDAV 读取"), ("MKCOL", "建立文件夹"), ("PUT", "创建目录或上传"), ("DELETE", "删除"),
])
def test_missing_permission_is_named(make, dav, denied, message) -> None:
    dav.denied.add(denied)
    with pytest.raises(WebDavError, match=message):
        make("one").save_dav("https://nas.example.com", "backup", "p@ss", "norhaven", 2)


def test_webdav_problems(make, dav) -> None:
    service = make("one")
    with pytest.raises(WebDavError, match="用户名或密码不正确"):
        service.save_dav("https://nas.example.com", "backup", "wrong", "norhaven", 2)
    for address in ("ftp://a.example", "https://u:p@a.example", "https://a.example/?x=1"):
        with pytest.raises(ValueError, match="地址格式"):
            service.save_dav(address, "backup", "p@ss", "norhaven", 2)
    with pytest.raises(ValueError, match="文件夹"):
        service.save_dav("https://nas.example.com", "backup", "p@ss", "../x", 2)
    # 网盘上传后要等一会儿才读得到。
    dav.slow_reads = 2
    service.save_dav("https://nas.example.com", "backup", "p@ss", "norhaven", 2)
    # 下载跳转到别的域名时不带密码。
    assert all(not secret for _, host, secret in dav.seen if host == "files.example.net")
    # 只改份数时不用重填密码；换了地址必须重填。
    assert service.save_dav("https://nas.example.com", "backup", None, "norhaven", 9)["dav"]["keep"] == 9
    with pytest.raises(ValueError, match="请填写密码"):
        service.save_dav("https://other.example.com", "backup", None, "norhaven", 9)
    assert "p@ss" not in str(service.describe())


def test_endpoints(make, test_client, monkeypatch) -> None:
    import app.api.backup as api

    service = make("one")
    fill(service)
    monkeypatch.setattr(api, "backup_service", service)
    assert test_client.put("/api/backup", json={"auto": True}).status_code == 400
    assert test_client.put("/api/backup", json={"password": "my backup password", "auto": True}).json()["password"] is True
    exported = test_client.get("/api/backup/export")
    assert NAME.match(exported.headers["content-disposition"].split('"')[1])
    assert len(unseal(exported.content, "my backup password")["tables"]["hub_services"]) == 1
    content = base64.b64encode(exported.content).decode()
    assert test_client.post("/api/backup/restore", json={"place": "file", "content": content, "password": "my backup password"}).json() == {"modules": 1, "scripts": 1}
    assert test_client.post("/api/backup/restore", json={"place": "file", "content": "bm8=", "password": "x"}).status_code == 400
    assert test_client.post("/api/backup/restore", json={"place": "server", "name": "../hub.db", "password": "x"}).status_code == 404
    assert test_client.post("/api/backup/run").json()["state"]["server"]["error"] == ""
    assert len(test_client.get("/api/backup/files?place=server").json()["items"]) == 1
    assert test_client.get("/api/backup/files?place=dav").status_code == 400
