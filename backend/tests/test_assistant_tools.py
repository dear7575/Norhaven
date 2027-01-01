"""Norhaven AI 助手的工具：每个接口都有明确归类，查到的内容不带密码，要改的都先列出来。"""

import json
import re
from datetime import date, timedelta, timezone

import pytest
from sqlalchemy import text

from app.services.assistant_facts import FactReader
from app.services.assistant_ops import APP_GUIDE, CAN, DIRECT, FIELDS, GUIDE, KEPT, RISKY
from app.services.assistant_tools import MAX_RESULT, PlanBook, ToolBox, fit, tidy_result
from app.services.brief import BriefService
from app.services.docker import DockerClient, DockerService
from app.services.hub import CLIENTS, HubService
from app.services.links import LinkService
from app.services.mail_files import MailFiles
from app.services.sites import SitesClient, SiteStore
from tests.fake_clawemail import PASSWORD as CLAW_PASSWORD
from tests.fake_clawemail import FakeClawEmail
from tests.fake_komari import ACCOUNT, PASSWORD, FakeKomari
from tests.fake_mailpit import FakeMailpit
from tests.fake_npm import FakeNpm
from tests.fake_openlist import FakeOpenList
from tests.fake_renewlet import EMAIL, FakeRenewlet, item
from tests.fake_renewlet import PASSWORD as RENEW_PASSWORD
from tests.fake_substore import PATH, FakeSubStore
from tests.test_docker import row
from tests.test_hub import notices  # noqa: F401
from tests.test_rules import Bench, script  # noqa: F401


# 模拟服务里的密码、密钥和分享链接，一个都不能给模型看到。
SECRETS = (PASSWORD, CLAW_PASSWORD, RENEW_PASSWORD, "correct-horse", "dns-secret", "PEM-TEXT", "KEY-TEXT", "github-secret", "age-secret", "share-token", "very-secret-key", "discover-secret", "hidden-part", "hook-pass",
           PATH, "airport.example.com/a", "trojan://pw", "openlist-static")


def rules_of(kind: str) -> dict:
    return {f"{rule.method} {rule.path}": rule for rule in CLIENTS[kind].RULES}


@pytest.mark.parametrize("kind", list(CLIENTS))
def test_every_operation_is_sorted(kind) -> None:
    """新增接口时必须想清楚能不能给 AI 用，漏掉会在这里失败。"""

    assert set(CLIENTS) == set(GUIDE) == set(KEPT) == set(CAN)
    known, offered, kept = set(rules_of(kind)), set(GUIDE[kind]), KEPT[kind]
    assert offered | kept == known and not offered & kept
    assert DIRECT.get(kind, set()) <= offered and RISKY.get(kind, set()) <= offered and kind in CAN
    for key in DIRECT.get(kind, set()):
        assert not rules_of(kind)[key].label, "会留下记录的修改都要先确认"
    for key in offered:
        rule = rules_of(kind)[key]
        # 不改内容的 POST 要么直接做，要么有自己的名称，不会显示成看不懂的操作。
        assert rule.method == "GET" or rule.label or key in DIRECT.get(kind, set()) or key in {"POST telegram/send", "POST nginx/certificates/test-http"}


class Everything:
    """每个模块都添加了。"""

    def __init__(self, notices, monkeypatch) -> None:
        monkeypatch.setattr("app.services.hub.encryption_enabled", lambda: True)
        self.notices = notices
        self.komari, self.npm, self.claw, self.pit, self.renew, self.store, self.files = FakeKomari(), FakeNpm(), FakeClawEmail(), FakeMailpit(), FakeRenewlet(), FakeSubStore(), FakeOpenList()
        bench = self

        class Client(DockerClient):
            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, bench.docker)

        class Sites(SitesClient):
            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, SiteStore(notices.repository.engine))

        kinds = {**CLIENTS, "sites": Sites, "komari": self.komari.client, "npm": self.npm.client, "clawemail": self.claw.client, "mailpit": self.pit.client, "renewlet": self.renew.client, "substore": self.store.client,
                 "openlist": self.files.client, "docker": Client}
        self.hub = HubService(notices.repository, kinds=kinds, notices=notices)
        self.docker = DockerService(self.hub, notices)
        self.ids = {}
        for kind, name, url, form in (
            ("komari", "Komari", "https://status.example.net", {"account": ACCOUNT, "password": PASSWORD}), ("npm", "NPM", "https://npm.example.net", {"account": "me@example.com", "password": "correct-horse"}),
            ("clawemail", "邮件", "https://mail.example.net", {"password": CLAW_PASSWORD}), ("mailpit", "Mailpit", "http://mailpit.example.net:8025", {}), ("renewlet", "Renewlet", "https://renew.example.net", {"account": EMAIL, "password": RENEW_PASSWORD}),
            ("substore", "Sub-Store", f"https://sub.example.net{PATH}", {}), ("openlist", "网盘", "https://files.example.com", {"account": "me", "password": "correct-horse"}), ("docker", "容器", "", {}), ("sites", "监测", "", {}),
        ):
            self.ids[kind] = self.hub.login(None, kind, name, url, form)["service"]["id"]
        self.events: list[dict] = []
        self.reader = FactReader(self.hub, self.docker, LinkService(self.hub))
        self.box = self.new()

    def new(self, act: bool = True, rules=None, **more) -> ToolBox:
        options = {"rules": rules} if rules else {}
        return ToolBox(self.reader, PlanBook(), timezone(timedelta(hours=8)), {"app.example.com"}, act, brief=BriefService(self.hub, self.notices), saves=MailFiles(self.hub, self.notices), emit=self.events.append, **options, **more)

    def module(self, kind: str) -> str:
        return next(name for name, service in self.box.modules.items() if service["kind"] == kind)

    def do(self, *steps: tuple) -> str:
        return self.box.use("do", {"steps": [{"do": one[0], **({"body": one[1]} if len(one) > 1 else {})} for one in steps]})

    def go(self, *steps: tuple) -> list[str]:
        """列出来并全部执行，返回每一件的说明。"""

        self.box.plan = None
        said = self.do(*steps)
        assert "还没有执行" in said, said
        return [self.box.carry_out(step) for step in self.box.plan.steps]


@pytest.fixture
def all_in(notices, monkeypatch):  # noqa: F811
    CLIENTS["substore"].flows.clear()
    return Everything(notices, monkeypatch)


def test_nothing_read_shows_a_secret(all_in) -> None:
    all_in.claw.add("登录", "482913")
    all_in.pit.add("p1", ["me@example.com"], "账单", "打开 https://pay.example.com/bill?token=abc 付款")
    for name, service in all_in.box.modules.items():
        for key in GUIDE[service["kind"]]:
            method, _, path = key.partition(" ")
            rule = rules_of(service["kind"])[key]
            if method != "GET" or rule.label or "{" in path:
                continue
            all_in.box.size = 0
            found = all_in.box.use("read", {"path": f"{name}/{path}"})
            assert not any(secret in found for secret in SECRETS), (key, found)
            # 模拟服务没有做的几个接口除外，其余都读得到。
            if found.startswith("没有成功"):
                assert service["kind"] in {"npm", "komari", "clawemail", "substore", "renewlet", "openlist"}, (key, found)
    m = all_in.module
    assert "https://airport.example.com/***" in all_in.box.use("read", {"path": f"{m('substore')}/sub/主力"})
    assert "trojan://***" in all_in.box.use("read", {"path": f"{m('substore')}/sub/自建"})
    assert "pay.example.com/bill?***" in all_in.box.use("read", {"path": f"{m('mailpit')}/message/p1"})
    assert "自己在 App 里做" in all_in.box.use("read", {"path": f"{m('substore')}/tokens"})
    assert "要用 do" in all_in.box.use("read", {"path": f"{m('substore')}/sync/artifacts"})


def test_everything_can_be_listed(all_in) -> None:
    everything = all_in.box.use("look", {"things": ["nodes", "renew", "proxies", "watched", "containers", "notices", "mails"]})
    assert "香港" in everything and "blog.example.com" in everything and "香港 VPS" in everything and not any(secret in everything for secret in SECRETS)
    for name, service in all_in.box.modules.items():
        listed = all_in.box.use("ops", {"module": name})
        assert all(key in listed for key in GUIDE[service["kind"]]) and not any(f"{key}：" in listed for key in KEPT[service["kind"]])
    listed = all_in.box.use("ops", {"module": "app"})
    assert all(key in listed for key in APP_GUIDE)
    looking = all_in.new(act=False)
    assert "POST" not in looking.use("ops", {"module": "app"}) and "POST" not in looking.use("ops", {"module": all_in.module("npm")}) and "没有这个工具" in looking.use("do", {"steps": [{"do": "DELETE p1"}]})


def test_renewals_by_month(all_in, monkeypatch) -> None:
    """手动续费的要给现在这一期的日期，不是续费以后的；过期没续的也要说。"""

    monkeypatch.setattr("app.services.renewlet.RenewletClient._today", lambda *_: date(2027, 1, 1))
    all_in.renew.items = {one["id"]: one for one in [
        {**item("vps", "香港 VPS", "8", "USD", 0), "nextBillingDate": "2027-01-05"},
        {**item("year", "域名", "120", "CNY", 0, billingCycle="annual"), "nextBillingDate": "2027-01-31"},
        {**item("auto", "音乐会员", "15", "CNY", 0, autoRenew=True), "nextBillingDate": "2027-02-03"},
        {**item("late", "忘了续的", "9", "CNY", 0), "nextBillingDate": "2026-12-30"},
        {**item("gone", "不用了的", "30", "CNY", 0, status="cancelled"), "nextBillingDate": "2027-01-09"},
    ]}
    found = json.loads(all_in.box.use("look", {"things": ["renew"]}))
    rows = {row["名称"]: row for row in found["续费"]}
    assert [(rows[name]["到期日"], rows[name]["状态"], rows[name].get("还剩几天")) for name in ("香港 VPS", "域名", "音乐会员")] == [("2027-01-05", "使用中", 4), ("2027-01-31", "使用中", 30), ("2027-02-03", "使用中", 33)]
    assert rows["忘了续的"]["状态"] == "已过期，还没续费" and rows["忘了续的"]["过期几天"] == 2
    assert rows["不用了的"]["状态"] == "已取消" and "还剩几天" not in rows["不用了的"]
    due = found["要付款的"][0]
    assert [text.split(" ", 1)[1] for text in due["本月（2027-01）从今天起要付"]] == ["香港 VPS，2027-01-05", "域名，2027-01-31"]
    assert [text.split(" ", 1)[1] for text in due["下个月（2027-02）要付"]] == ["香港 VPS，2027-02-05", "音乐会员，2027-02-03"]
    assert [text.split(" ", 1)[1] for text in due["过期还没续"]] == ["忘了续的，2026-12-30 到期"]
    all_in.renew.items = {}
    assert json.loads(all_in.box.use("look", {"things": ["renew"]}))["要付款的"][0]["本月（2027-01）从今天起要付"] == "没有"


def test_stopped_ones_are_listed(all_in) -> None:
    """停用的站点和暂停监测的网址也要看得到，否则会回答“没有”。"""

    found = json.loads(all_in.box.use("look", {"things": ["proxies"]}))
    assert {row["名称"]: row["状态"] for row in found["站点"]}["old.example.com"] == "已停用"
    service = next(one for one in all_in.box.modules.values() if one["kind"] == "sites")
    with all_in.hub.repository.engine.begin() as connection:
        connection.execute(text("INSERT INTO sites (service_id, name, url, every, keyword, slow_ms, enabled) VALUES (:id, '旧博客', 'https://old.example.com', 60, '', 5000, 0)"), {"id": service["id"]})
    found = json.loads(all_in.box.use("look", {"things": ["watched"]}))
    assert {row["名称"]: row["状态"] for row in found["网址监测"]}["旧博客"] == "已暂停监测"


def test_sites_of_the_proxy(all_in) -> None:
    all_in.box.use("look", {"things": ["proxies"]})
    refs = {ref["name"]: key for key, ref in all_in.box.facts.refs.items()}
    blog = refs["blog.example.com"]
    said = all_in.do((f"PUT {blog}", {"forward_port": 8081}), (f"DELETE {blog}",))
    assert "还没有执行" in said
    change, delete = all_in.box.plan.steps
    assert (change.title, change.target, change.details, change.danger) == ("修改代理站点", "blog.example.com", [{"label": "端口", "value": "8081"}], False)
    assert (delete.title, delete.danger) == ("删除代理站点", True)
    assert all_in.npm.data["proxy-hosts"][1]["forward_port"] == 8080, "还没有确认"
    all_in.box.carry_out(change)
    assert all_in.npm.data["proxy-hosts"][1]["forward_port"] == 8081
    assert all_in.hub.repository.actions(all_in.ids["npm"])[0]["action"] == "修改代理站点（AI）"
    # App 自己要经过的站点，AI 也不能停用。
    all_in.box.plan = None
    refused = all_in.do((f"DELETE {refs['app.example.com']}",))
    assert "手机会连不上" in refused and all_in.box.plan is None


def test_containers(all_in) -> None:
    made = all_in.hub.send(all_in.ids["docker"], "POST", ["hosts"], {}, {"name": "东京 02", "allow": ["restart"]}, set())["data"]
    all_in.docker.report(all_in.docker.find(made["token"])[0], {"version": "4.6.0", "allow": ["restart"], "containers": [row("nginx"), row("db", state="exited")]})
    assert "nginx" in all_in.box.use("look", {"things": ["containers"]})
    key = next(key for key, ref in all_in.box.facts.refs.items() if ref["name"] == "nginx")
    assert "还没有执行" in all_in.do((f"POST {key}/restart",))
    step = all_in.box.plan.steps[0]
    assert (step.title, step.target, step.danger) == ("重启容器", "nginx（东京 02）", False)
    assert not all_in.docker.store.active(), "还没有确认"
    # 停下来不再等，容器那边照样做完。
    with pytest.raises(RuntimeError, match="还没有做完"):
        all_in.box.carry_out(step, lambda: True)
    assert [(task["container"], task["action"]) for task in all_in.docker.store.active()] == [("nginx", "restart")]
    assert "自己在 App 里做" in all_in.do((f"POST {all_in.module('docker')}/hosts", {"name": "新的"}))


def test_mail_and_drive(all_in) -> None:
    all_in.pit.add("p1", ["me@example.com"], "账单", "35 元", sender="bank@example.com", files=[{"PartID": "2", "FileName": "bill.pdf", "Size": 3}])
    all_in.box.use("look", {"things": ["mails"]})
    key = next(key for key, ref in all_in.box.facts.refs.items() if ref["name"] == "账单")
    m = all_in.module
    assert "已完成：标记已读" in all_in.do((f"POST {m('mailpit')}/messages/read", {"ids": [key]})) and all_in.pit.find("p1")["Read"]
    assert "还没有执行" in all_in.do((f"POST {m('mailpit')}/messages/delete", {"ids": [key]}), (f"POST {m('openlist')}/save", {"mail": key, "folder": "/本地硬盘", "names": ["2"]}), (f"POST {m('mailpit')}/messages/clear", {}))
    delete, save, clear = all_in.box.plan.steps
    assert (delete.target, delete.danger) == ("账单（bank@example.com）", True) and not save.danger and clear.danger and clear.details == [{"label": "范围", "value": "全部邮件"}]
    all_in.box.files["图.png"] = lambda: b"123"
    assert all_in.go((f"POST app/files/{m('openlist')}", {"file": "图.png", "folder": "/本地硬盘"})) == ["存成了 图.png"]
    assert "这次发来的文件有：图.png" in all_in.do((f"POST app/files/{m('openlist')}", {"file": "别的.png", "folder": "/本地硬盘"}))
    all_in.go((f"POST app/saves/{m('openlist')}", {"mail": m("mailpit"), "sender": "bank@example.com", "folder": "/本地硬盘"}))
    saved = all_in.box.saves.rules(all_in.ids["openlist"])
    assert saved[0]["sender"] == "bank@example.com"
    all_in.go((f"DELETE app/saves/{m('openlist')}/{saved[0]['id']}",))
    assert all_in.box.saves.rules(all_in.ids["openlist"]) == []


def test_node_changes(all_in) -> None:
    m = all_in.module("komari")
    all_in.box.use("look", {"things": ["nodes"]})
    key = next(key for key, ref in all_in.box.facts.refs.items() if ref["name"] == "香港")
    assert "负载" in all_in.box.use("read", {"path": f"{key}/history?hours=24"})
    all_in.go((f"PATCH {key}", {"remark": "主力"}), ("PUT app/pause", {"ref": key, "minutes": 60}), (f"PUT app/alerts/{m}", {"rules": {"disk": {"on": True, "limit": 90, "seconds": 0}}}))
    assert all_in.komari.nodes["hk"]["remark"] == "主力"
    alerts = all_in.hub.alerts.describe(all_in.ids["komari"])
    assert alerts["nodes"][0]["node"] == "hk" and alerts["nodes"][0]["paused"] and alerts["rules"]["disk"]["limit"] == 90 and alerts["rules"]["offline"]["on"]
    assert all_in.box.plan.steps[2].details[0] == {"label": "硬盘", "value": "提醒，到 90%"}


def test_own_functions(all_in, notices) -> None:  # noqa: F811
    source = notices.repository.add_source("备份脚本")
    notices.receive(notices.repository.source(source), "备份失败", "磁盘满了", alert=True)
    assert "备份失败" in all_in.box.use("read", {"path": "app/notices?unread=true"})
    assert "已完成：标记已读 1 条" in " ".join(all_in.do(("POST app/notices/read", {"notice": "t1"})).split())
    assert notices.repository.unread_count() == 0
    all_in.go((f"PATCH app/sources/{source}", {"level": "silent", "nightMute": True}), ("PUT app/brief", {"on": True, "at": "08:00"}), ("DELETE t1",), (f"DELETE app/sources/{source}",))
    assert [step.danger for step in all_in.box.plan.steps] == [False, False, True, True]
    assert all_in.box.plan.steps[0].details == [{"label": "提醒方式", "value": "不响"}, {"label": "夜里不响", "value": "是"}] and all_in.box.plan.steps[2].target == "备份失败"
    assert notices.repository.source(source) is None and notices.repository.notices(10)[1] == 0 and all_in.box.brief.describe()["at"] == "08:00"
    assert "模块的设置里移除" in all_in.do((f"DELETE app/sources/{notices.repository.sources()[0]['id']}",))
    all_in.go((f"PATCH app/modules/{all_in.module('npm')}", {"on": False}))
    assert not all_in.hub.repository.service(all_in.ids["npm"])["enabled"]
    all_in.box = all_in.new()
    all_in.go(("PATCH app/modules/NPM", {"on": True}))
    assert all_in.hub.repository.service(all_in.ids["npm"])["enabled"]


def test_rules_and_scripts(notices, monkeypatch) -> None:  # noqa: F811
    found = Everything(notices, monkeypatch)
    from app.services.bot_menu import BotMenus
    from app.services.rules import RuleService

    rules = RuleService(found.hub, notices, found.docker, BotMenus())
    found.box = found.new(rules=rules)
    found.box.use("look", {"things": ["nodes"]})
    body = {"name": "流量到 90%", "when": {"type": "node", "ref": "n1", "metric": "traffic", "limit": 90}, "then": [{"type": "notify"}]}
    found.go(("POST app/rules", body), ("PUT app/quiet", {"on": True, "from": "23:00", "to": "07:00"}))
    shown = {one["label"]: one["value"] for one in found.box.plan.steps[0].details}
    assert shown["就"] == "通知我" and "流量到 90%" in shown["如果"] and shown["执行方式"] == "先问我"
    rule = rules.describe()["items"][0]
    assert rule["when"]["id"] in {"hk", "jp"} and rules.quiet()["on"]
    found.go((f"PATCH app/rules/{rule['id']}", {"on": False}), (f"DELETE app/rules/{rule['id']}",))
    assert rules.describe()["items"] == []
    assert "没有这种条件" in found.do(("POST app/rules", {"when": {"type": "node", "ref": "n1", "metric": "温度"}, "then": [{"type": "notify"}]}))


def test_script_menu_stops_at_confirmation(bench, script) -> None:  # noqa: F811
    box = ToolBox(FactReader(bench.hub, bench.docker, LinkService(bench.hub)), PlanBook(), timezone.utc, set(), True, rules=bench.rules)
    assert "线路" in box.use("read", {"path": f"app/sources/{script.id}/menu"})
    said = box.use("do", {"steps": [{"do": f"POST app/sources/{script.id}/menu", "body": {"steps": ["线路", "切到备用线路"]}}]})
    assert "还没有执行" in said and script.pressed == []
    assert box.plan.steps[0].details[1] == {"label": "依次按", "value": "线路 → 切到备用线路"}
    assert "自己按确认" in box.carry_out(box.plan.steps[0])
    assert script.pressed == ["线路", "切到备用线路"], "确认只能由用户按"
    assert "要你自己按" in box.use("do", {"steps": [{"do": f"POST app/sources/{script.id}/menu", "body": {"steps": ["线路", "确认"]}}]})


@pytest.fixture
def bench(notices):  # noqa: F811
    found = Bench(notices)
    yield found
    found.rules.shutdown()


def test_long_results_are_cut_with_a_note() -> None:
    found = fit({"items": [{"name": f"第 {index} 项", "text": "字" * 100} for index in range(1000)], "total": 1000})
    assert len(found) < MAX_RESULT + 200 and found.startswith("（items有 1000 项，只显示前")
    json.loads(found.partition("）")[2])
    assert len(fit({"text": "字" * 100_000})) < MAX_RESULT + 100


def test_results_are_tidied() -> None:
    assert tidy_result({"html": "<style>a</style><p>你好 <b>世界</b></p>", "token": "abc", "hasToken": True, "empty": None, "rows": []}) == {"text": "你好 世界", "token": "***", "hasToken": True}
    assert tidy_result({"html": "<p>一样的</p>", "text": "一样的"}) == {"text": "一样的"}
    assert "0a1b" not in tidy_result("uuid: 0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f")


def test_fields_have_names() -> None:
    """说明里写到的常用内容，确认时都显示成看得懂的名称。"""

    for kind in ("clawemail", "sites"):
        for doc in GUIDE[kind].values():
            for name in re.findall(r"[{,]\s*([a-zA-Z_]+)", doc.partition("}")[0]) if doc.startswith("{") else []:
                assert name in FIELDS or name in {"connectionId", "commLevel", "extReceiveType", "extSendType", "mailId"}, name
