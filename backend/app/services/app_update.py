import logging
import re
import threading
import time
from collections.abc import Callable, Iterator
from typing import Any
from urllib.parse import urlsplit

import httpx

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


class AppUpdateService:
    """查询 App 发布过的版本，并转发安装包，手机连不上 GitHub 时也能更新。"""

    def __init__(self, transport: httpx.BaseTransport | None = None, clock: Callable[[], float] = time.monotonic) -> None:
        """[transport] 和 [clock] 供测试替换。"""

        self.transport = transport
        self.clock = clock
        self._lock = threading.Lock()
        self._items: list[dict[str, Any]] | None = None
        self._asked_at = float("-inf")
        self._problem: ServiceError | None = None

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

    def download(self, version: str) -> tuple[dict[str, Any], Iterator[bytes]]:
        """打开安装包的下载，返回版本信息和内容；只能下载查到的版本。"""

        item = next((item for item in self.releases() if item["version"] == version), None)
        if item is None:
            raise KeyError(version)
        client = self._client()
        try:
            request = client.build_request("GET", f"https://github.com/{REPOSITORY}/releases/download/v{version}/Norhaven-{version}.apk")
            response = client.send(request, stream=True)
            if response.status_code != 200 or urlsplit(str(response.url)).scheme != "https":
                response.close()
                raise ServiceError(f"GitHub 没有返回安装包（{response.status_code}）")
        except httpx.HTTPError as exc:
            client.close()
            raise ServiceError("服务器连不上 GitHub，可以在“网络代理”里设置代理") from exc
        except ServiceError:
            client.close()
            raise
        return item, self._pass_on(client, response, item["size"])

    @staticmethod
    def _pass_on(client: httpx.Client, response: httpx.Response, size: int) -> Iterator[bytes]:
        """边下边转给手机；内容比说好的多时停止，手机会按校验码发现不完整。"""

        sent = 0
        try:
            for chunk in response.iter_bytes(64 * 1024):
                sent += len(chunk)
                if sent > size:
                    logger.error("安装包比发布页上写的大，已停止转发")
                    return
                yield chunk
        finally:
            response.close()
            client.close()


app_update_service = AppUpdateService()
