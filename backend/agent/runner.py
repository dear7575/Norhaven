"""连接 Norhaven：上报状态，领取并执行操作。"""

import logging
import queue
import threading
import time
from collections.abc import Callable
from typing import Any
from urllib.parse import quote

import httpx

from agent.engine import Engine, EngineError
from agent.report import HELPER, SERVER_IMAGE, Reporter
from agent.swap import OLD, Swap, SwapFailed


logger = logging.getLogger(__name__)
REPORT_SECONDS = 60
CHECK_SECONDS = 1800
RETRY_SECONDS = 10
# 连续几次说 Token 失效才当真。
REFUSALS = 3
LOG_LINES = 200
MAX_LOG_LINES = 500
# 各个操作需要的权限；查看不需要。
NEEDS = {"start": "restart", "stop": "restart", "restart": "restart", "update": "update"}


class Refused(RuntimeError):
    """这台机器已经在 App 里移除。"""


class Server:
    """Norhaven 给小程序用的接口。"""

    def __init__(self, url: str, token: str, transport: httpx.BaseTransport | None = None) -> None:
        """[transport] 供测试替换。"""

        # 不跟随跳转，避免把 Token 带到别处。
        self.client = httpx.Client(base_url=f"{url.rstrip('/')}/api/docker/agent", headers={"x-docker-token": token}, transport=transport, timeout=30, trust_env=False)

    def _send(self, method: str, path: str, timeout: float = 30, **options: Any) -> httpx.Response:
        response = self.client.request(method, path, timeout=timeout, **options)
        # 反向代理自己的登录也会返回 401，只认 Norhaven 说的。
        if response.status_code == 401 and response.headers.get("x-docker-gone"):
            raise Refused("Token 已失效")
        response.raise_for_status()
        return response

    def report(self, body: dict[str, Any]) -> None:
        """上报状态。"""

        self._send("POST", "/report", json=body)

    def poll(self) -> dict[str, Any] | None:
        """等待下一个操作，没有时返回空。"""

        response = self._send("GET", "/poll", 45)
        return response.json() if response.status_code == 200 else None

    def result(self, task_id: str, body: dict[str, Any]) -> None:
        """回报进度或结果。"""

        self._send("POST", f"/tasks/{quote(task_id, safe='')}", json=body)


class Runner:
    """小程序的主体。"""

    def __init__(self, engine: Engine, server: Server, allow: set[str], version: str, own: str = "",
                 wait: Callable[[float], None] = time.sleep, clock: Callable[[], float] = time.monotonic) -> None:
        """[allow] 是安装时允许的操作，[own] 是自己的容器编号。"""

        self.engine = engine
        self.server = server
        self.allow = allow
        self.version = version
        self.own = own
        self.wait = wait
        self.clock = clock
        self.reporter = Reporter(engine, own)
        self.wake = threading.Event()
        self.jobs: queue.Queue[dict[str, Any]] = queue.Queue()
        self.stopped = threading.Event()
        self.refusals = 0

    # ---------- 上报 ----------

    def report(self) -> None:
        """上报一次。"""

        self.server.report({"version": self.version, "allow": sorted(self.allow), "containers": self.reporter.collect()})

    def _guard(self, action: Callable[[], Any]) -> Any:
        """执行一次和服务器有关的事；连不上时返回空，被移除时停下来。"""

        try:
            found = action()
            self.refusals = 0
            return found
        except Refused:
            self.refusals += 1
            if self.refusals >= REFUSALS:
                self.leave()
        except EngineError as exc:
            logger.warning("读取容器失败：%s", exc)
        except (httpx.HTTPError, ValueError) as exc:
            logger.info("没有连上 Norhaven：%s", type(exc).__name__)
        return None

    def report_loop(self) -> None:
        """定时上报，容器有变化时马上上报。"""

        checked = float("-inf")
        while not self.stopped.is_set():
            if self.clock() - checked >= CHECK_SECONDS:
                checked = self.clock()
                self._guard(self.reporter.check)
            self._guard(self.report)
            if self.wake.wait(REPORT_SECONDS):
                # 重启时会连着来几条，稍等一下合成一次。
                self.wait(1)
                self.wake.clear()

    def event_loop(self) -> None:
        """有容器启动、退出时叫醒上报。"""

        while not self.stopped.is_set():
            try:
                for _ in self.engine.events():
                    self.wake.set()
            except (EngineError, httpx.HTTPError, ValueError) as exc:
                logger.info("Docker 事件断开：%s", exc)
            self.wait(RETRY_SECONDS)

    # ---------- 操作 ----------

    def poll_loop(self) -> None:
        """领取操作；查看日志马上做，改动的排队一个一个做。"""

        while not self.stopped.is_set():
            before = self.clock()
            task = self._guard(self.server.poll)
            if task:
                if task.get("action") == "logs":
                    threading.Thread(target=self.run, args=(task,), daemon=True).start()
                else:
                    self.jobs.put(task)
            elif self.clock() - before < 1:
                self.wait(RETRY_SECONDS)

    def work_loop(self) -> None:
        """执行排队的操作。"""

        while not self.stopped.is_set():
            try:
                self.run(self.jobs.get(timeout=5))
            except queue.Empty:
                continue

    def run(self, task: dict[str, Any]) -> None:
        """执行一个操作并回报；这里再检查一遍权限，不看服务器怎么说。"""

        task_id, action = str(task.get("id") or ""), str(task.get("action") or "")
        logger.info("执行操作：action=%s container=%s", action, task.get("container"))
        try:
            data = self._do(action, task)
        except SwapFailed as exc:
            self.finish(task_id, {"state": "failed", "error": str(exc), "restored": exc.restored})
        except (EngineError, ValueError) as exc:
            self.finish(task_id, {"state": "failed", "error": str(exc)})
        except Exception as exc:
            logger.exception("操作出错：%s", exc)
            self.finish(task_id, {"state": "failed", "error": "小程序出错了，请看它的日志"})
        else:
            if data is not None:
                self.finish(task_id, {"state": "done", **data})
        self.wake.set()

    def _do(self, action: str, task: dict[str, Any]) -> dict[str, Any] | None:
        if action == "check":
            self.reporter.check(force=True)
            return {}
        if action not in {"logs", *NEEDS}:
            raise ValueError("不支持这个操作")
        if NEEDS.get(action) not in {None, *self.allow}:
            raise ValueError("安装时没有允许这个操作")
        one = self.engine.container(str(task.get("container") or ""))
        container_id, name = one["Id"], one["Name"].strip("/")
        if action == "logs":
            lines = min(max(int(task.get("lines") or LOG_LINES), 1), MAX_LOG_LINES)
            return {"lines": self.engine.logs(container_id, bool(one["Config"].get("Tty")), lines)}
        if name.endswith(OLD) or name == HELPER:
            raise ValueError("这是更新时用的容器")
        own = bool(self.own) and container_id.startswith(self.own)
        if own and action != "update":
            raise ValueError("小程序不能停止自己")
        if action == "stop" and SERVER_IMAGE.search(one["Config"]["Image"]):
            raise ValueError("停掉 Norhaven 后，App 就连不上了")
        if action == "update":
            return self._update_self(one, str(task["id"])) if own else self._update(container_id, str(task["id"]))
        {"start": self.engine.start, "stop": self.engine.stop, "restart": self.engine.restart}[action](container_id)
        return {}

    def _update(self, container_id: str, task_id: str) -> dict[str, Any]:
        def tell(step: str, note: str) -> None:
            self._quiet(task_id, {"state": "running", "step": step, "note": note})

        return self._swap(container_id, tell)

    def _swap(self, container_id: str, tell: Callable[[str, str], None]) -> dict[str, Any]:
        name = self.engine.container(container_id)["Name"].strip("/")
        changed = Swap(self.engine, tell, self.clock, self.wait).run(container_id)
        labels = self.engine.container(name)["Config"].get("Labels") or {}
        return {"changed": changed, "version": str(labels.get("org.opencontainers.image.version") or "")[:40]}

    def _update_self(self, one: dict[str, Any], task_id: str) -> dict[str, Any] | None:
        """自己停下后就不能继续了，请一个用新镜像启动的帮手来换。"""

        ref = one["Config"]["Image"]
        self._quiet(task_id, {"state": "running", "step": "pull", "note": ""})
        self.engine.pull(ref)
        if self.engine.image(ref)["Id"] == one["Image"]:
            return {"changed": False}
        host = one["HostConfig"]
        try:
            self.engine.remove(HELPER)
        except EngineError:
            # 平时没有留下来的帮手。
            pass
        self.engine.create(HELPER, {
            "Image": ref, "Cmd": ["python", "-m", "agent", "replace", one["Id"], task_id], "Env": one["Config"].get("Env") or [],
            "Healthcheck": {"Test": ["NONE"]},
            "HostConfig": {
                "AutoRemove": True, "ReadonlyRootfs": True,
                **{key: host[key] for key in ("Binds", "ExtraHosts", "CapDrop", "SecurityOpt", "NetworkMode", "Memory") if host.get(key)},
            },
        })
        self.engine.start(HELPER)
        return None

    def replace(self, container_id: str, task_id: str) -> None:
        """帮手做的事：把小程序换成新的。"""

        try:
            self.finish(task_id, {"state": "done", **self._swap(container_id, lambda step, note: self._quiet(task_id, {"state": "running", "step": step, "note": note}))})
        except SwapFailed as exc:
            self.finish(task_id, {"state": "failed", "error": str(exc), "restored": exc.restored})
        except EngineError as exc:
            self.finish(task_id, {"state": "failed", "error": str(exc)})

    def _quiet(self, task_id: str, body: dict[str, Any]) -> None:
        # 更新 Norhaven 自己时会连不上，进度丢了没关系。
        try:
            self.server.result(task_id, body)
        except (httpx.HTTPError, Refused):
            logger.info("进度没有报上去")

    def finish(self, task_id: str, body: dict[str, Any]) -> None:
        """回报结果，连不上时一直重试一段时间。"""

        for delay in (0, 2, 5, 10, 20, 30, 60, 120, 300):
            self.wait(delay)
            try:
                self.server.result(task_id, body)
                return
            except Refused:
                return
            except httpx.HTTPStatusError as exc:
                if exc.response.status_code < 500:
                    logger.info("结果没有被接受：%s", exc.response.status_code)
                    return
            except httpx.HTTPError:
                continue
        logger.warning("结果没有报上去")

    def leave(self) -> None:
        """在 App 里移除后，把自己也删掉。"""

        logger.info("已在 App 里移除，正在卸载")
        if self.own:
            try:
                self.engine.remove(self.own)
            except EngineError as exc:
                logger.warning("没有卸载：%s", exc)
        # 主线程等着这个信号退出；先退出的话，删除的请求发不出去，Docker 又会把它拉起来。
        self.stopped.set()

    # ---------- 启动 ----------

    def start(self) -> None:
        """处理好上次没做完的更新，然后开始工作，直到被移除。"""

        try:
            me = self.engine.container(self.own)["Name"].strip("/") if self.own else ""
            for name in Swap(self.engine, clock=self.clock, wait=self.wait).recover(skip=me):
                logger.warning("上次更新没有做完，已换回旧的：%s", name)
        except EngineError as exc:
            logger.warning("没有检查上次的更新：%s", exc)
        for loop in (self.report_loop, self.event_loop, self.poll_loop, self.work_loop):
            threading.Thread(target=loop, name=loop.__name__, daemon=True).start()
        self.stopped.wait()
