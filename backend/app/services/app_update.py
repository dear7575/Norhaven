import asyncio
import hashlib
import logging
import re
import tempfile
import threading
import time
from collections.abc import AsyncIterator, Callable
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

import httpx

from app.db.hub_repository import hub_repository
from app.services.network_settings import network_settings_service
from app.services.outside import ServiceError


logger = logging.getLogger(__name__)
REPOSITORY = "dear7575/Norhaven"
RELEASES_URL = f"https://api.github.com/repos/{REPOSITORY}/releases"
KEEP_SECONDS = 3 * 3600
# GitHub 每小时只让查 60 次，手动检查和出错后重试也要隔开。
RETRY_SECONDS = 60
MAX_APK_BYTES = 100 * 1024 * 1024
MAX_NOTES = 20
CHUNK_BYTES = 64 * 1024
WAIT_SECONDS = 0.05
NO_ROOM = "服务器存不下安装包，请检查数据目录的空间和权限"

_VERSION = re.compile(r"\d+\.\d+\.\d+")
_DIGEST = re.compile(r"sha256:([0-9a-f]{64})")
_BULLET = re.compile(r"^\s*[-*]\s+(.+)$")
# GitHub 自动生成的说明会在标题后面写上作者和链接。
_CREDIT = re.compile(r"\s+by @\S+ in https?://\S+$")


def read_notes(body: Any) -> list[str]:
    """取出更新说明里的各条内容。"""

    lines = (_BULLET.match(line) for line in str(body or "").splitlines())
    notes = (_CREDIT.sub("", match[1]).replace("**", "").replace("`", "").strip()[:200] for match in lines if match)
    return [note for note in notes if note][:MAX_NOTES]


def read_release(value: Any) -> dict[str, Any] | None:
    """整理一次发布；没有安装包或校验码的不能用来更新，返回空。"""

    if not isinstance(value, dict) or value.get("draft") or value.get("prerelease"):
        return None
    version = str(value.get("tag_name") or "").removeprefix("v")
    if not _VERSION.fullmatch(version):
        return None
    name = f"Norhaven-{version}.apk"
    for asset in value.get("assets") or []:
        digest = _DIGEST.fullmatch(str(asset.get("digest") or ""))
        size = asset.get("size")
        if asset.get("name") == name and digest and isinstance(size, int) and 0 < size <= MAX_APK_BYTES:
            return {
                "version": version, "publishedAt": value.get("published_at"), "size": size,
                "sha256": digest[1], "notes": read_notes(value.get("body")),
            }
    return None


def _default_folder() -> Path:
    """存在数据库旁边的 app 文件夹；数据库只在内存里时放到临时目录。"""

    path = hub_repository.engine.url.database
    return Path(path).parent / "app" if path and path != ":memory:" else Path(tempfile.gettempdir()) / "norhaven-app"


class AppUpdateService:
    """查询 App 发布过的版本。安装包平时由手机直接从 GitHub 下载，连不上时才由这里转发，取过的存在数据目录里。"""

    def __init__(self, transport: httpx.BaseTransport | None = None, clock: Callable[[], float] = time.monotonic, folder: Path | None = None) -> None:
        """[transport]、[clock] 和 [folder] 供测试替换。"""

        self.transport = transport
        self.clock = clock
        self._lock = threading.Lock()
        self._items: list[dict[str, Any]] | None = None
        self._asked_at = float("-inf")
        self._problem: ServiceError | None = None
        self.folder = folder or _default_folder()
        self._package_lock = threading.Lock()
        self._fetches: dict[str, PackageFetch] = {}
        self._checked: set[str] = set()

    def _client(self) -> httpx.Client:
        return httpx.Client(
            transport=self.transport, proxy=network_settings_service.get().proxy_url or None if self.transport is None else None,
            timeout=30, follow_redirects=True, headers={"user-agent": "Norhaven"},
        )

    def releases(self, fresh: bool = False) -> list[dict[str, Any]]:
        """发布过的版本，新的在前；[fresh] 表示用户点了检查更新。"""

        with self._lock:
            age = self.clock() - self._asked_at
            if age < (RETRY_SECONDS if fresh or self._problem else KEEP_SECONDS):
                if self._problem:
                    raise self._problem
                return self._items or []
            self._asked_at = self.clock()
            try:
                self._items, self._problem = self._read(), None
                self._sweep(self._items[0]["version"] if self._items else None)
            except ServiceError as exc:
                logger.warning("检查 App 新版本失败：%s", exc)
                self._problem = exc
                raise
            return self._items

    def _read(self) -> list[dict[str, Any]]:
        try:
            with self._client() as client:
                response = client.get(RELEASES_URL, params={"per_page": 20}, headers={"accept": "application/vnd.github+json"})
            if response.status_code in {403, 429}:
                raise ServiceError("GitHub 暂时不让查询，请过一会再试")
            response.raise_for_status()
            values = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            raise ServiceError("服务器连不上 GitHub，可以在“网络代理”里设置代理") from exc
        items = [item for item in map(read_release, values if isinstance(values, list) else []) if item]
        return sorted(items, key=lambda item: [int(part) for part in item["version"].split(".")], reverse=True)

    def package(self, version: str) -> tuple[dict[str, Any], "Path | PackageFetch"]:
        """取一个查到过的版本：存过的返回文件，没存过的返回正在取的内容。同一个版本同时只取一次。"""

        item = next((item for item in self.releases() if item["version"] == version), None)
        if item is None:
            raise KeyError(version)
        path = self.folder / f"Norhaven-{version}.apk"
        with self._package_lock:
            if fetch := self._fetches.get(version):
                return item, fetch
            if self._saved(path, item):
                return item, path
            try:
                self.folder.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"")
            except OSError as exc:
                raise ServiceError(NO_ROOM) from exc
            fetch = self._fetches[version] = PackageFetch(path)
            threading.Thread(target=self._fetch, args=(item, fetch), name="app-package", daemon=True).start()
            return item, fetch

    def _saved(self, path: Path, item: dict[str, Any]) -> bool:
        """文件是否完整。每次启动后第一次用时核对校验码，上次没存完的不会被当成好的。"""

        try:
            if path.stat().st_size != item["size"]:
                return False
            if path.name not in self._checked:
                with path.open("rb") as file:
                    if hashlib.file_digest(file, "sha256").hexdigest() != item["sha256"]:
                        return False
                self._checked.add(path.name)
            return True
        except OSError:
            return False

    def _fetch(self, item: dict[str, Any], fetch: "PackageFetch") -> None:
        """从 GitHub 取安装包并存下来，在单独的线程里运行。"""

        version = item["version"]
        problem: ServiceError | None = None
        try:
            self._receive(item, fetch)
        except ServiceError as exc:
            problem = exc
        except httpx.HTTPError:
            problem = ServiceError("服务器连不上 GitHub，可以在“网络代理”里设置代理")
        except OSError:
            problem = ServiceError(NO_ROOM)
        except Exception:
            logger.exception("取安装包时出错")
            problem = ServiceError("服务器没有取到安装包")
        with self._package_lock:
            if problem:
                logger.warning("没有取到 App %s 的安装包：%s", version, problem)
                self._delete(fetch.path)
            else:
                self._checked.add(fetch.path.name)
            fetch.problem, fetch.finished = problem, True
            self._fetches.pop(version, None)

    def _receive(self, item: dict[str, Any], fetch: "PackageFetch") -> None:
        version, digest = item["version"], hashlib.sha256()
        address = f"https://github.com/{REPOSITORY}/releases/download/v{version}/Norhaven-{version}.apk"
        with self._client() as client, client.stream("GET", address) as response, fetch.path.open("wb", buffering=0) as file:
            if response.status_code != 200 or urlsplit(str(response.url)).scheme != "https":
                raise ServiceError(f"GitHub 没有返回安装包（{response.status_code}）")
            for chunk in response.iter_bytes(CHUNK_BYTES):
                if fetch.done + len(chunk) > item["size"]:
                    raise ServiceError("安装包比发布页上写的大")
                file.write(chunk)
                digest.update(chunk)
                fetch.done += len(chunk)
        if fetch.done != item["size"] or digest.hexdigest() != item["sha256"]:
            raise ServiceError("安装包和发布页上的校验码不一致")

    def _sweep(self, newest: str | None) -> None:
        """有新版本后，删掉存着的旧安装包。"""

        with self._package_lock:
            for path in self.folder.glob("Norhaven-*.apk"):
                version = path.name.removeprefix("Norhaven-").removesuffix(".apk")
                if version != newest and version not in self._fetches:
                    self._delete(path)

    def _delete(self, path: Path) -> None:
        self._checked.discard(path.name)
        try:
            path.unlink(missing_ok=True)
        except OSError as exc:
            logger.warning("删不掉旧的安装包：%s", exc)


class PackageFetch:
    """正在从 GitHub 取的安装包。边取边发给手机，几台手机同时要时共用这一次；等待时不占线程。"""

    def __init__(self, path: Path) -> None:
        self.path = path
        self.done = 0
        self.finished = False
        self.problem: ServiceError | None = None

    async def started(self) -> None:
        """等到有内容可发；取不到时抛出原因。"""

        while not self.done and not self.finished:
            await asyncio.sleep(WAIT_SECONDS)
        if self.problem:
            raise self.problem

    async def read(self) -> AsyncIterator[bytes]:
        """从头读到取完为止；中途出错时停下，手机会按大小和校验码发现不完整。"""

        sent = 0
        with self.path.open("rb") as file:
            while True:
                finished = self.finished
                if sent < self.done:
                    chunk = file.read(min(CHUNK_BYTES, self.done - sent))
                    sent += len(chunk)
                    yield chunk
                elif finished:
                    return
                else:
                    await asyncio.sleep(WAIT_SECONDS)


app_update_service = AppUpdateService()
