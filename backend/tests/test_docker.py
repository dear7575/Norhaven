import asyncio
import threading

import pytest
from fastapi.testclient import TestClient

from app.services.docker import DockerClient, DockerService
from app.services.hub import HubService
from app.services.outside import ServiceError
from tests.test_hub import notices  # noqa: F401


def row(name: str = "app", **values) -> dict:
    return {
        "id": "a1", "name": name, "image": f"ghcr.io/me/{name}:3", "state": "running", "exitCode": 0, "health": "", "restarts": 0, "policy": "no", "ports": ["80 → 80"],
        "cpu": 1.0, "memory": 100, "version": "1.0", "source": "https://github.com/me/app", "blocked": "", "update": False, "note": "", "role": "", **values,
    }


class Bench:
    def __init__(self, notices) -> None:
        self.notices, self.now = notices, 1_800_000_000
        bench = self

        class Client(DockerClient):
            def __init__(self, base_url, secret=None, save=lambda _secret: None) -> None:
                super().__init__(base_url, secret, save, bench.docker)

        self.hub = HubService(notices.repository, kinds={"docker": Client}, notices=notices)
        self.docker = DockerService(self.hub, notices, lambda: self.now)
        self.id = self.hub.login(None, "docker", "容器", "", {})["service"]["id"]

    def call(self, method: str, path: str, body=None, **query):
        return self.hub.send(self.id, method, path.split("/"), query, body, set())["data"]

    def host(self, name: str = "东京 02", allow=("restart", "update")) -> tuple[str, str]:
        made = self.call("POST", "hosts", {"name": name, "allow": list(allow)})
        return made["id"], made["token"]

    def report(self, token: str, *rows: dict, after: int = 60, allow=("restart", "update")) -> list[str]:
        before = self.notices.repository.notices(1)[1]
        self.now += after
        self.docker.report(self.docker.find(token)[0], {"version": "4.2.0", "allow": list(allow), "containers": list(rows)})
        return self.fresh(before)

    def fresh(self, before: int) -> list[str]:
        rows, total = self.notices.repository.notices(50)
        return [item["title"] for item in rows[:total - before]]

    def check(self, after: int) -> list[str]:
        before = self.notices.repository.notices(1)[1]
        self.now += after
        self.docker.check()
        return self.fresh(before)

    def last(self) -> dict:
        return self.notices.repository.notices(1)[0][0]


@pytest.fixture
def bench(notices):  # noqa: F811
    return Bench(notices)


# ---------- 机器 ----------


def test_token_is_shown_once_and_only_digest_is_kept(bench) -> None:
    host_id, token = bench.host()
    kept = bench.docker.store.host(bench.id, host_id)
    assert token not in str(kept)
    assert token not in str(bench.call("GET", "containers"))
    assert bench.docker.find(token)[0]["id"] == host_id
    assert bench.docker.find("wrong") == (None, False), "不认识的不让它卸载"
    assert bench.docker.find("") == (None, False)


def test_new_command_replaces_the_old_only_when_used(bench) -> None:
    host_id, old = bench.host()
    new = bench.call("POST", f"hosts/{host_id}/token", {"allow": ["update"]})["token"]
    assert bench.docker.find(old)[0], "还没重新安装，原来的照常使用"
    assert bench.docker.find(new)[0]
    assert bench.docker.find(old) == (None, False)


def test_removed_host_is_told_to_uninstall(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row())
    bench.call("DELETE", f"hosts/{host_id}")
    assert bench.call("GET", "containers") == {"hosts": [], "containers": [], "tasks": []}
    assert bench.docker.find(token) == (None, True)
    _, other = bench.host("香港 01")
    bench.hub.delete(bench.id)
    assert bench.docker.find(other) == (None, True)


# ---------- 提醒 ----------


def test_first_report_is_quiet(bench) -> None:
    _, token = bench.host()
    assert bench.report(token, row(state="exited", exitCode=1)) == []
    assert bench.report(token, row()) == [], "没提醒过的，恢复了也不说"


def test_crash_is_told_once_and_again_on_recovery(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row("backup"))
    assert bench.report(token, row("backup", state="exited", exitCode=1)) == ["backup 出了问题"]
    assert bench.last()["body"] == "东京 02，异常退出，退出码 1"
    assert bench.notices.push.sent[-1]["about"] == {"type": "docker", "service": bench.id, "id": f"{host_id}/backup", "name": "backup"}
    assert bench.report(token, row("backup", state="exited", exitCode=1)) == []
    found = bench.hub.status(bench.hub.repository.service(bench.id), fresh=True)
    assert found["counts"] == {"total": 1, "running": 0, "stopped": 1, "updates": 0, "hosts": 1}
    assert [item["title"] for item in found["issues"]] == ["backup 出了问题"] and found["issues"][0]["told"]
    assert bench.report(token, row("backup")) == ["backup 恢复了"]


@pytest.mark.parametrize("values", [
    {"exitCode": 0}, {"exitCode": 143}, {"exitCode": 137}, {"exitCode": 1, "policy": "unless-stopped"},
])
def test_stopped_by_hand_or_finished_is_not_a_problem(bench, values: dict) -> None:
    _, token = bench.host()
    bench.report(token, row())
    assert bench.report(token, row(state="exited", **values)) == []


def test_out_of_memory_and_unhealthy(bench) -> None:
    _, token = bench.host()
    bench.report(token, row("a"), row("b"))
    assert set(bench.report(token, row("a", state="exited", exitCode=137, oom=True), row("b", health="unhealthy"))) == {"a 出了问题", "b 出了问题"}


def test_restarting_again_and_again(bench) -> None:
    _, token = bench.host()
    bench.report(token, row(restarts=5))
    assert bench.report(token, row(restarts=6)) == []
    assert bench.report(token, row(restarts=8)) == ["app 出了问题"]
    assert bench.report(token, row(restarts=8)) == []
    # 十分钟没有再重启才算好了。
    assert bench.report(token, row(restarts=8), after=600) == ["app 恢复了"]


def test_many_problems_are_one_notice(bench) -> None:
    _, token = bench.host()
    names = ["a", "b", "c", "d"]
    bench.report(token, *[row(name) for name in names])
    assert bench.report(token, *[row(name, state="exited", exitCode=1) for name in names]) == ["东京 02 有 4 个容器出了问题"]


def test_quiet_host(bench) -> None:
    host_id, token = bench.host()
    assert bench.check(3600) == [], "还没装好的不提醒"
    bench.report(token, row())
    assert bench.check(170) == []
    assert bench.check(20) == ["东京 02 的容器小程序连不上"]
    assert bench.check(60) == []
    with pytest.raises(ServiceError, match="没有连上"):
        bench.call("POST", f"hosts/{host_id}/containers/app/restart")
    assert bench.report(token, row()) == ["东京 02 的容器小程序已恢复连接"]


def test_disabled_module_is_quiet(bench) -> None:
    _, token = bench.host()
    bench.report(token, row())
    bench.hub.enable(bench.id, False)
    assert bench.report(token, row(state="exited", exitCode=1)) == []
    assert bench.check(3600) == []


# ---------- 操作 ----------


def test_restart_is_picked_up_and_recorded(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row())
    task = bench.call("POST", f"hosts/{host_id}/containers/app/restart")
    assert task["state"] == "queued"
    with pytest.raises(ValueError, match="还没做完"):
        bench.call("POST", f"hosts/{host_id}/containers/app/stop")
    host = bench.docker.find(token)[0]
    assert bench.docker.claim(host_id) == {"id": task["id"], "action": "restart", "container": "app"}
    assert bench.docker.claim(host_id) is None
    # 中间停下的一会儿不算问题。
    assert bench.report(token, row(state="exited", exitCode=1)) == []
    bench.docker.result(host, task["id"], {"state": "done"})
    assert bench.call("GET", f"tasks/{task['id']}")["state"] == "done"
    recorded = [(item["action"], item["target"], item["error"]) for item in bench.hub.repository.actions(bench.id)]
    assert recorded[:2] == [("停止容器", "app（东京 02）", "上一个操作还没做完"), ("重启容器", "app（东京 02）", "")]


def test_update_steps_and_versions(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row(update=True))
    task = bench.call("POST", f"hosts/{host_id}/containers/app/update")
    host = bench.docker.find(token)[0]
    bench.docker.claim(host_id)
    for step in ("pull", "stop"):
        bench.docker.result(host, task["id"], {"state": "running", "step": step})
    found = bench.call("GET", f"hosts/{host_id}/containers/app")
    assert found["task"] == task["id"]
    assert [step["step"] for step in found["tasks"][0]["steps"]] == ["pull", "stop"]
    # 更新时容器会有一会儿不在。
    bench.report(token)
    assert bench.call("GET", f"hosts/{host_id}/containers/app")["name"] == "app"
    bench.docker.result(host, task["id"], {"state": "done", "changed": True, "version": "2.0"})
    done = bench.call("GET", f"tasks/{task['id']}")
    assert (done["oldVersion"], done["newVersion"]) == ("1.0", "2.0")


def test_failed_update_is_told(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row(update=True))
    before = bench.notices.repository.notices(1)[1]
    task = bench.call("POST", f"hosts/{host_id}/containers/app/update")
    bench.docker.claim(host_id)
    bench.docker.result(bench.docker.find(token)[0], task["id"], {"state": "failed", "error": "新版本启动后退出了，退出码 3", "restored": True})
    assert bench.fresh(before) == ["app 没有更新成功"]
    assert "已换回旧版本" in bench.last()["body"]
    assert "退出码 3" in bench.hub.repository.actions(bench.id)[0]["error"]


def test_update_all_goes_one_by_one_and_stops(bench) -> None:
    host_id, token = bench.host()
    other, second = bench.host("香港 01")
    bench.report(token, row("norhaven", update=True, role="server"), row("a", update=True), row("same"))
    bench.report(second, row("b", update=True), after=1)
    with pytest.raises(ValueError):
        bench.call("POST", "update-all", {"items": [f"{host_id}/same"]})
    tasks = bench.call("POST", "update-all", {"items": [f"{host_id}/norhaven", f"{host_id}/a", f"{other}/b"]})["tasks"]
    assert [(task["container"], task["state"]) for task in tasks] == [("a", "queued"), ("b", "waiting"), ("norhaven", "waiting")]
    assert bench.docker.claim(other) is None, "还没轮到"
    first = bench.docker.claim(host_id)
    bench.docker.result(bench.docker.find(token)[0], first["id"], {"state": "done", "changed": True})
    next_one = bench.docker.claim(other)
    assert next_one["container"] == "b"
    bench.docker.result(bench.docker.find(second)[0], next_one["id"], {"state": "failed", "error": "下载镜像失败", "restored": True})
    assert bench.docker.claim(host_id) is None
    assert bench.call("GET", f"tasks/{tasks[2]['id']}")["error"] == "前面的没有成功，已停下"


def test_order_nobody_takes_expires(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row())
    task = bench.call("POST", f"hosts/{host_id}/containers/app/stop")
    bench.now += 61
    assert bench.docker.claim(host_id) is None, "过了很久不能突然执行"
    assert bench.call("GET", f"tasks/{task['id']}")["error"] == "这台机器没有回应，已取消"


def test_late_result_still_counts(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row("norhaven", update=True, role="server"))
    task = bench.call("POST", f"hosts/{host_id}/containers/norhaven/update")
    bench.docker.claim(host_id)
    bench.now += 46 * 60
    bench.docker.check()
    assert bench.call("GET", f"tasks/{task['id']}")["state"] == "failed"
    bench.docker.result(bench.docker.find(token)[0], task["id"], {"state": "done", "changed": True, "version": "4.3.0"})
    assert bench.call("GET", f"tasks/{task['id']}")["state"] == "done"


def test_what_cannot_be_done_is_explained(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row("nh", role="server"), row("me", role="agent"), row("local", blocked="本机构建的镜像"), allow=("restart", "update"))
    path = f"hosts/{host_id}/containers"
    for name, action, reason in (("nh", "stop", "连不上"), ("me", "restart", "小程序自己"), ("local", "update", "本机构建"), ("me", "stop", "小程序自己")):
        with pytest.raises(ValueError, match=reason):
            bench.call("POST", f"{path}/{name}/{action}")
    bench.report(token, row(), allow=())
    with pytest.raises(ValueError, match="没有允许"):
        bench.call("POST", f"{path}/app/restart")
    for action in ("exec", "remove"):
        with pytest.raises(LookupError):
            bench.call("POST", f"{path}/app/{action}")


def test_one_host_cannot_answer_for_another(bench) -> None:
    host_id, token = bench.host()
    _, second = bench.host("香港 01")
    bench.report(token, row())
    task = bench.call("POST", f"hosts/{host_id}/containers/app/restart")
    with pytest.raises(LookupError):
        bench.docker.result(bench.docker.find(second)[0], task["id"], {"state": "done"})


def test_logs_pass_through_without_being_saved(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row())

    def agent() -> None:
        while not (task := bench.docker.claim(host_id)):
            pass
        assert (task["action"], task["container"], task["lines"]) == ("logs", "app", 50)
        bench.docker.result(bench.docker.find(token)[0], task["id"], {"state": "done", "lines": [{"at": "x", "error": True, "text": "只在这里出现"}]})

    threading.Thread(target=agent, daemon=True).start()
    assert bench.call("GET", f"hosts/{host_id}/containers/app/logs", lines="50") == {"lines": [{"at": "x", "error": True, "text": "只在这里出现"}]}
    with bench.docker.store.engine.connect() as connection:
        assert "只在这里出现" not in "\n".join(connection.connection.driver_connection.iterdump())


def test_memory_hours(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row(memory=100))
    bench.report(token, row(memory=300))
    bench.report(token, row(memory=200), after=3600)
    hours = bench.call("GET", f"hosts/{host_id}/containers/app")["hours"]
    assert len(hours) == 24 and hours[-2:] == [300, 200] and hours[0] is None


def test_poll_wakes_up_for_new_orders(bench) -> None:
    host_id, token = bench.host()
    bench.report(token, row())
    bench.docker.POLL_STEP = 0.01

    async def here() -> bool:
        return False

    async def away() -> bool:
        return True

    async def run() -> None:
        assert await bench.docker.poll(host_id, 0.05, here) is None
        waiting = asyncio.create_task(bench.docker.poll(host_id, 5, here))
        await asyncio.sleep(0.05)
        bench.call("POST", f"hosts/{host_id}/containers/app/restart")
        assert (await waiting)["action"] == "restart"

    asyncio.run(run())
    bench.report(token, row("b"))
    bench.call("POST", f"hosts/{host_id}/containers/b/restart")
    assert asyncio.run(bench.docker.poll(host_id, 0.05, away)) is None, "已经断开的不能领"
    assert bench.docker.claim(host_id)["container"] == "b"


# ---------- 接口 ----------


def test_agent_endpoints(test_client, bench, monkeypatch) -> None:
    import app.api.docker as api

    monkeypatch.setattr(api, "docker_service", bench.docker)
    monkeypatch.setattr(api, "POLL_SECONDS", 0)
    host_id, token = bench.host()
    outside = TestClient(test_client.app)
    headers = {"x-docker-token": token}
    script = outside.get("/api/docker/install", headers=headers)
    assert script.status_code == 200 and "norhaven-agent" in script.text and token not in script.text
    refused = outside.get("/api/docker/install")
    assert refused.status_code == 401 and "x-docker-gone" not in refused.headers
    assert outside.post("/api/docker/agent/report", headers=headers, json={"allow": ["restart", "exec"], "containers": [row()]}).status_code == 204
    assert bench.call("GET", "containers")["hosts"][0]["allow"] == ["restart"]
    assert outside.get("/api/docker/agent/poll", headers=headers).status_code == 204
    task = bench.call("POST", f"hosts/{host_id}/containers/app/restart")
    assert outside.get("/api/docker/agent/poll", headers=headers).json()["id"] == task["id"]
    assert outside.post(f"/api/docker/agent/tasks/{task['id']}", headers=headers, json={"state": "done"}).status_code == 204
    assert outside.post("/api/docker/agent/tasks/none", headers=headers, json={"state": "done"}).status_code == 404
    assert outside.post("/api/docker/agent/report", headers=headers, content=b"[1]").status_code == 400
    bench.call("DELETE", f"hosts/{host_id}")
    assert outside.get("/api/docker/agent/poll", headers=headers).headers["x-docker-gone"] == "1"
    # 其他接口不认小程序的 Token。
    assert outside.get("/api/hub/overview", headers=headers).status_code == 401
    assert outside.get("/api/docker/agentx", headers=headers).status_code == 401
