import pytest

from app.services.alerts import AlertService
from app.services.docker import DockerClient, DockerService
from app.services.hub import HubMonitor, HubService
from app.services.incidents import IncidentService
from app.services.links import LinkService
from app.services.outside import ServiceError
from app.services.sites import Result, SiteMonitor, SitesClient, SiteStore
from tests.test_alerts import node
from tests.test_hub import notices  # noqa: F401


class Menus:
    def __init__(self) -> None:
        self.sessions: dict[str, bool] = {}

    def online(self, source_id: str) -> bool:
        return self.sessions.get(source_id, False)


class Bench:
    def __init__(self, notices) -> None:
        self.notices, self.now = notices, 1_800_000_000
        self.nodes = {"东京 02": True, "香港 01": True}
        self.broken: set[str] = set()
        self.komari_down = False
        bench = self

        class Komari:
            def __init__(self, *_args) -> None:
                pass

            def nodes(self):
                if bench.komari_down:
                    raise ServiceError("连不上")
                return [node(name, online) for name, online in bench.nodes.items()]

        class Sites(SitesClient):
            probe = staticmethod(lambda url, *_: Result(ms=100))

            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, SiteStore(notices.repository.engine), lambda: bench.now)

        class Docker(DockerClient):
            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, bench.docker)

        self.hub = HubService(notices.repository, client=Komari, kinds={"sites": Sites, "docker": Docker}, notices=notices)
        self.hub.clock = lambda: self.now
        self.komari = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
        self.sites = self.hub.login(None, "sites", "网址监测", "", {})["service"]["id"]
        self.boxes = self.hub.login(None, "docker", "容器", "", {})["service"]["id"]
        self.menus = Menus()
        self.restart()
        self.monitor.check_once()

    def restart(self) -> None:
        clock = lambda: self.now  # noqa: E731
        self.docker = DockerService(self.hub, self.notices, clock)
        self.monitor = HubMonitor(self.hub, self.notices, clock, self.menus, AlertService(self.notices.repository, self.notices, clock))
        self.watch = SiteMonitor(self.hub, self.notices, clock, lambda url, *_: Result(error="连接超时") if url in self.broken else Result(ms=100))
        self.incidents = IncidentService(self.hub, self.notices, LinkService(self.hub), self.menus, clock)
        self.incidents.wire(self.monitor, self.watch, self.docker)

    def site(self, name: str, where: str = "东京 02") -> str:
        url = f"https://{name}.example.com"
        made = self.hub.send(self.sites, "POST", ["sites"], {}, {"name": name, "url": url}, set())["data"]
        if where:
            self.incidents.links.save(f"{self.komari}/{where}", [f"{self.sites}/{made['id']}"], [])
        return url

    def run(self, seconds: int, nodes: bool = True) -> list[str]:
        """按真实的间隔往前走，返回新产生的通知标题，先发生的在前。"""

        before = self.notices.repository.notices(1)[1]
        for _ in range(seconds):
            self.now += 1
            if self.now % 2 == 0:
                self.watch.check_due()
            if self.now % 3 == 0:
                self.incidents.step()
            if self.now % 60 == 0:
                if nodes:
                    self.monitor.check_once()
                self.monitor.check_menus()
                self.docker.check()
        rows, total = self.notices.repository.notices(50)
        return [item["title"] for item in rows[:total - before]][::-1]

    def body(self, title: str) -> str:
        return next(item["body"] for item in self.notices.repository.notices(50)[0] if item["title"] == title)


@pytest.fixture
def bench(notices):  # noqa: F811
    return Bench(notices)


def test_node_and_its_sites_are_one_notice(bench) -> None:
    urls = {bench.site(name) for name in ("博客", "图床", "网盘")}
    bench.run(120)
    bench.nodes["东京 02"] = False
    bench.broken |= urls
    started = bench.now
    assert bench.run(100) == ["东京 02 离线"], "互相印证，不用等两分钟"
    assert "影响" in bench.body("东京 02 离线") and "个网址" in bench.body("东京 02 离线")
    assert bench.run(600) == []
    about = bench.notices.push.sent[-1]["about"]
    assert (about["type"], about["id"]) == ("node", "东京 02")
    shown = bench.incidents.describe(about["incident"])
    assert {item["name"] for item in shown["items"]} == {"博客", "图床", "网盘"}
    assert abs(shown["told"] - started) <= 100 and shown["ended"] is None
    # 恢复也只说一次。
    bench.nodes["东京 02"] = True
    bench.broken.clear()
    assert bench.run(400) == ["东京 02 恢复在线"]
    shown = bench.incidents.describe(about["incident"])
    assert shown["ended"] and all(item["ended"] for item in shown["items"])


def test_site_alone_is_told_soon(bench) -> None:
    bench.broken.add(bench.site("博客"))
    found = bench.run(130)
    assert found == ["博客 打不开"]
    bench.broken.clear()
    assert bench.run(70) == ["博客 恢复了"]


def test_unlinked_site_is_told_at_once(bench) -> None:
    url = bench.site("博客", where="")
    bench.run(10)
    bench.nodes["东京 02"] = False
    bench.broken.add(url)
    assert "博客 打不开" in bench.run(85, nodes=False)


def test_site_that_stays_down_after_the_node_is_back(bench) -> None:
    urls = [bench.site("博客"), bench.site("图床")]
    bench.nodes["东京 02"] = False
    bench.broken |= set(urls)
    assert bench.run(200) == ["东京 02 离线"]
    bench.nodes["东京 02"] = True
    bench.broken.discard(urls[0])
    assert bench.run(120) == ["东京 02 恢复在线"]
    assert bench.run(240) == ["图床 打不开"]
    bench.broken.clear()
    assert bench.run(70) == ["图床 恢复了"]


def test_site_told_before_the_node_is_folded_in(bench) -> None:
    bench.broken.add(bench.site("博客"))
    assert bench.run(130) == ["博客 打不开"]
    bench.nodes["东京 02"] = False
    assert bench.run(200) == ["东京 02 离线"]
    assert bench.body("东京 02 离线") == "影响 1 个网址"
    bench.nodes["东京 02"] = True
    bench.broken.clear()
    assert bench.run(400) == ["东京 02 恢复在线"]


def test_waiting_survives_a_restart(bench) -> None:
    bench.broken.add(bench.site("博客"))
    while not bench.incidents._all("SELECT id FROM incident_items WHERE state = 'waiting'"):
        assert bench.run(1) == []
    bench.restart()
    assert bench.run(60) == ["博客 打不开"]


def test_unreadable_komari_does_not_hold_forever(bench) -> None:
    bench.broken.add(bench.site("博客"))
    bench.komari_down = True
    assert bench.run(100 + 95, nodes=False) == ["博客 打不开"]


@pytest.mark.parametrize("how", ["paused", "off"])
def test_node_without_offline_alerts_does_not_swallow(bench, how: str) -> None:
    url = bench.site("博客")
    alerts = bench.monitor.alerts
    if how == "paused":
        alerts.pause(bench.komari, "东京 02", bench.now + 3600)
    else:
        alerts.save_node(bench.komari, "东京 02", {"offline": {"on": False, "limit": 0, "seconds": 120}}, "")
    bench.nodes["东京 02"] = False
    bench.broken.add(url)
    assert bench.run(200) == ["博客 打不开"]


def test_deleted_node_closes_the_incident(bench) -> None:
    bench.broken.add(bench.site("博客"))
    bench.nodes["东京 02"] = False
    bench.run(200)
    del bench.nodes["东京 02"]
    assert bench.run(400) == ["博客 打不开"], "服务器没了，网址还打不开，要单独说"


def test_scripts_and_agents_join(bench) -> None:
    source = bench.notices.repository.add_source("证书脚本")
    bench.notices.repository.update_source(source, {"menu": 1})
    bench.menus.sessions[source] = True
    made = bench.hub.send(bench.boxes, "POST", ["hosts"], {}, {"name": "东京", "allow": []}, set())["data"]
    bench.docker.report(bench.docker.find(made["token"])[0], {"containers": []})
    bench.incidents.links.save(f"{bench.komari}/东京 02", [f"script/{source}", f"{bench.boxes}/{made['id']}"], [])
    bench.run(60)
    bench.docker.seen(bench.docker.find(made["token"])[0])
    bench.nodes["东京 02"] = False
    bench.menus.sessions[source] = False
    assert bench.run(600) == ["东京 02 离线"]
    shown = bench.incidents.describe(bench.notices.push.sent[-1]["about"]["incident"])
    assert {item["kind"] for item in shown["items"]} == {"script", "docker"}
    bench.nodes["东京 02"] = True
    bench.menus.sessions[source] = True
    bench.docker.seen(bench.docker.find(made["token"])[0])
    assert bench.run(100) == ["东京 02 恢复在线"]


def test_other_node_is_not_affected(bench) -> None:
    here, there = bench.site("博客"), bench.site("图床", where="香港 01")
    bench.nodes["东京 02"] = False
    bench.broken |= {here, there}
    assert sorted(bench.run(200)) == ["东京 02 离线", "图床 打不开"]


def test_deleting_a_module_forgets_its_items(bench) -> None:
    bench.broken.add(bench.site("博客"))
    bench.nodes["东京 02"] = False
    bench.run(200)
    bench.hub.delete(bench.sites)
    assert bench.incidents._all("SELECT id FROM incident_items") == []
    bench.hub.delete(bench.komari)
    assert bench.incidents._all("SELECT id FROM incidents") == []
