import pytest

from app.services.alerts import AlertService
from app.services.hub import HubMonitor, HubService
from tests.test_hub import FakeKomari, notices  # noqa: F401


NOW = 1_800_000_000


def node(name: str = "东京 02", online: bool = True, **values) -> dict:
    return {"id": name, "name": name, "online": online, "cpu": 10, "ram": 10, "ramTotal": 100, "disk": 10, "diskTotal": 100, "trafficUsed": 0, "trafficLimit": 0, **values}


class Bench:
    """每次检查前进一分钟，返回新产生的通知标题。"""

    def __init__(self, notices) -> None:
        self.notices = notices
        self.now = NOW
        self.service_id = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
        self.service = notices.repository.service(self.service_id)
        self.restart()
        self.alerts.repository.start_watch(self.service_id, self.service["base_url"])

    def restart(self) -> None:
        self.alerts = AlertService(self.notices.repository, self.notices, lambda: self.now)

    def check(self, *nodes: dict, after: int = 60, **options) -> list[str]:
        before = self.notices.repository.notices(1)[1]
        self.now += after
        self.alerts.check(self.service, list(nodes), **options)
        rows, total = self.notices.repository.notices(50)
        return [row["title"] for row in rows[:total - before]]

    def last(self) -> dict:
        return self.notices.repository.notices(1)[0][0]


@pytest.fixture
def bench(notices):  # noqa: F811
    return Bench(notices)


def test_usage_must_last_and_drop_enough(bench) -> None:
    assert bench.check(node(cpu=97)) == []
    # 中间降下来就重新算。
    assert bench.check(node(cpu=50)) == []
    assert [bench.check(node(cpu=97.6)) for _ in range(10)] == [[]] * 10
    assert bench.check(node(cpu=97.6)) == ["东京 02 CPU 97%"]
    assert bench.last()["body"] == "已持续 10 分钟，超过了 95%"
    # 只降一点不算恢复，也不会再提醒。
    assert bench.check(node(cpu=93)) == [] and bench.check(node(cpu=97)) == []
    assert bench.check(node(cpu=60)) == ["东京 02 CPU 已恢复"]
    assert bench.last()["body"] == "现在 60%，持续了 13 分钟"


def test_disk_and_traffic_are_reported_at_once(bench) -> None:
    gigabyte = 1024 ** 3
    assert set(bench.check(node(disk=86, trafficUsed=870 * gigabyte, trafficLimit=1000 * gigabyte))) == {"东京 02 硬盘 86%", "东京 02 流量 87%"}
    assert bench.last()["body"] == "已用 870 GB，共 1000 GB"
    assert [item["metric"] for item in bench.alerts.firing()] == ["disk", "traffic"]
    assert bench.check(node(disk=86, trafficUsed=0, trafficLimit=1000 * gigabyte)) == ["东京 02 流量已恢复"]


def test_restart_keeps_progress_and_makes_up(bench) -> None:
    assert bench.check(node(), node("香港 01"), node("新的", online=False)) == []
    assert bench.check(node(online=False), node("香港 01")) == []
    bench.restart()
    # 停机期间才离线的，启动后补一次，时长从节点最后一次上报算起。
    gone = node("香港 01", online=False, lastSeen="2027-01-15T08:00:00Z")
    assert bench.check(node(online=False), gone, after=3600) == ["东京 02 离线"]
    assert bench.check(node(online=False), gone, after=120) == ["香港 01 离线"]
    assert bench.last()["body"].startswith("已离线 ") and "2 分钟" != bench.last()["body"].removeprefix("已离线 ")
    bench.restart()
    assert bench.check(node(online=False), gone) == []
    assert bench.check(node(), gone) == ["东京 02 恢复在线"]


def test_usage_is_not_guessed_across_a_gap(bench) -> None:
    bench.check(node(ram=99))
    assert bench.check(node(ram=99), after=7200) == []
    assert [bench.check(node(ram=99), after=300) for _ in range(2)] == [[], ["东京 02 内存 99%"]]


def test_paused_node_is_quiet(bench) -> None:
    bench.alerts.pause(bench.service_id, "东京 02", NOW + 3600)
    assert bench.check(node(disk=90)) == []
    assert [item["name"] for item in bench.alerts.firing()] == ["东京 02"]
    # 到时间后还没解决才说。
    assert bench.check(node(disk=90), after=3700) == ["东京 02 硬盘 90%"]

    bench.alerts.pause(bench.service_id, "东京 02", -1)
    assert bench.check(node(disk=90, cpu=99)) == []
    assert bench.check(node(disk=90, cpu=99), after=3700) == [] and bench.check(node(disk=90, cpu=99), after=299) == []
    assert bench.alerts.describe(bench.service_id)["nodes"][0]["paused"] == -1
    # 全部恢复后自动取消暂停。
    assert bench.check(node(disk=20)) == ["东京 02 硬盘已恢复"]
    assert bench.alerts.describe(bench.service_id)["nodes"] == []
    assert bench.check(node(disk=90)) == ["东京 02 硬盘 90%"]


def test_recovery_during_pause_is_silent(bench) -> None:
    bench.check(node(disk=90))
    bench.alerts.pause(bench.service_id, "东京 02", bench.now + 3600)
    assert bench.check(node(disk=10)) == ["东京 02 硬盘已恢复"]
    assert bench.last()["silent"] == 1 and bench.notices.push.sent[-1]["silent"] is True


def test_rules_per_module_and_node(bench) -> None:
    rules = bench.alerts.describe(bench.service_id)["rules"]
    assert rules["offline"] == {"on": True, "limit": 0, "seconds": 120} and rules["ram"]["limit"] == 95
    bench.alerts.save(bench.service_id, {**rules, "disk": {"on": True, "limit": 95, "seconds": 0}}, recover=False)
    bench.alerts.save_node(bench.service_id, "香港 01", {"disk": {"on": True, "limit": 80, "seconds": 0}}, "silent")
    assert bench.check(node(disk=90), node("香港 01", disk=82)) == ["香港 01 硬盘 82%"]
    payload = bench.notices.push.sent[-1]
    assert payload["silent"] is True and payload["about"] == {"type": "node", "service": bench.service_id, "id": "香港 01", "name": "香港 01"}
    # 关掉恢复通知后不再说；去掉单独设置后，按模块的规则已经不算异常。
    assert bench.check(node(disk=10), node("香港 01", disk=10)) == []
    bench.check(node("香港 01", disk=82))
    assert len(bench.alerts.firing()) == 1
    bench.alerts.save_node(bench.service_id, "香港 01", {}, "")
    assert bench.alerts.firing() == [] and bench.alerts.describe(bench.service_id)["nodes"] == []


def test_many_are_merged_and_hidden_nodes_keep_state(bench) -> None:
    names = ["a", "b", "c", "d"]
    assert bench.check(*[node(name, disk=90) for name in names]) == ["4 台节点硬盘占用高"]
    assert bench.last()["body"] == "a 90%、b 90%、c 90%、d 90%" and bench.last()["about"] is None
    # 登录失效、只看得到一部分节点时，看不到的不当作恢复。
    assert bench.check(node("a", disk=90), partial=True) == [] and len(bench.alerts.firing()) == 4
    assert bench.check(node("a", disk=90)) == [] and len(bench.alerts.firing()) == 1


def test_monitor_remembers_lost_service(notices) -> None:  # noqa: F811
    from app.services.komari import KomariError

    FakeKomari.opened, FakeKomari.result = [], KomariError("Komari 响应超时")
    hub = HubService(notices.repository, FakeKomari, notices=notices)
    service_id = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
    for _ in range(3):
        monitor = HubMonitor(hub, notices) if _ == 0 else monitor
        monitor.check_once()
    assert notices.repository.notices(5)[1] == 1
    again = HubMonitor(hub, notices)
    for _ in range(4):
        again.check_once()
    assert notices.repository.notices(5)[1] == 1
    FakeKomari.result = []
    again.check_once()
    assert notices.repository.notices(5)[0][0]["title"] == "Komari 已恢复连接"
    notices.repository.delete_service(service_id)
    assert hub.alerts.repository.watch(service_id) is None


def test_alert_endpoints(test_client, notices, monkeypatch) -> None:  # noqa: F811
    import app.api.hub as api

    hub = HubService(notices.repository, FakeKomari, notices=notices)
    monkeypatch.setattr(api, "hub_service", hub)
    service_id = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
    url = f"/api/hub/services/{service_id}"
    found = test_client.get(f"{url}/alerts").json()
    assert found["recover"] is True and set(found["rules"]) == {"offline", "disk", "traffic", "ram", "cpu"}
    assert test_client.put(f"{url}/alerts", json={"rules": {"disk": {"on": True, "limit": 5, "seconds": 0}}}).status_code == 400
    assert test_client.put(f"{url}/alerts", json={"rules": {"heat": {"on": True}}}).status_code == 400
    saved = test_client.put(f"{url}/alerts", json={"rules": {**found["rules"], "cpu": {"on": False, "limit": 90, "seconds": 300}}, "recover": False}).json()
    assert saved["rules"]["cpu"] == {"on": False, "limit": 90, "seconds": 300} and saved["recover"] is False
    paused = test_client.post(f"{url}/nodes/a/pause", json={"seconds": 3600}).json()
    assert paused["nodes"][0]["node"] == "a" and paused["nodes"][0]["paused"] > 0
    assert test_client.post(f"{url}/nodes/a/pause", json={"seconds": 0}).json()["nodes"] == []
    assert test_client.put(f"{url}/nodes/a/alerts", json={"level": "loud"}).status_code == 400
    assert test_client.get("/api/hub/overview").json()["alerts"] == []
