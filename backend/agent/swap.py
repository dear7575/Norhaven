"""更新一个容器：换成新镜像，用不了时换回来。"""

import logging
import time
from collections.abc import Callable
from typing import Any

from agent.engine import Engine, EngineError


logger = logging.getLogger(__name__)
# 换下来的容器先改成这个名字，成功后才删除。
OLD = ".norhaven-old"
# 连续正常这么久才算成功。
STEADY_SECONDS = 30
# 有健康检查的，最多等它这么久。
HEALTH_SECONDS = 180
MAX_HEALTH_SECONDS = 600
STEPS = ("pull", "stop", "start", "check")


class SwapFailed(RuntimeError):
    """更新没有成功；[restored] 说明旧的有没有换回来。"""

    def __init__(self, message: str, restored: bool) -> None:
        """保存原因。"""

        super().__init__(message)
        self.restored = restored


def health_of(found: dict[str, Any]) -> str:
    """健康检查的结果，没有检查时为空。"""

    return ((found.get("State") or {}).get("Health") or {}).get("Status") or ""


def blocked(found: dict[str, Any], image: dict[str, Any] | None, others: list[dict[str, Any]]) -> str:
    """不能更新的原因；可以更新时为空。[others] 为其他容器的详情。"""

    config, host = found.get("Config") or {}, found.get("HostConfig") or {}
    ref, name = str(config.get("Image") or ""), found["Name"].strip("/")
    if (config.get("Labels") or {}).get("com.docker.swarm.service.id"):
        return "由 Swarm 管理"
    if host.get("AutoRemove"):
        return "停止后会自动删除"
    if name.endswith(OLD):
        return "更新时换下来的旧容器"
    if "@sha256:" in ref or ref.startswith("sha256:") or not ref:
        return "固定在一个版本"
    if any(((other.get("HostConfig") or {}).get("NetworkMode") or "") in {f"container:{found['Id']}", f"container:{name}"} for other in others):
        return "有别的容器共用它的网络"
    if image is not None and not image.get("RepoDigests"):
        return "本机构建的镜像"
    return ""


def recipe(found: dict[str, Any], image: dict[str, Any], api: tuple[int, int]) -> tuple[dict[str, Any], dict[str, dict[str, Any]]]:
    """按原来的设置写出新容器的内容，返回要在创建后再接入的网络。

    Docker 会把镜像自带的设置并进容器里，分不出哪些是用户写的；和旧镜像相同的都去掉，由新镜像决定。
    """

    config, defaults = dict(found["Config"]), image.get("Config") or {}
    host, mode = dict(found["HostConfig"]), str((found["HostConfig"] or {}).get("NetworkMode") or "default")
    config["Env"] = [item for item in config.get("Env") or [] if item not in (defaults.get("Env") or [])]
    if config.get("Entrypoint") == defaults.get("Entrypoint"):
        config.pop("Entrypoint", None)
        # 换了入口时，命令是跟着入口写的，要保留。
        if config.get("Cmd") == defaults.get("Cmd"):
            config.pop("Cmd", None)
    for key in ("WorkingDir", "User", "Healthcheck", "StopSignal", "Shell", "OnBuild"):
        if config.get(key) == defaults.get(key):
            config.pop(key, None)
    config["Labels"] = {key: value for key, value in (config.get("Labels") or {}).items() if (defaults.get("Labels") or {}).get(key) != value}
    for key in ("Volumes", "ExposedPorts"):
        config[key] = {item: value for item, value in (config.get(key) or {}).items() if item not in (defaults.get(key) or {})}
    shared = mode.startswith("container:")
    if shared or mode == "host" or config.get("Hostname") == found["Id"][:12]:
        config.pop("Hostname", None)
    if shared:
        for key in ("Domainname", "ExposedPorts"):
            config.pop(key, None)
    mac = config.pop("MacAddress", "")
    host["ContainerIDFile"] = ""
    # 查出来的是“/数据库:/网站/别名”，新建时要写成“数据库:别名”。
    if host.get("Links"):
        host["Links"] = [f"{link.split(':')[0].strip('/')}:{link.split(':')[-1].rsplit('/', 1)[-1]}" for link in host["Links"]]
    host["Binds"] = _binds(found, host)

    networks = {}
    if not shared and mode not in {"host", "none"}:
        for name, value in ((found.get("NetworkSettings") or {}).get("Networks") or {}).items():
            endpoint = {key: value[key] for key in ("IPAMConfig", "Links", "DriverOpts", "GwPriority") if value.get(key)}
            # 旧版 Docker 会把容器自己的编号也放进别名里。
            if aliases := [alias for alias in value.get("Aliases") or [] if alias != found["Id"][:12]]:
                endpoint["Aliases"] = aliases
            networks[name] = (endpoint, value.get("NetworkID"))
    main = next((name for name, (_, network_id) in networks.items() if mode in {name, network_id}), None)
    if main is None and mode in {"default", "bridge"} and "bridge" in networks:
        main = "bridge"
    if main is None:
        main = next(iter(networks), None)
    endpoints = {name: endpoint for name, (endpoint, _) in networks.items()}
    if mac and main and api >= (1, 44):
        endpoints[main]["MacAddress"] = mac
    elif mac:
        config["MacAddress"] = mac
    first, later = endpoints, {}
    if api < (1, 44):
        first = {name: endpoint for name, endpoint in endpoints.items() if name == main}
        later = {name: endpoint for name, endpoint in endpoints.items() if name != main}
    body = {**config, "HostConfig": host}
    if first:
        body["NetworkingConfig"] = {"EndpointsConfig": first}
    return body, later


def _binds(found: dict[str, Any], host: dict[str, Any]) -> list[str]:
    """数据目录；没有起名的数据卷也要接到新容器上，否则数据会留在旧的里面。"""

    binds = list(host.get("Binds") or [])
    covered = {bind.split(":")[1] for bind in binds if ":" in bind} | {str(mount.get("Target")) for mount in host.get("Mounts") or []} | set(host.get("Tmpfs") or {})
    for mount in found.get("Mounts") or []:
        if mount.get("Type") == "volume" and mount.get("Name") and mount["Destination"] not in covered and not host.get("VolumesFrom"):
            binds.append(f"{mount['Name']}:{mount['Destination']}" + ("" if mount.get("RW", True) else ":ro"))
    return binds


class Swap:
    """一次更新。"""

    def __init__(self, engine: Engine, tell: Callable[[str, str], None] = lambda _step, _note: None,
                 clock: Callable[[], float] = time.monotonic, wait: Callable[[float], None] = time.sleep) -> None:
        """[tell] 在进入下一步时调用。"""

        self.engine = engine
        self.tell = tell
        self.clock = clock
        self.wait = wait

    def run(self, container_id: str) -> bool:
        """更新容器；镜像没有变化时返回 False。

        异常:
            SwapFailed: 新的用不了，或者中途出错。
        """

        engine = self.engine
        found = engine.container(container_id)
        ref, name, running = found["Config"]["Image"], found["Name"].strip("/"), bool(found["State"].get("Running"))
        old_image = engine.image(found["Image"])
        started = self.clock()
        self.tell("pull", "")
        try:
            engine.pull(ref)
            new_image = engine.image(ref)
        except EngineError as exc:
            raise SwapFailed(str(exc), True) from exc
        if new_image["Id"] == found["Image"]:
            return False
        body, later = recipe(found, old_image, engine.version())
        body["Image"] = ref
        self._clear(name + OLD)
        self.tell("stop", f"用了 {max(1, round(self.clock() - started))} 秒")
        new_id = ""
        try:
            if running:
                engine.stop(found["Id"])
            engine.rename(found["Id"], name + OLD)
            self.tell("start", "")
            new_id = engine.create(name, body)
            for network, endpoint in later.items():
                engine.connect(network, new_id, endpoint)
            if running:
                engine.start(new_id)
                self.tell("check", "")
                self._settle(new_id)
        except (EngineError, SwapFailed) as exc:
            logger.warning("更新没有成功，正在换回旧的：name=%s error=%s", name, exc)
            raise SwapFailed(str(exc), self._restore(found["Id"], name, new_id, running)) from exc
        self._tidy(found)
        return True

    def _settle(self, container_id: str) -> None:
        """等到连续正常一段时间。"""

        begun, steady = self.clock(), None
        limit = HEALTH_SECONDS
        while True:
            found = self.engine.container(container_id)
            state, health, now = found["State"], health_of(found), self.clock()
            if check := (found["Config"].get("Healthcheck") or {}):
                patience = ((check.get("StartPeriod") or 0) + (check.get("Interval") or 30e9) * ((check.get("Retries") or 3) + 1)) / 1e9
                limit = min(MAX_HEALTH_SECONDS, max(HEALTH_SECONDS, patience))
            if found.get("RestartCount") or state.get("Restarting"):
                raise SwapFailed("新版本一直在重启", False)
            if not state.get("Running"):
                raise SwapFailed(f"新版本启动后退出了，退出码 {state.get('ExitCode')}", False)
            if health == "unhealthy":
                raise SwapFailed("新版本没有通过健康检查", False)
            good = health in {"", "healthy"}
            steady = (steady if steady is not None else now) if good else None
            if steady is not None and now - steady >= (STEADY_SECONDS if not health else 5) and now - begun >= STEADY_SECONDS:
                return
            if now - begun > limit:
                raise SwapFailed("新版本一直没有准备好", False)
            self.wait(2)

    def _restore(self, old_id: str, name: str, new_id: str, running: bool) -> bool:
        """删掉新的，把旧的改回名字启动；每一步都尽量做完。"""

        try:
            if new_id:
                self._quiet(lambda: self.engine.remove(new_id))
            if self.engine.container(old_id)["Name"].strip("/") != name:
                self.engine.rename(old_id, name)
            if running:
                self.engine.start(old_id)
            return True
        except EngineError as exc:
            logger.error("没有换回旧的：name=%s error=%s", name, exc)
            return False

    def _clear(self, name: str) -> None:
        # 以前成功更新后没有删掉的，会占住名字。
        try:
            left = self.engine.container(name)
        except EngineError:
            return
        if not left["State"].get("Running"):
            self._quiet(lambda: self.engine.remove(left["Id"]))

    def _tidy(self, found: dict[str, Any]) -> None:
        self._quiet(lambda: self.engine.remove(found["Id"]))
        self._quiet(lambda: self.engine.remove_image(found["Image"]))

    @staticmethod
    def _quiet(action: Callable[[], None]) -> None:
        try:
            action()
        except EngineError as exc:
            logger.info("清理时跳过：%s", exc)

    def recover(self, skip: str = "") -> list[str]:
        """上次更新到一半就断电或退出的，把旧的换回来；[skip] 是正由帮手更换的自己。返回换回的名称。"""

        listed = {name.strip("/"): one for one in self.engine.containers() for name in one.get("Names") or []}
        restored = []
        for old_name, old in listed.items():
            name = old_name.removesuffix(OLD)
            if name == old_name or name == skip:
                continue
            new = listed.get(name)
            if new and new.get("State") == "running":
                # 已经在用新的了，不知道有没有观察完，继续看一会儿。
                try:
                    self._settle(new["Id"])
                    self._quiet(lambda old_id=old["Id"]: self.engine.remove(old_id))
                    continue
                except (EngineError, SwapFailed) as exc:
                    logger.warning("上次更新的新版本不正常：name=%s error=%s", name, exc)
            if self._restore(old["Id"], name, new["Id"] if new else "", True):
                restored.append(name)
        return restored
