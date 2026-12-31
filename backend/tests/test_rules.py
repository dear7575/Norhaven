import asyncio
import json
import threading
import time

import pytest

from app.services.bot_menu import BotMenus
from app.services.docker import DockerClient, DockerService
from app.services.hub import HubService
from app.services.npm import NpmClient
from app.services.outside import Rule, ServiceError
from app.services.rules import RuleService, tidy
from tests.test_docker import row
from tests.test_hub import notices  # noqa: F401


# 北京时间 2027-01-15 16:00。
NOW = 1_800_000_000


class Nodes:
    """假的 Komari。"""

    rows: list[dict] = []
    broken = False

    def __init__(self, _url: str, _secret: str) -> None:
        pass

    def nodes(self) -> list[dict]:
        if self.broken:
            raise ServiceError("连不上")
        return self.rows


class Certs(NpmClient):
    """假的反向代理，只有证书。"""

    asked: list[str] = []
    days = 5
    fails = False
    RULES = [Rule("POST", "nginx/certificates/{id}/renew", "续期证书", slow=True)]

    def certificates(self) -> list[dict]:
        return [{"id": "7", "name": "blog.example.com", "days": self.days}, {"id": "8", "name": "a.example.com", "days": 60}]

    def guard(self, rule, segments, body, hosts) -> str:
        return "blog.example.com"

    def send(self, rule, segments, query, body):
        self.asked.append(segments[2])
        if self.fails:
            raise ServiceError("签发失败")
        return {}


def node(name: str = "香港 01", online: bool = True, used: int = 10, **values) -> dict:
    return {"id": name, "name": name, "online": online, "cpu": 10, "ram": 10, "ramTotal": 100, "disk": 10, "diskTotal": 100, "trafficUsed": used, "trafficLimit": 100, **values}


class Bench:
    def __init__(self, notices) -> None:
        self.notices, self.now = notices, NOW
        bench = self
        Nodes.rows, Nodes.broken, Certs.asked, Certs.days, Certs.fails = [node()], False, [], 5, False

        class Client(DockerClient):
            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, bench.docker)

        self.hub = HubService(notices.repository, Nodes, kinds={"docker": Client, "npm": Certs}, notices=notices)
        self.hub.clock = lambda: self.now
        self.docker = DockerService(self.hub, notices, lambda: self.now)
        self.menus = BotMenus()
        self.komari = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
        self.box = self.hub.login(None, "docker", "容器", "", {})["service"]["id"]
        self.npm = notices.repository.add_service("npm", "NPM", "https://npm.example.com", "{}")
        made = self.hub.send(self.box, "POST", ["hosts"], {}, {"name": "东京 02", "allow": ["restart", "update"]}, set())["data"]
        self.host, self.token = made["id"], made["token"]
        self.restart()

    def restart(self) -> None:
        self.rules = RuleService(self.hub, self.notices, self.docker, self.menus, lambda: self.now)

    def report(self, *rows: dict) -> None:
        self.docker.report(self.docker.find(self.token)[0], {"version": "4.4.0", "allow": ["restart", "update"], "containers": list(rows)})

    def add(self, when: dict, *then: dict, **values) -> str:
        return self.rules.save(None, {"when": when, "then": list(then), **values})["id"]

    def check(self, after: int = 60) -> list[str]:
        """过一会儿再判断一次，等执行完，返回新的通知标题。"""

        before = self.notices.repository.notices(1)[1]
        self.now += after
        self.rules.check()
        self.settle()
        rows, total = self.notices.repository.notices(50)
        return [item["title"] for item in rows[:total - before]]

    def settle(self) -> None:
        until = time.monotonic() + 5
        while self.rules.busy and time.monotonic() < until:
            time.sleep(0.005)

    def wait(self, state: str) -> dict:
        until = time.monotonic() + 5
        while time.monotonic() < until:
            if self.runs() and self.runs()[0]["state"] == state:
                return self.runs()[0]
            time.sleep(0.005)
        raise AssertionError(self.runs())

    def runs(self) -> list[dict]:
        return self.rules.describe()["runs"]

    def last(self) -> dict:
        return self.notices.repository.notices(1)[0][0]

    def traffic(self, limit: int = 90, **values) -> dict:
        return {"type": "node", "service": self.komari, "id": "香港 01", "name": "香港 01", "metric": "traffic", "limit": limit, **values}

    def container(self, state: str = "stopped", name: str = "pg-backup", **values) -> dict:
        return {"type": "container", "service": self.box, "id": f"{self.host}/{name}" if name else "", "name": name, "state": state, **values}

    def start(self, name: str = "pg-backup") -> dict:
        return {"type": "container", "service": self.box, "id": f"{self.host}/{name}", "name": name, "action": "start"}


@pytest.fixture(autouse=True)
def quick(monkeypatch) -> None:
    monkeypatch.setattr("app.services.rules.POLL_SECONDS", 0.01)


@pytest.fixture
def bench(notices):  # noqa: F811
    found = Bench(notices)
    yield found
    found.rules.shutdown()


NOTIFY = {"type": "notify"}


# ---------- 触发 ----------


def test_fires_once_until_it_recovers(bench) -> None:
    bench.add(bench.traffic(), NOTIFY, name="流量快用完", limit=5)
    assert bench.check() == []
    Nodes.rows = [node(used=91)]
    assert bench.check() == ["流量快用完"]
    assert bench.last()["body"] == "香港 01 的流量 91%。"
    assert bench.check() == [] and bench.check() == []
    # 只降一点不算恢复。
    Nodes.rows = [node(used=88)]
    bench.check()
    Nodes.rows = [node(used=91)]
    assert bench.check() == []
    Nodes.rows = [node(used=1)]
    bench.check()
    Nodes.rows = [node(used=95)]
    assert bench.check() == ["流量快用完"]


def test_progress_survives_restart_and_outage(bench) -> None:
    bench.add(bench.traffic(), NOTIFY, limit=5)
    Nodes.rows = [node(used=91)]
    assert len(bench.check()) == 1
    bench.restart()
    assert bench.check() == []
    Nodes.broken = True
    assert bench.check() == []
    Nodes.broken = False
    assert bench.check() == [], "连不上不算恢复"
    Nodes.rows = [node(online=False, used=91)]
    bench.check()
    Nodes.rows = [node(used=91)]
    assert bench.check() == [], "离线时读不到流量，也不算恢复"


def test_must_last_long_enough(bench) -> None:
    bench.report(row("pg-backup", state="exited", exitCode=1))
    bench.add(bench.container(seconds=300), NOTIFY)
    assert [bench.check() for _ in range(5)] == [[]] * 5
    assert bench.check() == ["pg-backup 停了 5 分钟"]


def test_daily_limit_holds_until_tomorrow(bench) -> None:
    bench.add(bench.traffic(), NOTIFY, limit=1)
    for used in (91, 1, 91):
        Nodes.rows = [node(used=used)]
        bench.check()
    assert len(bench.runs()) == 1
    assert bench.rules.describe()["items"][0]["today"] == 1
    assert len(bench.check(after=86400)) == 1, "第二天还满足就再运行"


def test_extra_conditions(bench) -> None:
    Nodes.rows = [node(used=91, trafficResetAt="2027-01-16T00:00:00+00:00")]
    bench.add(bench.traffic(), NOTIFY, also=[{"type": "reset", "days": 3}])
    assert bench.check() == [], "明天就重置了"
    Nodes.rows = [node(used=91, trafficResetAt="2027-01-30T00:00:00+00:00")]
    assert len(bench.check()) == 1


def test_hours_condition_waits_for_the_window(bench) -> None:
    bench.report(row("app", update=True), row("norhaven", update=True, role="server"))
    bench.add(bench.container("update", ""), NOTIFY, also=[{"type": "hours", "from": "03:00", "to": "05:00"}])
    assert bench.check() == []
    # 到第二天 03:00。
    assert bench.check(after=11 * 3600) == ["任何容器 有新镜像"]
    assert [run["reason"] for run in bench.runs()] == ["app 有新镜像"], "不包括 Norhaven 自己"


def test_every_day_at_a_time(bench) -> None:
    bench.add({"type": "time", "at": "16:00"}, NOTIFY, name="过点了")
    bench.add({"type": "time", "at": "16:05"}, NOTIFY, name="还没到")
    assert bench.check() == [], "今天的 16:00 已经过了，明天再开始"
    assert bench.check(after=300) == ["还没到"] and bench.check() == []
    assert set(bench.check(after=86400)) == {"过点了", "还没到"}


def test_container_stopped_in_the_app_is_left_alone(bench) -> None:
    bench.report(row("pg-backup"))
    order = bench.hub.send(bench.box, "POST", ["hosts", bench.host, "containers", "pg-backup", "stop"], {}, None, set())["data"]
    bench.docker.result(bench.docker.find(bench.token)[0], order["id"], {"state": "done"})
    bench.report(row("pg-backup", state="exited", exitCode=137))
    bench.add(bench.container(), NOTIFY)
    assert bench.check() == []


def test_restored_rules_only_watch_changes(bench) -> None:
    Nodes.rows = [node(used=91)]
    bench.add(bench.traffic(), NOTIFY)
    bench.rules._run("UPDATE rules SET state = ''")
    assert bench.check() == [] and bench.check() == []


# ---------- 执行 ----------


def test_asks_first_by_default(bench) -> None:
    bench.report(row("pg-backup", state="exited", exitCode=1))
    bench.add(bench.container(), bench.start(), NOTIFY, name="备份停了就再启动")
    assert bench.check() == ["备份停了就再启动"]
    assert bench.last()["body"] == "pg-backup 停了。要启动 pg-backup吗？"
    run = bench.runs()[0]
    assert run["state"] == "asking" and json.loads(bench.last()["about"])["id"] == run["id"]
    assert not bench.docker.store.active(), "没有点执行就不能动"

    bench.rules.answer(run["id"], True)
    with pytest.raises(ValueError, match="已经处理过"):
        bench.rules.answer(run["id"], True)
    until = time.monotonic() + 5
    while not (task := bench.docker.claim(bench.host)) and time.monotonic() < until:
        time.sleep(0.005)
    assert (task["action"], task["container"]) == ("start", "pg-backup")
    bench.docker.result(bench.docker.find(bench.token)[0], task["id"], {"state": "done"})
    bench.settle()
    assert bench.runs()[0]["state"] == "done"
    assert bench.last()["body"] == "pg-backup 停了。已启动 pg-backup。"
    assert bench.notices.repository.actions(bench.box)[0]["action"] == "启动容器（自动）"


def test_question_goes_away_when_solved_or_too_old(bench) -> None:
    bench.report(row("pg-backup", state="exited", exitCode=1))
    rule = bench.add(bench.container(), bench.start(), limit=9)
    bench.check()
    bench.report(row("pg-backup"))
    bench.check()
    assert bench.runs()[0]["state"] == "gone"
    with pytest.raises(ValueError, match="已经恢复"):
        bench.rules.answer(bench.runs()[0]["id"], True)
    bench.report(row("pg-backup", state="exited", exitCode=1))
    bench.check()
    bench.rules._run("UPDATE rule_runs SET created_at = created_at - 90000 WHERE state = 'asking'")
    bench.check()
    assert bench.runs()[0]["state"] == "expired" or bench.runs()[1]["state"] == "expired"
    bench.rules.delete(rule)
    assert all(run["state"] != "asking" for run in bench.runs())


def test_failure_stops_the_rule_and_tells(bench) -> None:
    Certs.fails = True
    bench.add({"type": "cert", "service": bench.npm, "id": "", "days": 7}, {"type": "cert"}, NOTIFY, name="证书剩 7 天就续期", mode="auto", limit=10)
    assert bench.check() == ["证书剩 7 天就续期 没有成功"]
    assert bench.last()["body"] == "blog.example.com 的证书还有 5 天到期，签发失败。规则已停用。"
    item, run = bench.rules.describe()["items"][0], bench.runs()[0]
    assert (item["on"], item["note"], run["state"], run["error"]) == (False, "签发失败", "failed", "签发失败")
    assert [step["state"] for step in run["steps"]] == ["failed", "skipped"]
    assert bench.check() == [] and Certs.asked == ["7"]

    # 改好后重新打开会再试一次。
    Certs.fails = False
    bench.rules.turn(item["id"], True)
    assert bench.check() == ["证书剩 7 天就续期"]
    assert bench.last()["body"] == "blog.example.com 的证书还有 5 天到期。已续期 blog.example.com 的证书。"


def test_can_keep_going_after_a_failure(bench) -> None:
    Certs.fails = True
    bench.add({"type": "cert", "service": bench.npm, "id": "7", "days": 7}, {"type": "cert"}, mode="auto", fail="go")
    bench.check()
    assert bench.rules.describe()["items"][0]["on"] is True and "停用" not in bench.last()["body"]


def test_restart_continues_waiting_but_never_repeats(bench) -> None:
    bench.report(row("pg-backup", state="exited", exitCode=1))
    bench.add(bench.container(), bench.start(), mode="auto")
    bench.now += 60
    bench.rules.check()
    until = time.monotonic() + 5
    while not (task := bench.docker.claim(bench.host)) and time.monotonic() < until:
        time.sleep(0.005)
    bench.rules.shutdown()
    bench.settle()
    assert bench.runs()[0]["state"] == "running"

    bench.restart()
    bench.docker.result(bench.docker.find(bench.token)[0], task["id"], {"state": "done"})
    bench.rules.start()
    bench.settle()
    assert bench.runs()[0]["state"] == "done"
    assert len(bench.docker.store.all("SELECT * FROM docker_tasks")) == 1

    # 不知道有没有做完的，不能再做一次。
    steps = [{"type": "cert", "service": bench.npm, "id": "7", "name": "", "label": "续期证书", "state": "running"}]
    bench.rules._run("UPDATE rule_runs SET state = 'running', steps = :steps", steps=json.dumps(steps))
    bench.rules.start()
    bench.settle()
    assert bench.runs()[0]["state"] == "failed" and Certs.asked == []


def test_removed_module_is_marked(bench) -> None:
    bench.add(bench.traffic(), NOTIFY)
    assert bench.rules.describe()["items"][0]["lost"] is False
    bench.hub.enable(bench.komari, False)
    assert bench.rules.describe()["items"][0]["lost"] is True
    assert bench.check() == []


def test_trial_changes_nothing(bench) -> None:
    bench.report(row("pg-backup", state="exited", exitCode=1))
    before = bench.notices.repository.notices(1)[1]
    found = bench.rules.attempt({"when": bench.container(), "then": [bench.start()], "also": [{"type": "hours", "from": "01:00", "to": "02:00"}]})
    assert found == {"met": False, "seconds": 0, "plan": ["启动 pg-backup"], "ask": True, "checks": [
        {"text": "pg-backup 停了", "met": True, "note": "pg-backup 停了"}, {"text": "01:00 到 02:00", "met": False, "note": "现在 16:00"}]}
    assert not bench.docker.store.active() and not bench.runs() and not bench.rules.rules()
    assert bench.notices.repository.notices(1)[1] == before


def test_choices_only_list_what_was_added(bench) -> None:
    bench.report(row("app"))
    found = bench.rules.choices()
    assert [item["name"] for item in found["nodes"]] == ["香港 01"] and [item["id"] for item in found["containers"]] == [f"{bench.host}/app"]
    assert [item["note"] for item in found["certs"]] == ["还有 5 天", "还有 60 天"]
    assert found["sites"] == found["renews"] == found["scripts"] == [] and found["failed"] == []
    Nodes.broken = True
    bench.now += 60
    assert bench.rules.choices()["failed"] == ["Komari"]


# ---------- 不允许的 ----------


@pytest.mark.parametrize(("when", "then"), [
    ({"type": "time", "at": "25:00"}, [NOTIFY]),
    ({"type": "time", "at": "03:00"}, []),
    ({"type": "time", "at": "03:00"}, [{"type": "container", "service": "x", "id": "h/a", "action": "stop"}]),
    ({"type": "time", "at": "03:00"}, [{"type": "container", "action": "update"}]),
    ({"type": "time", "at": "03:00"}, [{"type": "delete", "service": "x", "id": "h/a"}]),
    ({"type": "time", "at": "03:00"}, [{"type": "script", "id": "s", "steps": [{"text": "✅ 确认重启"}]}]),
    ({"type": "time", "at": "03:00"}, [{"type": "script", "id": "s", "steps": [{"text": "删除设备"}]}]),
    ({"type": "node", "service": "x", "id": "a", "metric": "cpu", "limit": 5}, [NOTIFY]),
    ({"type": "hours", "from": "01:00", "to": "02:00"}, [NOTIFY]),
])
def test_refuses_what_must_not_be_automatic(when, then) -> None:
    with pytest.raises(ValueError):
        tidy({"when": when, "then": then})


# ---------- 脚本 ----------


class Script:
    """照着 Telegram 的方式接收指令的脚本；按钮编号每次都不同，“切到备用线路”要再确认。"""

    def __init__(self, menus: BotMenus, source_id: str) -> None:
        self.menus, self.id, self.pressed, self.ticket = menus, source_id, [], 0

    def page(self, title: str, *buttons: str) -> dict:
        self.ticket += 1
        return {"title": title, "blocks": [], "buttons": [[{"text": item, "data": f"{item}:{self.ticket}"}] for item in buttons]}

    async def run(self) -> None:
        offset = 0
        while True:
            for update in await self.menus.poll(self.id, offset, timeout=1):
                offset = update["update_id"] + 1
                if "message" in update:
                    self.menus.sent(self.id, self.page("流量管家", "线路", "今天的流量"))
                    continue
                query = update["callback_query"]
                name = query["data"].split(":")[0]
                self.pressed.append(name)
                page = {"线路": self.page("线路", "切到备用线路", "执行检查"), "切到备用线路": self.page("要切换吗", "✅ 确认", "取消")}.get(name) or self.page("已完成", "返回")
                self.menus.edited(self.id, query["message"]["message_id"], page)
                self.menus.answered(self.id, query["id"], "")


@pytest.fixture
def script(bench):
    source_id = bench.notices.repository.add_source("流量管家")
    bench.notices.repository.update_source(source_id, {"chat_id": "1", "menu": 1})
    loop = asyncio.new_event_loop()
    threading.Thread(target=loop.run_forever, daemon=True).start()
    found = Script(bench.menus, source_id)
    work = asyncio.run_coroutine_threadsafe(found.run(), loop)
    bench.rules.start(loop)
    until = time.monotonic() + 5
    while not bench.menus.online(source_id) and time.monotonic() < until:
        time.sleep(0.005)
    yield found
    work.cancel()
    # 等它真正停下再关，免得留下没有收尾的任务。
    asyncio.run_coroutine_threadsafe(asyncio.sleep(0.01), loop).result(5)
    loop.call_soon_threadsafe(loop.stop)


def press(script: Script, *names: str) -> dict:
    return {"type": "script", "id": script.id, "name": "流量管家", "steps": [{"text": name, "data": "旧编号"} for name in names]}


def test_script_button_is_found_by_its_text(bench, script) -> None:
    bench.add(bench.traffic(), press(script, "线路", "执行检查"), mode="auto")
    Nodes.rows = [node(used=91)]
    assert bench.check() == []
    assert script.pressed == ["线路", "执行检查"]
    assert bench.runs()[0]["state"] == "done"


def test_script_confirmation_is_left_to_the_user(bench, script) -> None:
    bench.add(bench.traffic(), press(script, "线路", "切到备用线路"), NOTIFY, mode="auto", name="换线路")
    Nodes.rows = [node(used=91)]
    assert bench.check() == ["换线路 等你确认"]
    assert script.pressed == ["线路", "切到备用线路"], "确认只能由用户按"
    run = bench.runs()[0]
    assert (run["state"], run["script"], [step["state"] for step in run["steps"]]) == ("confirm", script.id, ["confirm", "skipped"])
    assert bench.menus.page(script.id, run["message"])["title"] == "要切换吗"
    assert bench.rules.seen(run["id"])["state"] == "done"


def test_missing_button_fails(bench, script) -> None:
    bench.add(bench.traffic(), press(script, "没有这个"), mode="auto", name="换线路")
    Nodes.rows = [node(used=91)]
    assert bench.check() == ["换线路 没有成功"]
    assert "菜单里没有“没有这个”了" in bench.last()["body"] and script.pressed == []


# ---------- 夜里不响 ----------


def test_quiet_hours_only_let_offline_ring(bench) -> None:
    bench.notices.quiet = bench.rules.is_quiet
    source = bench.notices.repository.ensure_source("norhaven", "norhaven", "Norhaven")
    bench.rules.save_quiet(True, "15:00", "17:00")
    assert bench.notices.receive(source, "备份失败", alert=True)["silent"] == 1
    assert bench.notices.receive(source, "东京 02 离线", alert=True, urgent=True)["silent"] == 0
    bench.rules.save_quiet(True, "23:00", "07:00")
    assert bench.notices.receive(source, "备份失败", alert=True)["silent"] == 0
    bench.now += 8 * 3600
    assert bench.notices.receive(source, "备份失败", alert=True)["silent"] == 1
    with pytest.raises(ValueError):
        bench.rules.save_quiet(True, "07:00", "07:00")


# ---------- 接口 ----------


def test_api(test_client, bench, monkeypatch) -> None:
    import app.api.rules as api

    monkeypatch.setattr(api, "rule_service", bench.rules)
    body = {"name": "流量快用完", "when": bench.traffic(), "then": [NOTIFY]}
    made = test_client.post("/api/rules", json=body)
    assert made.status_code == 200 and made.json()["summary"] == "香港 01 的流量到 90%，通知我"
    path = f"/api/rules/{made.json()['id']}"
    assert test_client.put(path, json={**body, "limit": 3}).json()["limit"] == 3
    assert test_client.patch(path, json={"on": False}).json()["items"][0]["on"] is False
    assert test_client.post("/api/rules/try", json=body).json()["met"] is False
    assert test_client.put("/api/rules/quiet", json={"on": True, "from": "23:00", "to": "06:30"}).json() == {"on": True, "from": "23:00", "to": "06:30"}
    assert test_client.get("/api/rules/choices").json()["nodes"][0]["name"] == "香港 01"
    refused = test_client.post("/api/rules", json={**body, "then": []})
    assert refused.status_code == 400 and "请选择要做什么" in refused.text
    assert test_client.get("/api/rules/runs/none").status_code == 404
    assert test_client.delete(path).status_code == 200 and test_client.get("/api/rules").json()["items"] == []
    assert test_client.get("/api/rules", headers={"x-admin-password": "wrong"}).status_code == 401
