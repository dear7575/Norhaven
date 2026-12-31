"""用真正的 Docker 检查容器小程序：python tests/real_docker.py

由 GitHub 运行，需要本机有 Docker，并在 localhost:5000 开着一个镜像仓库。文件名不以 test_ 开头，平时跑测试时不会执行。
"""

import json
import os
import subprocess
import sys
import tempfile
import time
import traceback
from collections.abc import Callable
from pathlib import Path

import httpx


BACKEND = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

from agent.engine import Engine
from agent.report import Reporter
from agent.swap import OLD, Swap, SwapFailed


REF = "localhost:5000/probe:latest"
NORHAVEN = "localhost:5000/norhaven:3"
PASSWORD = "check-only-password"


def docker(*arguments: str) -> str:
    """执行 docker 命令，失败时把原因也打印出来。"""

    done = subprocess.run(["docker", *arguments], capture_output=True, text=True)
    assert done.returncode == 0, f"docker {' '.join(arguments[:3])}：{done.stderr}"
    return done.stdout.strip()


def publish(ref: str, dockerfile: str) -> None:
    """在仓库里发布新版本，本机的标签保持原来的，和在别处发布一样。"""

    # 新版 Docker 重新构建后，没有标签的旧镜像会直接消失，所以先留一个标签。
    had = subprocess.run(["docker", "tag", ref, "probe-before"], capture_output=True).returncode == 0
    with tempfile.TemporaryDirectory() as folder:
        Path(folder, "Dockerfile").write_text(dockerfile, encoding="utf-8")
        docker("build", "-q", "-t", ref, folder)
    docker("push", "-q", ref)
    if had:
        docker("tag", "probe-before", ref)
        docker("rmi", "probe-before")


def probe(version: str, command: str) -> None:
    """发布一个只用来测试的小镜像。"""

    publish(REF, "\n".join((
        "FROM busybox:1.37", f"ENV BUILT={version}", f"LABEL org.opencontainers.image.version={version}", "VOLUME /cache", "STOPSIGNAL SIGKILL",
        f'CMD ["sh", "-c", "echo {version}; {command}"]', "",
    )))


def inspect(name: str) -> dict:
    """读取容器的详情。"""

    return json.loads(docker("inspect", name))[0]


def until(what: str, check: Callable[[], object], seconds: int = 120) -> object:
    """等到条件满足。"""

    for _ in range(seconds):
        if found := check():
            return found
        time.sleep(1)
    raise AssertionError(f"没有等到：{what}")


def check_swap() -> None:
    """更新成功时设置和数据都在，失败时换回旧的。"""

    probe("1.0", "sleep infinity")
    docker("network", "create", "one")
    docker("network", "create", "two")
    docker("run", "-d", "--name", "probe", "--network", "one", "--network-alias", "web", "-e", "MINE=1", "-v", "kept:/data", "-p", "127.0.0.1:18080:80",
           "--restart", "unless-stopped", "--memory", "64m", "--label", "note=mine", REF)
    docker("network", "connect", "two", "probe")
    docker("exec", "probe", "sh", "-c", "echo a > /data/x; echo b > /cache/x")
    engine = Engine()
    reporter = Reporter(engine)

    def row() -> dict:
        reporter.check(force=True)
        return next(item for item in reporter.collect() if item["name"] == "probe")

    assert row()["update"] is False
    assert (row()["version"], row()["ports"]) == ("1.0", ["18080 → 80"])
    probe("2.0", "sleep infinity")
    assert row()["update"] is True

    assert Swap(engine).run("probe")
    now = inspect("probe")
    assert now["State"]["Running"] and now["Config"]["Labels"]["org.opencontainers.image.version"] == "2.0"
    assert now["Config"]["Labels"]["note"] == "mine"
    assert {"MINE=1", "BUILT=2.0"} <= set(now["Config"]["Env"]) and "BUILT=1.0" not in now["Config"]["Env"]
    assert docker("exec", "probe", "cat", "/data/x", "/cache/x").split() == ["a", "b"]
    assert set(now["NetworkSettings"]["Networks"]) == {"one", "two"} and "web" in now["NetworkSettings"]["Networks"]["one"]["Aliases"]
    assert (now["HostConfig"]["Memory"], now["HostConfig"]["RestartPolicy"]["Name"]) == (64 * 1024 * 1024, "unless-stopped")
    assert now["HostConfig"]["PortBindings"]["80/tcp"][0]["HostPort"] == "18080"
    assert OLD not in docker("ps", "-a", "--format", "{{.Names}}")
    assert row()["update"] is False
    assert not Swap(engine).run("probe"), "没有新版本时不动"
    print("更新成功，设置和数据都在")

    probe("3.0", "exit 3")
    try:
        Swap(engine).run("probe")
        raise AssertionError("坏的版本应当失败")
    except SwapFailed as exc:
        assert exc.restored, str(exc)
        print(f"坏的版本已换回：{exc}")
    now = inspect("probe")
    assert now["State"]["Running"] and now["Config"]["Labels"]["org.opencontainers.image.version"] == "2.0"
    assert docker("exec", "probe", "cat", "/data/x", "/cache/x").split() == ["a", "b"]
    assert OLD not in docker("ps", "-a", "--format", "{{.Names}}")
    assert any(line["text"] == "2.0" for line in engine.logs(inspect("probe")["Id"], False, 50))


def check_together() -> None:
    """从安装命令开始，和真正的服务器一起走一遍。"""

    docker("build", "-q", "-t", NORHAVEN, str(BACKEND.parent))
    docker("push", "-q", NORHAVEN)
    docker("run", "-d", "--name", "norhaven-server", "-p", "8000:8000", "-v", "norhaven-data:/app/data", "-e", f"ADMIN_PASSWORD={PASSWORD}", "-e", "CREDENTIAL_ENCRYPTION_KEY=" + "k" * 48, NORHAVEN)
    client = httpx.Client(base_url="http://localhost:8000", headers={"x-admin-password": PASSWORD}, timeout=60)

    def alive() -> bool:
        try:
            return client.get("/health").status_code == 200
        except httpx.HTTPError:
            return False

    until("服务器启动", alive)
    service = client.post("/api/hub/services/login", json={"kind": "docker", "name": "容器"}).raise_for_status().json()["service"]["id"]

    def call(method: str, path: str, body: dict | None = None) -> dict:
        response = client.request(method, f"/api/hub/services/{service}/api/{path}", json=body)
        assert response.status_code == 200, response.text
        return response.json()["data"]

    def container(name: str) -> dict | None:
        return next((item for item in call("GET", "containers")["containers"] if item["name"] == name), None)

    def finish(name: str, action: str, seconds: int = 180) -> dict:
        task = call("POST", f"hosts/{host}/containers/{name}/{action}")
        return until(f"{name} {action}", lambda: (found := call("GET", f"tasks/{task['id']}"))["state"] in {"done", "failed"} and found, seconds)

    made = call("POST", "hosts", {"name": "测试机", "allow": ["restart", "update"]})
    host = made["id"]
    script = httpx.get("http://localhost:8000/api/docker/install", headers={"x-docker-token": made["token"]}).raise_for_status().text
    installed = subprocess.run(["sudo", "-E", "sh", "-s", "--", "http://host.docker.internal:8000", made["token"], "restart,update"], input=script, text=True,
                               capture_output=True, env={**os.environ, "NORHAVEN_IMAGE": NORHAVEN})
    assert installed.returncode == 0, installed.stdout + installed.stderr
    assert made["token"] not in docker("exec", "norhaven-agent", "cat", "/proc/1/cmdline")
    until("第一次上报", lambda: container("probe"))
    assert container("norhaven-agent")["role"] == "agent" and container("norhaven-server")["role"] == "server"
    assert call("GET", "hosts/" + host + "/containers/probe/logs")["lines"]
    print("安装和上报正常")

    assert finish("probe", "restart")["state"] == "done"
    assert finish("probe", "stop")["state"] == "done"
    assert not inspect("probe")["State"]["Running"]
    assert finish("probe", "start")["state"] == "done"
    probe("4.0", "sleep infinity")
    done = finish("probe", "update")
    assert (done["state"], done["oldVersion"], done["newVersion"]) == ("done", "2.0", "4.0"), done
    print("从 App 操作正常")

    before = inspect("norhaven-agent")["Id"]
    publish(NORHAVEN, f"FROM {NORHAVEN}\nLABEL org.opencontainers.image.version=next\n")
    done = finish("norhaven-agent", "update", 240)
    assert (done["state"], done["newVersion"]) == ("done", "next"), done
    assert inspect("norhaven-agent")["Id"] != before
    until("换新后继续上报", lambda: (container("norhaven-agent") or {}).get("version") == "next")
    assert inspect("norhaven-agent")["HostConfig"]["ReadonlyRootfs"] and inspect("norhaven-agent")["HostConfig"]["CapDrop"] == ["ALL"]
    print("小程序换掉了自己")

    # 更新服务器自己：中间会断开，换好后结果仍然报得上来。
    task = call("POST", f"hosts/{host}/containers/norhaven-server/update")
    until("服务器换新", lambda: inspect("norhaven-server")["Config"]["Labels"].get("org.opencontainers.image.version") == "next" if "norhaven-server" in docker("ps", "--format", "{{.Names}}").split() else False)
    until("服务器恢复", alive)
    until("补报结果", lambda: call("GET", f"tasks/{task['id']}")["state"] == "done")
    print("服务器换掉了自己")

    call("DELETE", f"hosts/{host}")
    until("移除后自己卸载", lambda: "norhaven-agent" not in docker("ps", "-a", "--format", "{{.Names}}").split(), 180)
    print("移除后自己卸载了")


def main() -> None:
    """依次检查。"""

    check_swap()
    check_together()


def report(exc: Exception) -> None:
    """把原因和现场写成 GitHub 的批注，不用翻日志。"""

    parts = ["".join(traceback.format_exception(exc))[-2500:]]
    for name in ("norhaven-agent", "norhaven-server", "probe"):
        logs = subprocess.run(["docker", "logs", "--tail", "15", name], capture_output=True, text=True)
        parts.append(f"[{name}]\n{(logs.stdout + logs.stderr)[-1200:]}")
    for part in parts:
        text = part.replace("%", "%25").replace("\r", "").replace("\n", "%0A")
        print(f"::error title=容器检查::{text}")


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        report(exc)
        raise
