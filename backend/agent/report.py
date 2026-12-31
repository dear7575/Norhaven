"""整理要上报的内容；环境变量、挂载目录和标签都不在里面。"""

import logging
import re
import time
from collections.abc import Callable
from typing import Any

from agent.clean import clean
from agent.engine import Engine, EngineError
from agent.swap import OLD, blocked, health_of


logger = logging.getLogger(__name__)
CHECK_SECONDS = 12 * 3600
# 没查到的过一会儿再试。
RETRY_SECONDS = 3600
# 更新小程序自己时，临时请来的帮手。
HELPER = "norhaven-agent-helper"
# 停掉它，App 就再也连不上了。
SERVER_IMAGE = re.compile(r"(^|/)norhaven(:|@|$)")


def memory_of(stats: dict[str, Any]) -> int | None:
    """实际用掉的内存，不算可以随时收回的缓存。"""

    memory = stats.get("memory_stats") or {}
    if memory.get("usage") is None:
        return None
    detail = memory.get("stats") or {}
    cached = next((detail[key] for key in ("inactive_file", "total_inactive_file", "cache") if key in detail), 0)
    return max(0, memory["usage"] - cached)


class Reporter:
    """读取全部容器的状态，并记住各个镜像有没有新版。"""

    def __init__(self, engine: Engine, own: str = "", clock: Callable[[], float] = time.time) -> None:
        """[own] 是小程序自己的容器编号。"""

        self.engine = engine
        self.own = own
        self.clock = clock
        self.cpu: dict[str, tuple[float, float]] = {}
        self.images: dict[str, dict[str, Any]] = {}
        self.remote: dict[str, tuple[float, str, str]] = {}

    def collect(self) -> list[dict[str, Any]]:
        """读取一遍；读取期间被删掉的跳过。"""

        found = []
        for row in self.engine.containers():
            try:
                found.append(self.engine.container(row["Id"]))
            except EngineError as exc:
                if exc.status != 404:
                    raise
        used = {one["Image"] for one in found}
        self.images = {key: value for key, value in self.images.items() if key in used}
        self.cpu = {key: value for key, value in self.cpu.items() if key in {one["Id"] for one in found}}
        # 更新时临时用的不算。
        shown = [one for one in found if not one["Name"].endswith(OLD) and one["Name"].strip("/") != HELPER]
        return [self._row(one, [other for other in found if other is not one]) for one in shown]

    def _image(self, image_id: str) -> dict[str, Any] | None:
        if image_id not in self.images:
            try:
                self.images[image_id] = self.engine.image(image_id)
            except EngineError:
                return None
        return self.images[image_id]

    def _origin(self, one: dict[str, Any]) -> dict[str, Any] | None:
        """容器用的镜像，只用来看是从哪里来的。

        新版 Docker 把标签移到新镜像后，旧镜像就没有来源了，看着像本机构建的；
        更新失败换回旧版的容器正是这样，这时来源看标签现在指着的镜像。
        """

        image = self._image(one["Image"])
        if image is None or image.get("RepoDigests"):
            return image
        try:
            tagged = self.engine.image(one["Config"]["Image"])
        except EngineError:
            return image
        return {**image, "RepoDigests": tagged.get("RepoDigests")} if tagged["Id"] != image["Id"] else image

    def _row(self, one: dict[str, Any], others: list[dict[str, Any]]) -> dict[str, Any]:
        state, config, image = one["State"], one["Config"], self._image(one["Image"])
        labels = config.get("Labels") or {}
        cpu, memory = self._usage(one["Id"]) if state.get("Running") else (None, None)
        reason = blocked(one, self._origin(one), others)
        update, note = self._update(config["Image"], image) if not reason else (None, "")
        ports = []
        for private, places in ((one.get("NetworkSettings") or {}).get("Ports") or {}).items():
            # 同一个端口在 IPv4 和 IPv6 上各有一条。
            for public in sorted({int(place["HostPort"]) for place in places or [] if str(place.get("HostPort") or "").isdigit()}):
                ports.append(f"{public} → {private.removesuffix('/tcp')}")
        return {
            "id": one["Id"][:12], "name": one["Name"].strip("/"), "image": config["Image"], "state": state.get("Status") or "",
            "exitCode": state.get("ExitCode"), "oom": bool(state.get("OOMKilled")), "error": clean(state.get("Error") or "", 200), "health": health_of(one),
            "startedAt": state.get("StartedAt") or "", "finishedAt": state.get("FinishedAt") or "", "restarts": one.get("RestartCount") or 0,
            "policy": ((one.get("HostConfig") or {}).get("RestartPolicy") or {}).get("Name") or "", "ports": ports[:20], "cpu": cpu, "memory": memory,
            "project": labels.get("com.docker.compose.project") or "", "source": str(labels.get("org.opencontainers.image.source") or "")[:200], "version": str(labels.get("org.opencontainers.image.version") or "")[:40],
            "blocked": reason, "update": update, "note": note,
            "role": "agent" if self.own and one["Id"].startswith(self.own) else "server" if SERVER_IMAGE.search(config["Image"]) else "",
        }

    def _usage(self, container_id: str) -> tuple[float | None, int | None]:
        try:
            stats = self.engine.stats(container_id)
        except EngineError:
            return None, None
        cpu = stats.get("cpu_stats") or {}
        now = (float((cpu.get("cpu_usage") or {}).get("total_usage") or 0), float(cpu.get("system_cpu_usage") or 0))
        before, self.cpu[container_id] = self.cpu.get(container_id), now
        share = None
        # 占整台机器的比例；容器重启后会从头累计，那一次不算。
        if before and now[1] > before[1] and now[0] >= before[0]:
            share = round(min(100.0, (now[0] - before[0]) / (now[1] - before[1]) * 100), 1)
        return share, memory_of(stats)

    # ---------- 新版本 ----------

    def _update(self, ref: str, image: dict[str, Any] | None) -> tuple[bool | None, str]:
        _, digest, note = self.remote.get(ref) or (0, "", "")
        if not digest or image is None:
            return None, note
        return not any(str(known).endswith(f"@{digest}") for known in image.get("RepoDigests") or []), ""

    def check(self, force: bool = False) -> None:
        """比较仓库里的镜像指纹；平时半天一次。"""

        refs = set()
        for row in self.engine.containers():
            try:
                one = self.engine.container(row["Id"])
            except EngineError:
                continue
            if not blocked(one, self._origin(one), []):
                refs.add(one["Config"]["Image"])
        self.remote = {ref: value for ref, value in self.remote.items() if ref in refs}
        for ref in sorted(refs):
            at, digest, _ = self.remote.get(ref) or (float("-inf"), "", "")
            if not force and self.clock() - at < (CHECK_SECONDS if digest else RETRY_SECONDS):
                continue
            try:
                self.remote[ref] = (self.clock(), self.engine.remote_digest(ref), "")
            except EngineError as exc:
                logger.info("没有查到新版本：image=%s error=%s", ref, exc)
                self.remote[ref] = (self.clock(), "", "仓库需要登录，查不到新版本" if exc.status in {401, 403} else "暂时查不到新版本")
