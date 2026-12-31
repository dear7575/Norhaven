import json
from email.message import EmailMessage

import pytest

import app.services.hub as hub_module
from app.db.hub_repository import HubRepository
from app.db.settings_repository import create_settings_engine
from app.services.hub import HubService
from app.services.mail_files import MailFiles, attachments
from app.services.notices import NoticeService
from app.services.openlist import free_name, full_path, safe_name
from tests.fake_mailpit import FakeMailpit
from tests.fake_openlist import HOST, FakeOpenList
from tests.test_mailpit import Outbox


PDF = {"PartID": "2", "FileName": "报表.pdf", "ContentType": "application/pdf", "content": b"%PDF-1"}


@pytest.fixture
def files():
    return FakeOpenList()


@pytest.fixture
def pit():
    pit = FakeMailpit()
    pit.add("m1", ["me@pit.example"], "十二月账单", "见附件", sender="bill@example.com", files=[PDF])
    return pit


@pytest.fixture
def hub(tmp_path, monkeypatch, files, pit):
    monkeypatch.setattr(hub_module, "encryption_enabled", lambda: True)
    repository = HubRepository(create_settings_engine(f"sqlite:///{(tmp_path / 'hub.db').as_posix()}"))
    box = Outbox()
    return HubService(repository, kinds={"openlist": files.client, "mailpit": pit.client}, notices=NoticeService(repository, box, box, box))


@pytest.fixture
def api(test_client, hub, monkeypatch):
    import app.api.hub as module

    monkeypatch.setattr(module, "hub_service", hub)
    monkeypatch.setattr(module, "mail_files", MailFiles(hub, hub.notices, lambda work: work()))
    return test_client


def sign_in(api, **values):
    return api.post("/api/hub/services/login", json={"kind": "openlist", "name": "网盘", "baseUrl": HOST, "account": "me", "password": "correct-horse", **values})


@pytest.fixture
def drive(api):
    return f"/api/hub/services/{sign_in(api).json()['service']['id']}"


def stored(hub) -> dict:
    return json.loads(hub.repository.services()[0]["secret"])


def names(files, folder: str) -> list[str]:
    return [one["name"] for one in files.folders[folder]]


# ---------- 登录 ----------


def test_account_login_renews_itself(api, hub, files, drive) -> None:
    shown = api.get("/api/hub/services").json()["items"][0]
    assert shown["account"] == "me" and shown["method"] == "account"
    assert "correct-horse" not in json.dumps(shown) and "login-1" not in json.dumps(shown)
    files.expire()
    assert api.get(f"{drive}/api/list?path=/").status_code == 200
    assert files.logins == 2 and stored(hub)["token"] == "login-2"


def test_changed_password_is_not_tried_again(api, hub, files, drive) -> None:
    files.expire()
    files.password = "another"
    assert api.get(f"{drive}/api/list?path=/").status_code == 409
    assert api.get(f"{drive}/api/list?path=/").status_code == 409
    # 一直用错的密码会被 OpenList 锁住。
    assert files.logins == 2 and "password" not in stored(hub)


def test_two_factor_and_token(api, hub, files) -> None:
    files.otp = "246810"
    ticket = sign_in(api).json()["ticket"]
    assert api.post(f"/api/hub/services/login/{ticket}", json={"code": "111111"}).json()["error"] == "验证码不正确"
    assert api.post(f"/api/hub/services/login/{ticket}", json={"code": "246810"}).status_code == 200
    # 没法自动重新登录，不留下密码。
    assert stored(hub)["method"] == "code" and "password" not in stored(hub)
    reply = sign_in(api, account="", password="", token="openlist-static")
    assert reply.json()["service"]["method"] == "token" and reply.json()["service"]["account"] == "me"
    assert "令牌" in sign_in(api, account="", password="", token="wrong").json()["error"]


def test_wrong_password_and_wrong_address(api, files, monkeypatch) -> None:
    assert sign_in(api, password="nope").json()["error"] == "账号或密码不正确"
    import httpx
    monkeypatch.setattr(files, "respond", lambda request: httpx.Response(200, text="<html>别的网站</html>"))
    assert "OpenList" in sign_in(api).json()["error"]


# ---------- 浏览 ----------


def test_lists_storages_and_folders(api, files, drive) -> None:
    root = api.get(f"{drive}/api/list", params={"path": "/"}).json()["data"]
    assert root["mounts"] and root["items"][0] | {"at": ""} == {
        "name": "本地硬盘", "folder": True, "size": 0, "at": "", "kind": "folder", "used": 412 * 2**30, "total": 960 * 2**30}
    # 没有提供容量的不编造。
    assert root["items"][1]["total"] is None
    inside = api.get(f"{drive}/api/list", params={"path": "/本地硬盘"}).json()["data"]
    assert not inside["mounts"] and [one["kind"] for one in inside["items"]] == ["folder", "text"]
    assert api.get(f"{drive}/api/list", params={"path": "/对象存储"}).json()["data"]["items"] == []
    missing = api.get(f"{drive}/api/list", params={"path": "/没有"})
    assert missing.status_code == 404


def test_refresh_without_permission_still_lists(api, files, drive) -> None:
    files.writable = False
    found = api.get(f"{drive}/api/list", params={"path": "/本地硬盘", "fresh": "true"}).json()["data"]
    assert len(found["items"]) == 2 and not found["write"]


@pytest.mark.parametrize("path", ["", "备份", "/a/../b", "/a/./b", "/a\\..\\..", "/a\nb"])
def test_rejects_strange_paths(api, drive, path) -> None:
    assert api.post(f"{drive}/api/mkdir", json={"path": path}).status_code == 400


def test_search(api, files, drive) -> None:
    found = api.get(f"{drive}/api/search", params={"path": "/", "keyword": "录屏"}).json()["data"]["items"]
    assert [(one["path"], one["name"]) for one in found] == [("/本地硬盘/备份", "录屏.mp4")]
    files.index = False
    assert "建立索引" in api.get(f"{drive}/api/search", params={"path": "/", "keyword": "录屏"}).json()["error"]


def test_search_hides_base_folder(files) -> None:
    client = files.client(HOST, {"token": files.token, "base": "/本地硬盘"})
    assert client.search("/", "录屏")["items"][0]["path"] == "/备份"


def test_overview(api, files, drive) -> None:
    item = api.get("/api/hub/overview").json()["items"][0]
    assert (item["state"], item["summary"], item["issues"]) == ("ok", "2 个存储", [])
    files.folders["/"][0]["mount_details"]["used_space"] = 955 * 2**30
    item = api.get("/api/hub/overview?fresh=true").json()["items"][0]
    assert item["issues"][0]["title"] == "本地硬盘 快满了" and item["issues"][0]["note"] == "还剩 5.0 GB"


# ---------- 改动 ----------


def test_changes_are_recorded(api, files, drive) -> None:
    assert api.post(f"{drive}/api/mkdir", json={"path": "/本地硬盘/账单"}).status_code == 200
    assert api.post(f"{drive}/api/rename", json={"path": "/本地硬盘/说明.md", "name": "读我.md"}).status_code == 200
    assert api.post(f"{drive}/api/copy", json={"folder": "/本地硬盘", "names": ["读我.md"], "to": "/本地硬盘/账单"}).json()["data"] == {"later": False}
    # 换到另一个存储时要等一会儿。
    assert api.post(f"{drive}/api/move", json={"folder": "/本地硬盘", "names": ["读我.md"], "to": "/对象存储"}).json()["data"] == {"later": True}
    assert api.post(f"{drive}/api/remove", json={"folder": "/本地硬盘/账单", "names": ["读我.md"]}).status_code == 200
    assert names(files, "/本地硬盘") == ["备份", "账单"] and names(files, "/本地硬盘/账单") == [] and names(files, "/对象存储") == ["读我.md"]
    rows = api.get(f"{drive}/actions").json()["items"]
    assert [(row["action"], row["target"]) for row in rows] == [
        ("删除文件", "读我.md"), ("移动文件", "读我.md"), ("复制文件", "读我.md"), ("改名", "/本地硬盘/说明.md"), ("新建文件夹", "/本地硬盘/账单")]


def test_refuses_dangerous_changes(api, files, drive) -> None:
    before = len(files.requests)
    for action, body in [
        ("remove", {"folder": "/", "names": []}), ("remove", {"folder": "/本地硬盘", "names": [""]}), ("remove", {"folder": "/本地硬盘", "names": ["../对象存储"]}),
        ("remove", {"folder": "/本地硬盘", "names": [".."]}), ("rename", {"path": "/", "name": "x"}), ("rename", {"path": "/a", "name": "b/c"}),
        ("move", {"folder": "/本地硬盘", "names": ["备份"], "to": "/本地硬盘/备份/里面"}), ("move", {"folder": "/本地硬盘", "names": ["备份"], "to": "/本地硬盘"}),
    ]:
        assert api.post(f"{drive}/api/{action}", json=body).status_code == 400, (action, body)
    assert len(files.requests) == before, "不正确的不发出去"
    assert api.post(f"{drive}/api/fs/remove", json={}).status_code == 404


def test_no_permission_is_explained(api, files, drive) -> None:
    files.writable = False
    assert api.post(f"{drive}/api/mkdir", json={"path": "/本地硬盘/x"}).json()["error"] == "OpenList 没有给这个用户权限"


# ---------- 上传和下载 ----------


def test_upload_streams_and_never_overwrites(api, files, drive) -> None:
    first = api.put(f"{drive}/content", params={"path": "/本地硬盘/照片 1.jpg"}, content=b"abc")
    assert first.json() == {"name": "照片 1.jpg", "task": None}
    assert api.put(f"{drive}/content", params={"path": "/本地硬盘/照片 1.jpg"}, content=b"def").json()["name"] == "照片 1 (2).jpg"
    assert [(one["path"], one["content"], one["length"]) for one in files.puts] == [("/本地硬盘/照片 1.jpg", b"abc", "3"), ("/本地硬盘/照片 1 (2).jpg", b"def", "3")]
    assert api.get(f"{drive}/actions").json()["items"][0]["action"] == "上传文件"


def test_large_upload_is_finished_by_openlist(api, files, drive, monkeypatch) -> None:
    import app.services.openlist as module
    monkeypatch.setattr(module, "TASK_BYTES", 2)
    assert api.put(f"{drive}/content", params={"path": "/对象存储/a.bin"}, content=b"abc").json()["task"] == "t-1"
    assert api.get(f"{drive}/api/uploads/t-1").json()["data"] == {"state": "running", "progress": 40.0, "error": ""}
    files.task = {"state": 7, "progress": 60, "error": "no space left"}
    assert api.get(f"{drive}/api/uploads/t-1").json()["data"]["state"] == "failed"


def test_upload_problems(api, files, drive) -> None:
    assert api.put(f"{drive}/content", params={"path": "/没有/a"}, content=b"a").status_code == 404
    assert api.put(f"{drive}/content", params={"path": "/"}, content=b"a").status_code == 400
    files.expire()
    files.password = "changed"
    assert api.put(f"{drive}/content", params={"path": "/对象存储/a"}, content=b"a").status_code == 409


def test_link_uses_public_address(api, files, hub) -> None:
    inner = "http://10.0.0.3:5244"
    import tests.fake_openlist as fake
    drive = f"/api/hub/services/{sign_in(api, baseUrl=HOST, shareUrl='https://pan.example.com').json()['service']['id']}"
    assert inner != fake.HOST
    link = api.get(f"{drive}/api/link", params={"path": "/本地硬盘/说明.md"}).json()["data"]
    assert link["url"].startswith("https://pan.example.com/p/") and link["url"].endswith("?sign=abc") and link["size"] == 3072
    assert api.get(f"{drive}/api/link", params={"path": "/本地硬盘/备份"}).status_code == 404


def test_relayed_download(api, files, drive) -> None:
    whole = api.get(f"{drive}/content", params={"path": "/本地硬盘/说明.md"})
    assert whole.content == b"0123456789" and "filename*=UTF-8''%E8%AF%B4%E6%98%8E.md" in whole.headers["content-disposition"]
    rest = api.get(f"{drive}/content", params={"path": "/本地硬盘/说明.md"}, headers={"range": "bytes=4-"})
    assert rest.status_code == 206 and rest.content == b"456789" and rest.headers["content-range"] == "bytes 4-9/10"
    assert api.get(f"{drive}/content", params={"path": "/本地硬盘/没有"}).status_code == 404


# ---------- 邮件附件 ----------


@pytest.fixture
def mail(api):
    return api.post("/api/hub/services/login", json={"kind": "mailpit", "name": "mp 邮箱", "baseUrl": "http://pit.example:8025"}).json()["service"]["id"]


def test_saves_attachment_from_mail(api, files, drive, mail) -> None:
    reply = api.post(f"{drive}/api/save", json={"folder": "/本地硬盘/备份", "service": mail, "message": "m1", "names": ["2"]})
    assert reply.json()["data"] == {"names": ["报表.pdf"]} and files.puts[0]["content"] == b"%PDF-1"
    assert api.post(f"{drive}/api/save", json={"folder": "/本地硬盘", "service": "other", "message": "m1", "names": ["2"]}).status_code == 404


def test_sender_rule_saves_without_reading(api, hub, files, pit, drive, mail) -> None:
    drive_id = drive.rsplit("/", 1)[1]
    items = api.post(f"{drive}/saves", json={"mail": mail, "sender": "Bill@example.com", "folder": "/本地硬盘/备份"}).json()["items"]
    assert items == [{"id": 1, "mail": mail, "sender": "bill@example.com", "folder": "/本地硬盘/备份"}]
    message = EmailMessage()
    message.set_content("见附件")
    message.add_attachment(b"%PDF-1", maintype="application", subtype="pdf", filename="账单/12月.pdf")
    client = hub.outside(hub.repository.service(mail))
    client.raw = lambda _key: message.as_bytes()
    saver = MailFiles(hub, hub.notices, lambda work: work())
    rows = client.recent()
    saver.arrived(client, rows)
    assert [one["path"] for one in files.puts] == ["/本地硬盘/备份/账单_12月.pdf"]
    assert pit.find("m1")["Read"] is False, "不能弄丢未读提醒"
    # 没存成时要说。
    files.down = True
    saver.arrived(client, rows)
    assert hub.repository.notices(limit=10)[0][0]["title"] == "附件没有存进网盘"
    files.down = False
    assert api.delete(f"{drive}/saves/1").json()["items"] == []
    saver.arrived(client, rows)
    assert len(files.puts) == 1
    api.post(f"{drive}/saves", json={"mail": mail, "sender": "a@example.com", "folder": "/x"})
    hub.delete(drive_id)
    assert hub.repository.mail_saves() == []


def test_names() -> None:
    assert free_name("a.tar", {"A.tar", "a (2).tar"}) == "a (3).tar"
    assert free_name(".env", {".env"}) == ".env (2)"
    assert full_path("/a//b/") == "/a/b" and full_path("/") == "/"
    assert safe_name("../../etc/passwd") == "_.._etc_passwd" and safe_name("..") == "附件"
    assert len(safe_name("账" * 200 + ".pdf").encode()) < 250 and safe_name("账" * 200 + ".pdf").endswith(".pdf")


def test_inline_images_are_not_attachments() -> None:
    message = EmailMessage()
    message.set_content("hi")
    message.add_alternative("<img src='cid:x'>", subtype="html")
    message.get_payload()[1].add_related(b"png", maintype="image", subtype="png", cid="<x>")
    message.add_attachment(b"zip", maintype="application", subtype="zip", filename="a.zip")
    assert attachments(message.as_bytes()) == [("a.zip", b"zip")]
