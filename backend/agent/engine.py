"""访问这台机器上的 Docker，只包含用得到的接口。"""

import json
import re
import struct
from collections.abc import Iterator
from typing import Any
from urllib.parse import quote

import httpx

from agent.clean import clean


SOCKET = "/var/run/docker.sock"
# 按这个版本的接口编写；Docker 更旧时用它支持的最高版本。
API = (1, 47)
TIMEOUT_SECONDS = 20
PULL_SECONDS = 1800
MAX_LOG_BYTES = 2 * 1024 * 1024


class EngineError(RuntimeError):
    """Docker 没有完成操作，消息可以直接显示。"""

    def __init__(self, message: str, status: int = 0) -> None:
        """[status] 为 Docker 返回的状态码，连不上时为 0。"""

        super().__init__(clean(message, 300))
        self.status = status


def split_ref(ref: str) -> tuple[str, str]:
    """把镜像名拆成仓库和标签；仓库地址里的端口不是标签。"""

    head, _, tail = ref.rpartition(":")
    return (head, tail) if head and "/" not in tail else (ref, "latest")


def _version(value: Any) -> tuple[int, int]:
    found = re.fullmatch(r"(\d+)\.(\d+)", str(value or ""))
    return (int(found[1]), int(found[2])) if found else API


class Engine:
    """Docker 的接口。"""

    def __init__(self, socket: str = SOCKET, transport: httpx.BaseTransport | None = None) -> None:
        """[transport] 供测试替换。"""

        self.client = httpx.Client(base_url="http://docker", transport=transport or httpx.HTTPTransport(uds=socket), timeout=TIMEOUT_SECONDS)
        self.api: tuple[int, int] | None = None

    def version(self) -> tuple[int, int]:
        """两边都支持的接口版本。"""

        if self.api is None:
            found = self._send("GET", "/version").json()
            self.api = max(min(API, _version(found.get("ApiVersion"))), _version(found.get("MinAPIVersion") or "1.24"))
        return self.api

    def _send(self, method: str, path: str, timeout: float = TIMEOUT_SECONDS, **options: Any) -> httpx.Response:
        try:
            response = self.client.request(method, path, timeout=timeout, **options)
        except httpx.TimeoutException as exc:
            raise EngineError("Docker 没有及时响应") from exc
        except httpx.HTTPError as exc:
            raise EngineError("连不上 Docker") from exc
        if response.status_code >= 400:
            raise EngineError(self._reason(response), response.status_code)
        return response

    @staticmethod
    def _reason(response: httpx.Response) -> str:
        try:
            return str(response.json()["message"])
        except (ValueError, KeyError, TypeError):
            return f"Docker 返回 {response.status_code}"

    def call(self, method: str, path: str, timeout: float = TIMEOUT_SECONDS, **options: Any) -> Any:
        """调用一个接口，返回 JSON；没有内容时为空。"""

        major, minor = self.version()
        response = self._send(method, f"/v{major}.{minor}{path}", timeout, **options)
        return response.json() if response.content.strip() else None

    # ---------- 查看 ----------

    def containers(self) -> list[dict[str, Any]]:
        """全部容器，包括停了的。"""

        return self.call("GET", "/containers/json", params={"all": "true"}) or []

    def container(self, name: str) -> dict[str, Any]:
        """一个容器的详情，按编号或名称查找。"""

        return self.call("GET", f"/containers/{quote(name, safe='')}/json")

    def image(self, ref: str) -> dict[str, Any]:
        """本机的一个镜像。"""

        return self.call("GET", f"/images/{quote(ref, safe='/:@')}/json")

    def stats(self, container_id: str) -> dict[str, Any]:
        """现在的占用；处理器要用两次的差来算。"""

        return self.call("GET", f"/containers/{container_id}/stats", params={"stream": "false", "one-shot": "true"}) or {}

    def remote_digest(self, ref: str) -> str:
        """仓库里这个标签现在的指纹，不下载镜像。"""

        found = self.call("GET", f"/distribution/{quote(ref, safe='/:')}/json", 60) or {}
        return str((found.get("Descriptor") or {}).get("digest") or "")

    def logs(self, container_id: str, tty: bool, lines: int) -> list[dict[str, Any]]:
        """最近的日志，每行带时间和是不是错误输出。"""

        major, minor = self.version()
        params = {"stdout": "true", "stderr": "true", "timestamps": "true", "tail": str(lines)}
        content = bytearray()
        try:
            with self.client.stream("GET", f"/v{major}.{minor}/containers/{container_id}/logs", params=params) as response:
                if response.status_code >= 400:
                    response.read()
                    raise EngineError(self._reason(response), response.status_code)
                for chunk in response.iter_bytes():
                    content += chunk
                    if len(content) > MAX_LOG_BYTES:
                        break
        except httpx.HTTPError as exc:
            raise EngineError("没有读到日志") from exc
        return read_logs(bytes(content), tty)[-lines:]

    def events(self) -> Iterator[dict[str, Any]]:
        """容器状态有变化时给出一条，一直等下去。"""

        major, minor = self.version()
        wanted = {"type": ["container"], "event": ["start", "die", "destroy", "rename", "health_status"]}
        with self.client.stream("GET", f"/v{major}.{minor}/events", params={"filters": json.dumps(wanted)}, timeout=httpx.Timeout(TIMEOUT_SECONDS, read=None)) as response:
            if response.status_code >= 400:
                raise EngineError("没有读到 Docker 的事件", response.status_code)
            for line in response.iter_lines():
                if line.strip():
                    yield json.loads(line)

    # ---------- 操作 ----------

    def start(self, container_id: str) -> None:
        """启动；已经在运行时不算错。"""

        self.call("POST", f"/containers/{container_id}/start", 60)

    def stop(self, container_id: str, seconds: int = 30) -> None:
        """停止，给它一点时间自己收尾。"""

        self.call("POST", f"/containers/{container_id}/stop", seconds + 60, params={"t": seconds})

    def restart(self, container_id: str, seconds: int = 30) -> None:
        """重启。"""

        self.call("POST", f"/containers/{container_id}/restart", seconds + 60, params={"t": seconds})

    def rename(self, container_id: str, name: str) -> None:
        """改名。"""

        self.call("POST", f"/containers/{container_id}/rename", params={"name": name})

    def create(self, name: str, body: dict[str, Any]) -> str:
        """新建容器，返回编号；只在更新时使用。"""

        return self.call("POST", "/containers/create", 60, params={"name": name}, json=body)["Id"]

    def connect(self, network: str, container_id: str, endpoint: dict[str, Any]) -> None:
        """接入一个网络。"""

        self.call("POST", f"/networks/{quote(network, safe='')}/connect", json={"Container": container_id, "EndpointConfig": endpoint})

    def remove(self, container_id: str) -> None:
        """删除更新时换下来的容器；数据卷一律保留。"""

        self.call("DELETE", f"/containers/{container_id}", 60, params={"force": "true", "v": "false"})

    def remove_image(self, image_id: str) -> None:
        """删除换下来的镜像；还有容器在用时 Docker 会拒绝。"""

        self.call("DELETE", f"/images/{quote(image_id, safe=':')}", 60)

    def pull(self, ref: str) -> None:
        """下载镜像；失败的原因写在返回的内容里。"""

        repo, tag = split_ref(ref)
        major, minor = self.version()
        try:
            with self.client.stream("POST", f"/v{major}.{minor}/images/create", params={"fromImage": repo, "tag": tag}, timeout=httpx.Timeout(TIMEOUT_SECONDS, read=300)) as response:
                if response.status_code >= 400:
                    response.read()
                    raise EngineError(self._reason(response), response.status_code)
                for line in response.iter_lines():
                    if not line.strip():
                        continue
                    found = json.loads(line)
                    if found.get("error"):
                        raise EngineError(f"下载镜像失败：{found['error']}")
        except httpx.HTTPError as exc:
            raise EngineError("下载镜像时断开了") from exc


def read_logs(content: bytes, tty: bool) -> list[dict[str, Any]]:
    """把 Docker 返回的日志拆成行；没有终端的容器按块返回，每块前面有 8 个字节说明来源和长度。"""

    parts: list[tuple[bool, bytes]] = []
    if tty:
        parts.append((False, content))
    else:
        at = 0
        while at + 8 <= len(content):
            kind, size = struct.unpack(">BxxxL", content[at:at + 8])
            parts.append((kind == 2, content[at + 8:at + 8 + size]))
            at += 8 + size
    found = []
    for error, chunk in parts:
        for line in chunk.decode("utf-8", "replace").splitlines():
            at, _, text = line.partition(" ")
            if not re.match(r"\d{4}-\d\d-\d\dT", at):
                at, text = "", line
            if shown := clean(text).rstrip():
                found.append({"at": at, "error": error, "text": shown})
    return found
