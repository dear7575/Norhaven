import re
import secrets
import time
from collections.abc import Callable
from typing import Any
from urllib.parse import quote, unquote, urlsplit
from xml.etree import ElementTree

import httpx


TIMEOUT_SECONDS = 20
# 上传和下载整份备份时多等一会儿，网盘可能很慢。
FILE_SECONDS = 120
MAX_LIST_BYTES = 4 * 1024 * 1024
MAX_FILE_BYTES = 32 * 1024 * 1024
LIST_BODY = b'<?xml version="1.0" encoding="utf-8"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/></prop></propfind>'


class WebDavError(RuntimeError):
    """访问 WebDAV 失败，消息可直接显示给用户。"""


class WebDav:
    """在 WebDAV 的一个文件夹里读写备份。"""

    def __init__(self, url: str, user: str, password: str, folder: str, client_factory: Callable[..., httpx.Client] = httpx.Client,
                 wait: Callable[[float], None] = time.sleep) -> None:
        """初始化；[url] 是 WebDAV 的根地址，[folder] 可以有几层。"""

        self.url = url.rstrip("/")
        self.user = user
        self.password = password
        self.folder = [part for part in folder.strip().split("/") if part]
        self.client_factory = client_factory
        self.wait = wait
        if any(part in {".", ".."} for part in self.folder):
            raise ValueError("文件夹名称不正确")

    def _path(self, *parts: str) -> str:
        return "/".join([self.url, *(quote(part, safe="") for part in parts)])

    def _request(self, method: str, url: str, timeout: float = TIMEOUT_SECONDS, limit: int = MAX_LIST_BYTES, **options: Any) -> httpx.Response:
        try:
            # 下载时网盘常会跳转到真正的文件地址；换了域名后 httpx 不会再带上密码。
            with (
                self.client_factory(timeout=httpx.Timeout(timeout, connect=TIMEOUT_SECONDS), follow_redirects=method == "GET", trust_env=False) as client,
                client.stream(method, url, auth=httpx.BasicAuth(self.user, self.password), **options) as stream,
            ):
                content = bytearray()
                for chunk in stream.iter_bytes():
                    content += chunk
                    if len(content) > limit:
                        raise WebDavError("WebDAV 返回的内容太大")
                return httpx.Response(stream.status_code, content=bytes(content), request=stream.request)
        except httpx.TimeoutException as exc:
            raise WebDavError("WebDAV 响应超时") from exc
        except httpx.ConnectError as exc:
            reason = "证书无效" if "CERTIFICATE" in str(exc).upper() else "请检查地址"
            raise WebDavError(f"连不上 WebDAV，{reason}") from exc
        except (httpx.HTTPError, httpx.InvalidURL) as exc:
            raise WebDavError("连不上 WebDAV，请检查地址") from exc

    @staticmethod
    def _refuse(response: httpx.Response, action: str, permission: str) -> None:
        status = response.status_code
        if status == 401:
            raise WebDavError("WebDAV 的用户名或密码不正确")
        if status == 403:
            raise WebDavError(f"没有权限{action}。用的是 OpenList 时，请给这个用户打开{permission}")
        if status == 507:
            raise WebDavError("WebDAV 的空间已满")
        if status >= 300:
            raise WebDavError(f"WebDAV {action}失败（{status}）")

    def _find(self, url: str, depth: int = 0) -> httpx.Response:
        return self._request("PROPFIND", url, headers={"depth": str(depth), "content-type": "application/xml"}, content=LIST_BODY)

    def locate(self) -> str:
        """确认地址是 WebDAV；填的是 OpenList 网页的地址时，自动补上 /dav。返回能用的地址。"""

        candidates = [self.url] + ([] if urlsplit(self.url).path.rstrip("/").endswith("/dav") else [f"{self.url}/dav"])
        refused = None
        for url in candidates:
            response = self._find(f"{url}/")
            if response.status_code == 207:
                self.url = url
                return url
            if response.status_code in {401, 403} and (refused is None or url.endswith("/dav")):
                refused = response
        if refused is not None:
            self._refuse(refused, "读取", "“WebDAV 读取”")
        raise WebDavError("这个地址不是 WebDAV，请检查地址")

    def prepare(self) -> None:
        """文件夹不存在时逐层建立。"""

        for index in range(len(self.folder)):
            url = self._path(*self.folder[:index + 1]) + "/"
            found = self._find(url)
            if found.status_code == 207:
                continue
            if found.status_code != 404:
                self._refuse(found, "读取", "“WebDAV 读取”")
            made = self._request("MKCOL", url)
            # 405 表示已经有了。
            if made.status_code != 405:
                self._refuse(made, "建立文件夹", "“WebDAV 管理”和“创建目录或上传”")

    def names(self) -> list[tuple[str, int]]:
        """列出文件夹里的文件和大小。"""

        response = self._find(self._path(*self.folder) + "/", 1)
        if response.status_code == 404:
            return []
        self._refuse(response, "读取", "“WebDAV 读取”")
        if re.search(rb"<!DOCTYPE|<!ENTITY", response.content):
            raise WebDavError("WebDAV 返回的内容无法识别")
        try:
            root = ElementTree.fromstring(response.content)
        except ElementTree.ParseError as exc:
            raise WebDavError("WebDAV 返回的内容无法识别") from exc
        found = []
        for item in root.iter("{DAV:}response"):
            href = item.findtext("{DAV:}href") or ""
            if item.find(".//{DAV:}collection") is not None or href.endswith("/"):
                continue
            size = item.findtext(".//{DAV:}getcontentlength") or "0"
            found.append((unquote(urlsplit(href).path.rsplit("/", 1)[-1]), int(size) if size.isdigit() else 0))
        return found

    def put(self, name: str, content: bytes) -> None:
        """上传一个文件。"""

        response = self._request("PUT", self._path(*self.folder, name), FILE_SECONDS, content=content, headers={"content-type": "application/octet-stream"})
        self._refuse(response, "上传", "“WebDAV 管理”和“创建目录或上传”")

    def get(self, name: str) -> bytes:
        """下载一个文件。"""

        response = self._request("GET", self._path(*self.folder, name), FILE_SECONDS, MAX_FILE_BYTES)
        if response.status_code == 404:
            raise WebDavError("这份备份已经不在 WebDAV 上了")
        self._refuse(response, "下载", "“WebDAV 读取”")
        return response.content

    def delete(self, name: str) -> None:
        """删除一个文件；已经没有时当作成功。"""

        response = self._request("DELETE", self._path(*self.folder, name))
        if response.status_code != 404:
            self._refuse(response, "删除", "“WebDAV 管理”和“删除”")

    def check(self) -> None:
        """真的上传、读回再删掉一个小文件，确认权限都够。"""

        self.locate()
        self.prepare()
        name, content = f"norhaven-test-{secrets.token_hex(4)}.txt", b"Norhaven " + secrets.token_hex(8).encode()
        self.put(name, content)
        problem: WebDavError | None = None
        # 有的网盘上传后要过一会儿才读得到。
        for delay in (0, 1, 2, 4):
            self.wait(delay)
            try:
                problem = None if self.get(name) == content else WebDavError("上传后读回来的内容不一样")
            except WebDavError as exc:
                problem = exc
            if problem is None:
                break
        self.delete(name)
        if problem:
            raise problem
