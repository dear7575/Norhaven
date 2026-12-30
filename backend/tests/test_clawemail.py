import json

import httpx
import pytest

import app.services.hub as hub_module
from app.db.hub_repository import HubRepository, service_source_id
from app.db.settings_repository import create_settings_engine
from app.services.clawemail_watcher import ClawEmailWatcher
from app.services.hub import HubMonitor, HubService, is_internal
from app.services.mail_monitor import MailMonitor, mail_monitor
from app.services.notices import NoticeService
from tests.fake_clawemail import PASSWORD, FakeClawEmail
from tests.fake_mailpit import FakeMailpit


HOST = "http://clawemail:3000"


class Outbox:
    """记下发往手机、Telegram 和各个页面的内容。"""

    def __init__(self) -> None:
        self.pushed: list[dict] = []
        self.events: list[dict] = []

    def broadcast(self, payload, label) -> None:
        (self.events if payload == "notice" else self.pushed).append(label if payload == "notice" else payload)

    def send_message(self, _text: str) -> None:
        pass


@pytest.fixture
def outbox():
    return Outbox()


@pytest.fixture
def claw():
    claw = FakeClawEmail()
    claw.add("欢迎使用")
    return claw


@pytest.fixture
def pit():
    return FakeMailpit()


@pytest.fixture
def hub(tmp_path, monkeypatch, claw, pit, outbox):
    monkeypatch.setattr(hub_module, "encryption_enabled", lambda: True)
    repository = HubRepository(create_settings_engine(f"sqlite:///{(tmp_path / 'hub.db').as_posix()}"))
    return HubService(repository, kinds={"clawemail": claw.client, "mailpit": pit.client}, notices=NoticeService(repository, outbox, outbox, outbox))


@pytest.fixture
def api(test_client, hub, monkeypatch):
    import app.api.hub as module

    monkeypatch.setattr(module, "hub_service", hub)
    return test_client


def sign_in(api, **values):
    return api.post("/api/hub/services/login", json={"kind": "clawemail", "name": "邮件", "baseUrl": HOST, "password": PASSWORD, **values})


@pytest.fixture
def service(api):
    return f"/api/hub/services/{sign_in(api).json()['service']['id']}"


def overview(api, hub) -> dict:
    hub.statuses.clear()
    return next(one for one in api.get("/api/hub/overview").json()["items"] if one["kind"] == "clawemail")


# ---------- 连接 ----------


def test_password_is_checked_kept_and_never_returned(api, hub) -> None:
    assert "请填写" in sign_in(api, password="").text
    assert "管理密码不正确" in sign_in(api, password="wrong").text
    # 请求头里不能写中文，不能因此出错。
    assert "管理密码不正确" in sign_in(api, password="密码").text
    reply = sign_in(api, shareUrl="mail.example.com")
    shown = reply.json()["service"]
    assert (shown["baseUrl"], shown["shareUrl"]) == (HOST, "https://mail.example.com")
    assert PASSWORD not in reply.text and PASSWORD not in api.get("/api/hub/overview").text
    # 只改名称时不用重填密码；换了地址就要重填，免得把密码发到别处。
    assert sign_in(api, id=shown["id"], name="我的邮件", password="").json()["service"]["name"] == "我的邮件"
    assert sign_in(api, id=shown["id"], baseUrl="http://other:3000", password="").status_code != 200
    assert json.loads(hub.repository.services()[0]["secret"])["password"] == PASSWORD


def test_only_one_can_be_added(api, service) -> None:
    assert "已经添加过邮件了" in sign_in(api).text


def test_wrong_or_old_sites_are_explained(api, claw) -> None:
    claw.outdated = True
    assert "版本太旧" in sign_in(api).text
    claw.broken = httpx.Response(404, json={"detail": "Not Found"})
    assert "没有找到 ClawEmail" in sign_in(api).text
    claw.broken = httpx.Response(200, json={"hello": 1})
    assert "不是 ClawEmail" in sign_in(api).text


def test_address_without_scheme(api) -> None:
    assert [is_internal(one) for one in ("clawemail:3000", "host.docker.internal:3000", "192.168.1.5", "100.100.1.2:3000", "mail.example.com", "8.8.8.8")] == [
        True, True, True, True, False, False]
    assert sign_in(api, baseUrl="clawemail:3000").json()["service"]["baseUrl"] == HOST


# ---------- 转发 ----------


def test_reads_and_filters(api, service, claw) -> None:
    listed = api.get(f"{service}/api/mails", params={"limit": 10, "codes": "true", "token": "x"})
    assert [one["subject"] for one in listed.json()["data"]["items"]] == ["欢迎使用"]
    # 只带上列出的参数。
    assert claw.requests[-1][:3] == ("GET", "mails", {"limit": "10", "codes": "true"})
    api.get(f"{service}/api/mails/mailbox-summary", params={"connectionId": "c1", "mailbox": "a@x.com,b@x.com"})
    assert claw.requests[-1][1] == "mails/mailbox-summary"


@pytest.mark.parametrize(("method", "path"), [
    ("GET", "hub/overview"), ("GET", "inbucket/settings"), ("GET", "mails/1/attachments/2"), ("POST", "telegram/webhook"), ("GET", "notices"),
])
def test_other_endpoints_are_refused(api, service, claw, method, path) -> None:
    before = len(claw.requests)
    assert api.request(method, f"{service}/api/{path}").status_code == 404
    assert len(claw.requests) == before


def test_errors_are_readable(api, service, claw) -> None:
    assert "已经被删除" in api.get(f"{service}/api/mails/99").json()["error"]
    reply = api.post(f"{service}/api/send", json={"from": "x@y.com", "to": ["b@example.com"], "body": "秘密内容"})
    assert (reply.status_code, reply.json()["error"]) == (400, "填写的内容不正确")
    claw.broken = httpx.Response(500, json={"error": "Claw 登录已失效"})
    assert api.get(f"{service}/api/connections").json()["error"] == "Claw 登录已失效"
    claw.broken, claw.password = None, "changed"
    # App 收到 401 会当成自己的密码不对，所以换成别的状态。
    assert api.get(f"{service}/api/connections").status_code == 409


def test_changed_password_shows_up_at_once(api, service, claw) -> None:
    state = lambda: api.get("/api/hub/overview").json()["items"][0]["state"]
    assert state() == "ok"
    claw.password = "changed"
    assert state() == "ok", "一分钟内沿用刚才的结果"
    api.get(f"{service}/api/connections")
    assert state() == "login"


def test_changes_are_recorded_without_content(api, service, claw) -> None:
    mail_id = claw.add()
    api.post(f"{service}/api/send", json={"from": "a@claw.163.com", "to": ["b@example.com"], "body": "秘密内容"})
    api.delete(f"{service}/api/mails/{mail_id}")
    api.post(f"{service}/api/mails/mark-read")
    actions = api.get(f"{service}/actions")
    assert [(one["action"], one["target"]) for one in actions.json()["items"]] == [("删除邮件", f"邮件 {mail_id}"), ("发送邮件", "b@example.com")]
    assert "秘密内容" not in actions.text


def test_attachment_download(api, service) -> None:
    reply = api.get(f"{service}/files/1/2.3")
    assert reply.content == b"%PDF" and "%E6%8A%A5%E8%A1%A8.pdf" in reply.headers["content-disposition"]
    assert reply.headers["content-type"] == "application/octet-stream"
    assert api.get(f"{service}/files/new/1").status_code == 400


# ---------- 概况 ----------


def test_overview_counts_and_lost_accounts(api, hub, service, claw, outbox) -> None:
    found = overview(api, hub)
    assert (found["summary"], found["counts"], found["issues"]) == ("1 封未读", {"unread": 1, "total": 1}, [])
    claw.connections[0]["status"] = "disconnected"
    monitor = HubMonitor(hub, hub.notices)
    monitor.check_once()
    assert [(one["title"], one["alert"]) for one in outbox.pushed] == [("Claw 连接已断开", True)]


def test_one_failing_check_does_not_stop_the_others(hub, monkeypatch) -> None:
    monitor = HubMonitor(hub, hub.notices)
    done: list[str] = []

    def broken() -> None:
        done.append("check")
        raise RuntimeError("数据库忙")

    def last() -> None:
        done.append("clean")
        monitor.stop_event.set()

    monkeypatch.setattr(monitor, "check_once", broken)
    monkeypatch.setattr(monitor, "check_menus", lambda: done.append("menus"))
    monkeypatch.setattr(hub.repository, "delete_expired", last)
    monitor._run()
    assert done == ["check", "menus", "clean"]


def test_own_logout_is_not_reported(api, hub, service, outbox) -> None:
    api.post(f"{service}/api/connections/c1/logout")
    HubMonitor(hub, hub.notices).check_once()
    assert outbox.pushed == []
    assert overview(api, hub)["issues"][0]["target"] == "accounts"


# ---------- 新邮件提醒 ----------


@pytest.fixture
def watcher(hub, service, claw):
    return ClawEmailWatcher(service.rsplit("/", 1)[1], hub, hub.notices, claw.http)


def test_only_new_mail_reminds_once(watcher, claw, outbox) -> None:
    watcher.check()
    assert outbox.pushed == []
    mail_id = claw.add("登录验证码", code="482913")
    claw.add("旧邮件", old=True)
    watcher.check()
    watcher.check()
    assert len(outbox.pushed) == 1
    sent = outbox.pushed[0]
    assert (sent["title"], sent["body"]) == ("验证码 482913 · Example", "登录验证码\n发给 a@claw.163.com")
    assert sent["mail"] == {"id": mail_id, "serviceId": watcher.service_id, "code": "482913"} and sent["kind"] == "clawemail"


def test_many_mails_are_merged(watcher, claw, outbox) -> None:
    watcher.check()
    for index in range(8):
        claw.add(f"第 {index} 封")
    watcher.check()
    assert [one["title"] for one in outbox.pushed] == ["收到 8 封新邮件"]
    assert outbox.pushed[0]["body"].splitlines()[0] == "第 7 封"


def test_mail_read_elsewhere_withdraws_the_reminder(watcher, claw, hub, outbox) -> None:
    watcher.check()
    mail_id = claw.add()
    watcher.check()
    source = service_source_id(watcher.service_id)
    assert hub.repository.unread_mails(source) == [mail_id]
    claw.find(mail_id)["read_at"] = "now"
    outbox.events.clear()
    watcher.check()
    assert hub.repository.unread_mails(source) == [] and outbox.events[0]["type"] == "notice_read"


def test_reading_in_the_app_withdraws_the_reminder(api, service, watcher, claw, hub) -> None:
    watcher.check()
    first, _ = claw.add(), claw.add()
    watcher.check()
    source = service_source_id(watcher.service_id)
    api.get(f"{service}/api/mails/{first}")
    assert first not in hub.repository.unread_mails(source)
    api.post(f"{service}/api/mails/mark-read")
    assert hub.repository.unread_mails(source) == []


def test_deleted_latest_or_new_database_does_not_break(watcher, claw, outbox) -> None:
    claw.add()
    watcher.check()
    claw.mails.pop()
    watcher.check()
    claw.add("之后的")
    watcher.check()
    assert [one["body"].splitlines()[0] for one in outbox.pushed] == ["之后的"]


def test_disabled_module_stays_quiet(api, service, watcher, claw, outbox) -> None:
    watcher.check()
    api.patch(service, json={"enabled": False})
    claw.add()
    before = len(claw.requests)
    watcher.check()
    assert len(claw.requests) == before
    # 重新启用后不补发停用期间的。
    api.patch(service, json={"enabled": True})
    watcher.check()
    assert outbox.pushed == []


def test_live_event_triggers_check(watcher, claw, hub, outbox) -> None:
    watcher.SETTLE_SECONDS = 0
    watcher.check()
    claw.add("新的")
    watcher.listen(watcher.service())
    assert [one["body"].splitlines()[0] for one in outbox.pushed] == ["新的"]
    assert ("GET", "events", {}, None) in claw.requests


def test_both_mail_modules_are_watched(hub, service) -> None:
    assert set(mail_monitor.kinds) == {"clawemail", "mailpit"}
    started = []

    class Watcher(ClawEmailWatcher):
        def _run(self) -> None:
            started.append(self.service_id)

    monitor = MailMonitor(hub, {"clawemail": Watcher})
    monitor.refresh()
    monitor.refresh()
    assert started == [service.rsplit("/", 1)[1]]
    monitor.shutdown()


# ---------- 与单独接入的 Mailpit 不重复 ----------


@pytest.fixture
def both(api, service, claw, pit):
    pit.add("m1", ["a@pit.example"], "Hello", minutes=60)
    api.post("/api/hub/services/login", json={"kind": "mailpit", "name": "Mailpit", "baseUrl": "http://mailpit:8025"})
    claw.add("来自 Mailpit", mailpit=True)
    return service


def test_same_mailpit_is_left_out(api, hub, both, claw, watcher, outbox) -> None:
    assert overview(api, hub)["counts"]["total"] == 2
    claw.mailpit_ids = {"m1"}
    assert overview(api, hub)["counts"]["total"] == 1
    listed = api.get(f"{both}/api/mails").json()["data"]["items"]
    assert [one["subject"] for one in listed] == ["欢迎使用"]
    watcher.check()
    claw.add("又一封", mailpit=True)
    watcher.check()
    assert outbox.pushed == []
    # 改成同步另一个 Mailpit 后，两边不再重复。
    claw.mailpit_ids = set()
    assert overview(api, hub)["counts"]["total"] == 3


def test_mailpit_changes_take_effect_at_once(api, both, claw) -> None:
    total = lambda: next(one for one in api.get("/api/hub/overview").json()["items"] if one["kind"] == "clawemail")["counts"]["total"]
    claw.mailpit_ids = {"m1"}
    assert total() == 1
    mailpit = next(one["id"] for one in api.get("/api/hub/overview").json()["items"] if one["kind"] == "mailpit")
    api.delete(f"/api/hub/services/{mailpit}")
    assert total() == 2


def test_unreachable_mailpit_keeps_the_answer(api, hub, both, claw, pit) -> None:
    claw.mailpit_ids = {"m1"}
    overview(api, hub)
    pit.broken = 500
    assert overview(api, hub)["counts"]["total"] == 1
    # 移除 Mailpit 后，那些邮件回到“邮件”里。
    mailpit = next(one for one in hub.repository.services() if one["kind"] == "mailpit")
    hub.delete(mailpit["id"])
    assert overview(api, hub)["counts"]["total"] == 2
