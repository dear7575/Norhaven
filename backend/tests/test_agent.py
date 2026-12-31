import httpx
import pytest

from agent.clean import clean
from agent.engine import Engine, EngineError, split_ref
from agent.report import Reporter
from agent.runner import HELPER, Refused, Runner, Server
from agent.swap import OLD, Swap, SwapFailed
from tests.fake_docker import FakeDocker, frame


class Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now

    def wait(self, seconds: float) -> None:
        self.now += seconds


class Bench:
    def __init__(self, api: str = "1.47", allow: tuple[str, ...] = ("restart", "update")) -> None:
        self.docker, self.clock, self.told = FakeDocker(api), Clock(), []
        self.engine = Engine(transport=self.docker.transport)
        self.status = 204
        self.server = Server("https://nh.example.com", "t-1", httpx.MockTransport(self.answer))
        self.runner = Runner(self.engine, self.server, set(allow), "4.2.0", wait=self.clock.wait, clock=self.clock)

    def answer(self, request: httpx.Request) -> httpx.Response:
        import json
        assert request.headers["x-docker-token"] == "t-1"
        if request.content:
            self.told.append((request.url.path.removeprefix("/api/docker/agent"), json.loads(request.content)))
        return httpx.Response(self.status, headers={"x-docker-gone": "1"} if self.status == 401 else {})

    def do(self, action: str, container: str = "", **more) -> dict:
        self.told.clear()
        self.runner.run({"id": "t1", "action": action, "container": container, **more})
        return self.told[-1][1] if self.told else {}


@pytest.fixture
def bench() -> Bench:
    made = Bench()
    made.docker.image("ghcr.io/me/app:3", "old", Labels={"org.opencontainers.image.version": "1.0", "keep": "same"})
    return made


# ---------- 遮住敏感内容 ----------


@pytest.mark.parametrize(("raw", "secret"), [
    ("connect postgres://admin:hunter22@db:5432/app", "hunter22"),
    ("DB_PASSWORD=hunter22 ready", "hunter22"),
    ('{"api_key": "hunter 22", "user": "a"}', "hunter 22"),
    ("Authorization: Bearer hunter22hunter22", "hunter22"),
    ("使用密码：hunter22 登录", "hunter22"),
    ("bot 1234567890:AAHhunter22hunter22hunter22hunter22xx started", "hunter22"),
    ("token eyJhbGciOi.eyJzdWIiOjF9.hunter22", "hunter22"),
])
def test_clean_hides_secrets(raw: str, secret: str) -> None:
    shown = clean(raw)
    assert secret not in shown
    assert "***" in shown


def test_clean_keeps_ordinary_lines() -> None:
    assert clean("\x1b[32m已导出 412 MB\x1b[0m") == "已导出 412 MB"
    assert clean("GET /health 200 3ms") == "GET /health 200 3ms"
    # 先遮再截，不会露出半截。
    assert "hunter22" not in clean("x" * 490 + " password=hunter22")


def test_split_ref() -> None:
    assert split_ref("nginx") == ("nginx", "latest")
    assert split_ref("host:5000/a/b") == ("host:5000/a/b", "latest")
    assert split_ref("ghcr.io/me/app:3") == ("ghcr.io/me/app", "3")


# ---------- 上报 ----------


def test_report_has_no_environment_or_mounts(bench) -> None:
    box = bench.docker.box("app", "ghcr.io/me/app:3", Env=["DB_PASSWORD=hunter22"], host={"Binds": ["/srv/private:/data"]}, Labels={"note": "hunter22"})
    bench.docker.boxes[box]["NetworkSettings"]["Ports"] = {"8000/tcp": [{"HostPort": "3080"}, {"HostPort": "3080"}], "53/udp": None}
    bench.runner.report()
    path, body = bench.told[-1]
    row = body["containers"][0]
    assert path == "/report"
    assert body["allow"] == ["restart", "update"]
    assert (row["name"], row["state"], row["version"], row["ports"], row["memory"], row["cpu"]) == ("app", "running", "1.0", ["3080 → 8000"], 200, None)
    assert "hunter22" not in str(body) and "private" not in str(body)
    bench.runner.report()
    assert bench.told[-1][1]["containers"][0]["cpu"] == 1.0


def test_new_version_is_found_by_digest(bench) -> None:
    docker = bench.docker
    docker.image("ghcr.io/me/locked:1", "locked")
    docker.image("mine:latest", "mine", local=True)
    for name, ref in (("app", "ghcr.io/me/app:3"), ("locked", "ghcr.io/me/locked:1"), ("mine", "mine:latest")):
        docker.box(name, ref)
    docker.denied.add("ghcr.io/me/locked:1")
    now = Clock()
    reporter = Reporter(bench.engine, clock=now)
    reporter.check()
    found = {row["name"]: row for row in reporter.collect()}
    assert (found["app"]["update"], found["locked"]["update"], found["mine"]["update"]) == (False, None, None)
    assert "需要登录" in found["locked"]["note"]
    assert found["mine"]["blocked"] == "本机构建的镜像"
    docker.publish("ghcr.io/me/app:3", "new")
    now.wait(3600)
    reporter.check()
    assert not {row["name"]: row for row in reporter.collect()}["app"]["update"], "半天内不重复查"
    reporter.check(force=True)
    assert {row["name"]: row for row in reporter.collect()}["app"]["update"]


def test_old_image_without_a_tag_is_not_taken_for_a_local_one(bench) -> None:
    """更新失败换回旧版后，新版 Docker 里旧镜像没有来源，仍然可以再更新。"""

    docker = bench.docker
    docker.box("app", "ghcr.io/me/app:3")
    docker.publish("ghcr.io/me/app:3", "new")
    docker.images[docker.find("app")["Image"]]["RepoDigests"] = []
    docker.tags["ghcr.io/me/app:3"] = docker.remote["ghcr.io/me/app:3"]
    reporter = Reporter(bench.engine)
    reporter.check()
    row = reporter.collect()[0]
    assert (row["blocked"], row["update"]) == ("", True)
    docker.images[docker.tags["ghcr.io/me/app:3"]]["RepoDigests"] = []
    row = Reporter(bench.engine).collect()[0]
    assert row["blocked"] == "本机构建的镜像", "标签指着的也是本机构建的"


def test_containers_that_cannot_be_updated(bench) -> None:
    docker = bench.docker
    gate = docker.box("gate", "ghcr.io/me/app:3")
    docker.box("behind", "ghcr.io/me/app:3", host={"NetworkMode": f"container:{gate}"})
    docker.box("once", "ghcr.io/me/app:3", host={"AutoRemove": True})
    docker.box("swarm", "ghcr.io/me/app:3", Labels={"com.docker.swarm.service.id": "x"})
    docker.box("pinned", "ghcr.io/me/app:3")
    docker.find("pinned")["Config"]["Image"] = "ghcr.io/me/app@sha256:abc"
    found = {row["name"]: row["blocked"] for row in Reporter(bench.engine).collect()}
    assert found == {"gate": "有别的容器共用它的网络", "behind": "", "once": "停止后会自动删除", "swarm": "由 Swarm 管理", "pinned": "固定在一个版本"}


# ---------- 权限 ----------


def test_refuses_what_was_not_allowed_at_install() -> None:
    bench = Bench(allow=())
    bench.docker.image("a:1", "a")
    bench.docker.box("app", "a:1")
    for action in ("start", "stop", "restart", "update"):
        assert bench.do(action, "app")["error"] == "安装时没有允许这个操作"
    assert bench.do("exec", "app")["error"] == "不支持这个操作"
    assert bench.docker.calls == []
    assert bench.do("logs", "app")["state"] == "done"


def test_start_stop_restart(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    assert bench.do("stop", "app") == {"state": "done"}
    assert bench.docker.names() == {"app": "exited"}
    assert bench.do("start", "app")["state"] == "done"
    assert bench.do("restart", "app")["state"] == "done"
    assert bench.do("restart", "gone")["state"] == "failed"
    assert bench.docker.calls == ["POST containers stop", "POST containers start", "POST containers restart"]


def test_cannot_cut_its_own_connection(bench) -> None:
    bench.docker.image("ghcr.io/dear7575/norhaven:3", "nh")
    bench.docker.box("norhaven-server", "ghcr.io/dear7575/norhaven:3")
    me = bench.docker.box("norhaven-agent", "ghcr.io/dear7575/norhaven:3")
    bench.runner.own = me[:12]
    assert "连不上" in bench.do("stop", "norhaven-server")["error"]
    assert "停止自己" in bench.do("stop", "norhaven-agent")["error"]
    assert bench.docker.calls == []
    assert bench.do("restart", "norhaven-server")["state"] == "done"


def test_logs_are_cleaned(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.log = frame(1, "2026-12-30T03:00:01.5Z 开始备份\n") + frame(2, "2026-12-30T03:00:02Z login password=hunter22 failed\n\n")
    lines = bench.do("logs", "app", lines=50)["lines"]
    assert lines == [
        {"at": "2026-12-30T03:00:01.5Z", "error": False, "text": "开始备份"},
        {"at": "2026-12-30T03:00:02Z", "error": True, "text": "login password=*** failed"},
    ]


# ---------- 更新 ----------


def test_update_keeps_settings_and_follows_new_image(bench) -> None:
    docker = bench.docker
    docker.images[docker.tags["ghcr.io/me/app:3"]]["Config"]["Volumes"] = {"/cache": {}}
    old = docker.box(
        "app", "ghcr.io/me/app:3", Env=["MY=1"], Labels={"com.docker.compose.project": "home"},
        host={"NetworkMode": "home_default", "Binds": ["/srv/app:/data"], "PortBindings": {"8000/tcp": [{"HostPort": "3080"}]}, "Links": ["/db:/app/pg"]},
        networks={"home_default": {"NetworkID": "n1", "Aliases": ["app", f"{1:012x}"], "IPAMConfig": {"IPv4Address": "172.20.0.9"}}, "proxy": {"NetworkID": "n2", "Aliases": None}},
        mounts=[{"Type": "bind", "Destination": "/data"}, {"Type": "volume", "Name": "a1b2", "Destination": "/cache", "RW": True}],
    )
    docker.publish("ghcr.io/me/app:3", "new", Env=["PATH=/bin", "NEW=1"], Cmd=["run", "--new"], Labels={"org.opencontainers.image.version": "2.0"})
    assert bench.do("update", "app") == {"state": "done", "changed": True, "version": "2.0"}
    assert [body["step"] for path, body in bench.told if body["state"] == "running"] == ["pull", "stop", "start", "check"]
    body = docker.created[0]
    assert body["Env"] == ["MY=1"], "镜像自带的由新镜像决定"
    assert "Cmd" not in body and "WorkingDir" not in body and "Hostname" not in body
    assert body["Labels"] == {"com.docker.compose.project": "home"}
    assert body["HostConfig"]["Binds"] == ["/srv/app:/data", "a1b2:/cache"], "没有起名的数据卷也要接上"
    assert body["HostConfig"]["Links"] == ["db:pg"]
    assert body["HostConfig"]["PortBindings"] == {"8000/tcp": [{"HostPort": "3080"}]}
    assert body["NetworkingConfig"]["EndpointsConfig"] == {"home_default": {"IPAMConfig": {"IPv4Address": "172.20.0.9"}, "Aliases": ["app"]}, "proxy": {}}
    assert docker.names() == {"app": "running"}
    assert old not in docker.boxes and "sha256:old" not in docker.images


def test_custom_command_is_kept(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3", Entrypoint=["sh"], Cmd=["run"], User="1000")
    bench.docker.publish("ghcr.io/me/app:3", "new")
    bench.do("update", "app")
    body = bench.docker.created[0]
    assert (body["Entrypoint"], body["Cmd"], body["User"]) == (["sh"], ["run"], "1000")


def test_old_docker_connects_other_networks_afterwards() -> None:
    bench = Bench("1.43")
    bench.docker.image("a:1", "old")
    bench.docker.box("app", "a:1", host={"NetworkMode": "one"}, networks={"one": {"NetworkID": "1"}, "two": {"NetworkID": "2"}})
    bench.docker.publish("a:1", "new")
    assert bench.do("update", "app")["state"] == "done"
    assert list(bench.docker.created[0]["NetworkingConfig"]["EndpointsConfig"]) == ["one"]
    assert set(bench.docker.find("app")["NetworkSettings"]["Networks"]) == {"one", "two"}


@pytest.mark.parametrize("mode", ["host", "none", "container:abc"])
def test_shared_network_has_no_endpoints(bench, mode: str) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3", host={"NetworkMode": mode}, networks={})
    bench.docker.publish("ghcr.io/me/app:3", "new")
    bench.do("update", "app")
    body = bench.docker.created[0]
    assert "NetworkingConfig" not in body and "Hostname" not in body or mode == "none"
    assert body["HostConfig"]["NetworkMode"] == mode


def test_nothing_changes_without_a_new_image(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    assert bench.do("update", "app") == {"state": "done", "changed": False, "version": "1.0"}
    assert bench.docker.calls == ["POST images create"]


@pytest.mark.parametrize(("how", "reason"), [("exit", "退出码 3"), ("loop", "一直在重启"), ("sick", "健康检查")])
def test_bad_version_is_replaced_by_the_old_one(bench, how: str, reason: str) -> None:
    old = bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.publish("ghcr.io/me/app:3", "new")
    bench.docker.behave["sha256:new"] = how
    found = bench.do("update", "app")
    assert (found["state"], found["restored"]) == ("failed", True)
    assert reason in found["error"]
    assert bench.docker.names() == {"app": "running"}
    assert bench.docker.find("app")["Id"] == old


@pytest.mark.parametrize("step", ["POST stop", "POST create", "POST start"])
def test_every_failing_step_restores(bench, step: str) -> None:
    old = bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.publish("ghcr.io/me/app:3", "new")
    real = bench.docker.handle

    def once(request):
        # 只有第一次失败，换回旧的时恢复正常；下载镜像用的也叫 create，不算。
        bench.docker.fail = {step} if "/containers/" in request.url.path and step not in seen else set()
        response = real(request)
        if response.status_code == 500:
            seen.add(step)
        return response

    seen: set[str] = set()
    bench.runner.engine = Engine(transport=httpx.MockTransport(once))
    found = bench.do("update", "app")
    assert (found["state"], found["restored"]) == ("failed", True)
    assert "hunter22" not in found["error"]
    assert bench.docker.names() == {"app": "running"}
    assert bench.docker.find("app")["Id"] == old


def test_failed_download_touches_nothing(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.denied.add("ghcr.io/me/app:3")
    found = bench.do("update", "app")
    assert found["restored"] and "下载镜像失败" in found["error"]
    assert bench.docker.calls == ["POST images create"]


def test_says_so_when_the_old_one_cannot_come_back(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.publish("ghcr.io/me/app:3", "new")
    bench.docker.fail = {"POST start"}
    assert bench.do("update", "app")["restored"] is False


def test_stopped_container_stays_stopped(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3", running=False)
    bench.docker.publish("ghcr.io/me/app:3", "new")
    assert bench.do("update", "app")["changed"]
    assert bench.docker.names() == {"app": "created"}


def test_health_check_is_waited_for(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    bench.docker.publish("ghcr.io/me/app:3", "new", Healthcheck={"Test": ["CMD", "x"], "Interval": int(30e9), "Retries": 3})
    swap, waits = Swap(bench.engine, clock=bench.clock, wait=bench.clock.wait), []

    def wait(seconds):
        bench.clock.wait(seconds)
        waits.append(seconds)
        bench.docker.find("app")["State"]["Health"] = {"Status": "healthy" if len(waits) > 50 else "starting"}

    swap.wait = wait
    bench.docker.behave["sha256:new"] = "good"
    assert swap.run("app")
    assert len(waits) > 50


def test_interrupted_update_is_rolled_back_on_start(bench) -> None:
    bench.docker.box("app" + OLD, "ghcr.io/me/app:3", running=False)
    bench.docker.box("done" + OLD, "ghcr.io/me/app:3", running=False)
    bench.docker.box("done", "ghcr.io/me/app:3")
    bench.docker.box("me" + OLD, "ghcr.io/me/app:3", running=False)
    assert Swap(bench.engine, clock=bench.clock, wait=bench.clock.wait).recover(skip="me") == ["app"]
    assert bench.docker.names() == {"app": "running", "done": "running", "me" + OLD: "exited"}


# ---------- 更新自己 ----------


def test_agent_is_replaced_by_a_helper(bench) -> None:
    ref = "ghcr.io/dear7575/norhaven:3"
    bench.docker.image(ref, "a1", Healthcheck={"Test": ["CMD", "x"]})
    me = bench.docker.box("norhaven-agent", ref, Env=["NORHAVEN_TOKEN=t"], Healthcheck={"Test": ["NONE"]}, host={"Binds": ["/var/run/docker.sock:/var/run/docker.sock"]})
    bench.runner.own = me[:12]
    bench.docker.publish(ref, "a2", Healthcheck={"Test": ["CMD", "x"]})
    assert bench.do("update", "norhaven-agent") == {"state": "running", "step": "pull", "note": ""}, "结果由帮手来报"
    helper = bench.docker.created[0]
    assert helper["Cmd"] == ["python", "-m", "agent", "replace", me, "t1"]
    assert helper["HostConfig"]["Binds"] == ["/var/run/docker.sock:/var/run/docker.sock"] and helper["HostConfig"]["AutoRemove"]
    assert HELPER not in {row["name"] for row in bench.runner.reporter.collect()}
    bench.told.clear()
    bench.runner.replace(me, "t1")
    assert bench.told[-1][1] == {"state": "done", "changed": True, "version": ""}
    assert bench.docker.find("norhaven-agent")["Config"]["Healthcheck"] == {"Test": ["NONE"]}
    assert "NORHAVEN_TOKEN=t" in bench.docker.find("norhaven-agent")["Config"]["Env"]


# ---------- 和服务器的连接 ----------


def test_result_is_retried_until_the_server_is_back(bench) -> None:
    bench.docker.box("app", "ghcr.io/me/app:3")
    answers = iter([502, 502, 204])
    bench.runner.server = Server("https://nh.example.com", "t-1", httpx.MockTransport(lambda _request: httpx.Response(next(answers))))
    bench.runner.finish("t1", {"state": "done"})
    assert next(answers, None) is None


def test_removed_agent_uninstalls_itself(bench) -> None:
    me = bench.docker.box("norhaven-agent", "ghcr.io/me/app:3")
    bench.runner.own = me[:12]
    bench.status = 401
    with pytest.raises(Refused):
        bench.runner.report()
    for _ in range(2):
        bench.runner._guard(bench.runner.report)
    assert bench.docker.names() == {"norhaven-agent": "running"}
    remove, early = bench.runner.engine.remove, []
    bench.runner.engine.remove = lambda key: (early.append(bench.runner.stopped.is_set()), remove(key))
    bench.runner._guard(bench.runner.report)
    assert early == [False], "先退出就来不及删除了"
    assert bench.docker.names() == {} and bench.runner.stopped.is_set()


def test_proxy_login_page_does_not_uninstall(bench) -> None:
    bench.runner.server = Server("https://nh.example.com", "t-1", httpx.MockTransport(lambda _request: httpx.Response(401)))
    for _ in range(5):
        bench.runner._guard(bench.runner.report)
    assert not bench.runner.stopped.is_set()


def test_docker_not_running() -> None:
    def refuse(_request):
        raise httpx.ConnectError("no such file")

    with pytest.raises(EngineError, match="连不上 Docker"):
        Engine(transport=httpx.MockTransport(refuse)).containers()


def test_swap_failure_carries_reason() -> None:
    assert SwapFailed("x", True).restored
