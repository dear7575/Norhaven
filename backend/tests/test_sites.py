import socket
import ssl

import httpx
import pytest

from app.services.hub import HubMonitor, HubService
from app.services.sites import Result, SiteMonitor, SitesClient, SiteStore, probe, tidy_address
from tests.test_hub import notices  # noqa: F401


def caused(reason: Exception) -> httpx.ConnectError:
    """像 httpx 那样，把真正的原因放在里面。"""

    error = httpx.ConnectError(str(reason))
    error.__cause__ = httpx.NetworkError("x")
    error.__cause__.__cause__ = reason
    return error


class Bench:
    def __init__(self, notices) -> None:
        self.notices = notices
        self.now = 1_800_000_000.0
        self.results: dict[str, Result] = {}
        self.proxied: list[tuple[str, str]] = []
        bench = self

        class Client(SitesClient):
            probe = staticmethod(lambda url, *_: bench.results.get(url, Result(ms=100, title="我的博客")))

            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, SiteStore(notices.repository.engine), lambda: bench.now)

            def _proxied(self):
                return bench.proxied

        self.hub = HubService(notices.repository, kinds={"sites": Client}, notices=notices)
        self.id = self.hub.login(None, "sites", "网址监测", "", {})["service"]["id"]
        self.monitor = SiteMonitor(self.hub, notices, lambda: self.now, lambda url, *_: self.results.get(url, Result(ms=100)))

    def call(self, method: str, path: str, body=None):
        return self.hub.send(self.id, method, path.split("/"), {}, body, set())["data"]

    def wait(self, seconds: int) -> list[str]:
        before = self.notices.repository.notices(1)[1]
        self.now += seconds
        self.monitor.check_due()
        rows, total = self.notices.repository.notices(50)
        return [row["title"] for row in rows[:total - before]]


@pytest.fixture
def bench(notices):  # noqa: F811
    return Bench(notices)


def test_module_needs_no_login_and_exists_once(bench) -> None:
    service = bench.hub.repository.service(bench.id)
    assert bench.hub.public(service) == {
        "id": bench.id, "kind": "sites", "name": "网址监测", "baseUrl": "", "hasSecret": False, "enabled": True, "account": "", "method": "",
    }
    with pytest.raises(ValueError, match="已经添加过"):
        bench.hub.login(None, "sites", "再来一个", "", {})
    assert bench.hub.save(bench.id, "我的网址", "", None)["name"] == "我的网址"
    assert bench.hub.overview()[0]["summary"] == "还没有网址"


def test_break_is_confirmed_reported_and_recovered(bench) -> None:
    added = bench.call("POST", "sites", {"url": "blog.example.com"})
    assert (added["name"], added["url"], added["state"], added["share"]) == ("我的博客", "https://blog.example.com", "up", 100.0)
    bench.results["https://blog.example.com"] = Result(ms=30, error="返回 502")
    assert bench.wait(60) == []
    assert bench.wait(10) == []
    assert bench.wait(10) == ["我的博客 打不开"]
    row = bench.notices.repository.notices(1)[0][0]
    assert (row["body"], row["alert"]) == ("返回 502", 1) and bench.notices.push.sent[-1]["about"]["type"] == "site"
    assert bench.wait(60) == []
    # 已经提醒过，模块的定时检查不再说一次。
    before = bench.notices.repository.notices(1)[1]
    HubMonitor(bench.hub, bench.notices).check_once()
    assert bench.notices.repository.notices(1)[1] == before
    shown = bench.hub.overview(fresh=True)[0]
    assert shown["summary"] == "0 个能打开 · 1 个打不开" and shown["issues"][0]["target"] == f"sites/{added['id']}"

    del bench.results["https://blog.example.com"]
    assert bench.wait(540) == ["我的博客 恢复了"]
    assert bench.notices.repository.notices(1)[0][0]["body"] == "打不开了 10 分钟"
    detail = bench.call("GET", f"sites/{added['id']}")
    assert [(one["seconds"], one["over"], one["error"]) for one in detail["breaks"]] == [(600, True, "返回 502")]
    assert detail["downSeconds"] == 600 and detail["share"] < 100 and len(detail["days"]) == 30 and len(detail["speeds"]) == 24
    assert detail["days"][-1] is not None and detail["days"][0] is None


def test_single_failure_is_ignored(bench) -> None:
    bench.call("POST", "sites", {"url": "https://a.example.com"})
    bench.results["https://a.example.com"] = Result(error="连接超时")
    assert bench.wait(60) == []
    bench.results.clear()
    assert bench.wait(20) == []
    item = bench.call("GET", "sites")["items"][0]
    assert item["state"] == "up" and item["share"] == 66.7 and item["hours"].count(None) == 23


def test_bad_address_asks_before_adding(bench) -> None:
    bench.results["https://a.example.com"] = Result(error="找不到这个域名")
    assert bench.call("POST", "sites", {"url": "a.example.com"}) == {"error": "找不到这个域名"}
    added = bench.call("POST", "sites", {"url": "a.example.com", "force": True})
    assert added["state"] == "down" and added["name"] == "a.example.com"
    assert bench.wait(60) == []
    with pytest.raises(ValueError, match="已经添加过"):
        bench.call("POST", "sites", {"url": "https://a.example.com/"})
    for body in ({"url": ""}, {"url": "ftp://x"}, {"url": "https://u:p@x.example"}, {"url": "b.example.com", "every": 1}):
        with pytest.raises(ValueError):
            bench.call("POST", "sites", body)


def test_change_pause_and_delete(bench) -> None:
    added = bench.call("POST", "sites", {"url": "a.example.com"})
    path = f"sites/{added['id']}"
    bench.results["https://a.example.com"] = Result(error="连接超时")
    bench.wait(60)
    bench.wait(20)
    paused = bench.call("PUT", path, {"enabled": False})
    assert paused["state"] == "" and paused["breaks"][0]["over"] is True
    assert bench.wait(600) == []
    assert bench.call("PUT", path, {"enabled": True, "name": "新名字", "every": 300})["every"] == 300
    # 重新打开后从头判断，仍然打不开就再说一次。
    assert bench.wait(2) == [] and bench.wait(20) == ["新名字 打不开"]
    bench.results.clear()
    assert bench.call("POST", f"{path}/check")["state"] == "up"
    bench.call("DELETE", path)
    assert bench.call("GET", "sites")["items"] == []
    with pytest.raises(LookupError):
        bench.call("GET", path)
    assert [row["action"] for row in bench.hub.repository.actions(bench.id)] == ["删除网址", "修改网址", "修改网址", "添加网址"]


def test_many_breaks_are_merged(bench) -> None:
    for name in "abcd":
        bench.call("POST", "sites", {"url": f"{name}.example.com", "name": name})
        bench.results[f"https://{name}.example.com"] = Result(error="连接超时")
    bench.wait(60)
    assert bench.wait(20) == ["4 个网址打不开"]


def test_certificate_is_reported_unless_proxy_module_does(bench) -> None:
    bench.results["https://a.example.com"] = Result(ms=9, cert_until=int(bench.now + 5.5 * 86400))
    bench.call("POST", "sites", {"url": "a.example.com", "name": "博客"})
    assert [item["title"] for item in bench.hub.overview(fresh=True)[0]["issues"]] == ["博客 的证书还有 5 天到期"]
    bench.proxied = [("a.example.com", "https://a.example.com"), ("b.example.com", "https://b.example.com")]
    assert bench.hub.overview(fresh=True)[0]["issues"] == []
    assert bench.call("GET", "candidates") == [{"name": "b.example.com", "url": "https://b.example.com"}]


def test_removing_module_removes_everything(bench) -> None:
    bench.call("POST", "sites", {"url": "a.example.com"})
    bench.hub.delete(bench.id)
    store = SiteStore(bench.hub.repository.engine)
    assert [store.all(f"SELECT * FROM {table}") for table in ("sites", "site_hours", "site_breaks")] == [[], [], []]


@pytest.mark.parametrize(("raw", "expected"), [
    ("blog.example.com", "https://blog.example.com"), ("http://10.0.0.2:8080/x", "http://10.0.0.2:8080/x"), ("10.0.0.2:5432", "tcp://10.0.0.2:5432"),
])
def test_address(raw, expected) -> None:
    assert tidy_address(raw) == expected


@pytest.mark.parametrize(("reply", "error"), [
    (httpx.Response(200, text="<title> 我的 &amp; 博客 </title>你好"), ""), (httpx.Response(401), ""), (httpx.Response(302, headers={"location": "/home"}), "一直在跳转"),
    (httpx.Response(502), "返回 502，网站后面的程序没有响应"), (caused(ssl.SSLCertVerificationError("expired")), "证书无效或已过期"),
    (caused(socket.gaierror("no name")), "找不到这个域名"), (httpx.ConnectError("refused"), "连不上网站的服务器"), (httpx.ReadTimeout("x"), "连接超时"),
])
def test_probe(reply, error) -> None:
    def respond(_request: httpx.Request) -> httpx.Response:
        if isinstance(reply, Exception):
            raise reply
        return reply

    result = probe("https://a.example.com", client_factory=lambda **options: httpx.Client(transport=httpx.MockTransport(respond), follow_redirects=options["follow_redirects"]))
    assert result.error == error
    if not error and reply.status_code == 200:
        assert result.title == "我的 & 博客"


def test_probe_checks_words_speed_and_ports() -> None:
    factory = lambda **_options: httpx.Client(transport=httpx.MockTransport(lambda _request: httpx.Response(200, text="欢迎")))  # noqa: E731
    assert probe("https://a.example.com", "欢迎", client_factory=factory).error == ""
    assert probe("https://a.example.com", "再见", client_factory=factory).error == "网页里没有“再见”"
    ticks = iter([0, 6.0, 6.0, 6.0, 6.0])
    assert probe("https://a.example.com", slow_ms=5000, client_factory=factory, clock=lambda: next(ticks)).error == "响应太慢，6.0 秒"

    class Socket:
        def close(self) -> None:
            pass

    def refuse(*_args, **_options):
        raise ConnectionRefusedError

    assert probe("tcp://10.0.0.2:5432", connect=lambda *_args, **_options: Socket()).error == ""
    assert probe("tcp://10.0.0.2:5432", connect=refuse).error == "连不上这个端口"
