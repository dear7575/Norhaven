import base64
from urllib.parse import quote, unquote

import httpx


class FakeWebDav:
    """像 OpenList 那样工作的 WebDAV：网页在根地址，WebDAV 在 /dav 下，权限分开设置。"""

    def __init__(self) -> None:
        self.folders = {"/dav"}
        self.files: dict[str, bytes] = {}
        self.denied: set[str] = set()
        self.slow_reads = 0
        self.away = False
        self.seen: list[tuple[str, str, str]] = []

    def client(self, **options) -> httpx.Client:
        return httpx.Client(transport=httpx.MockTransport(self.reply), follow_redirects=options.get("follow_redirects", False))

    def reply(self, request: httpx.Request) -> httpx.Response:
        path, method = unquote(request.url.path).rstrip("/"), request.method
        self.seen.append((method, request.url.host, request.headers.get("authorization", "")))
        if self.away:
            raise httpx.ConnectError("refused")
        if request.url.host == "files.example.net":
            return httpx.Response(200, content=self.files[path])
        if not path.startswith("/dav"):
            return httpx.Response(200 if method == "GET" else 405, text="<html>OpenList</html>")
        if request.headers.get("authorization") != "Basic " + base64.b64encode("backup:p@ss".encode()).decode():
            return httpx.Response(401)
        if method in self.denied:
            return httpx.Response(403)
        return getattr(self, method.lower())(path, request)

    def propfind(self, path: str, request: httpx.Request) -> httpx.Response:
        if path not in self.folders and path not in self.files:
            return httpx.Response(404)
        shown = [f"<D:response><D:href>{quote(path)}/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>"]
        if request.headers["depth"] == "1":
            shown += [
                f"<D:response><D:href>{quote(name)}</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>{len(content)}</D:getcontentlength></D:prop></D:propstat></D:response>"
                for name, content in self.files.items() if name.rsplit("/", 1)[0] == path
            ]
        return httpx.Response(207, text=f'<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">{"".join(shown)}</D:multistatus>')

    def mkcol(self, path: str, _request: httpx.Request) -> httpx.Response:
        if path in self.folders:
            return httpx.Response(405)
        if path.rsplit("/", 1)[0] not in self.folders:
            return httpx.Response(409)
        self.folders.add(path)
        return httpx.Response(201)

    def put(self, path: str, request: httpx.Request) -> httpx.Response:
        if path.rsplit("/", 1)[0] not in self.folders:
            return httpx.Response(409)
        self.files[path] = request.content
        return httpx.Response(201)

    def get(self, path: str, _request: httpx.Request) -> httpx.Response:
        if self.slow_reads:
            self.slow_reads -= 1
            return httpx.Response(404)
        # 网盘的文件要跳转到另一个域名下载。
        return httpx.Response(302, headers={"location": f"https://files.example.net{quote(path)}"}) if path in self.files else httpx.Response(404)

    def delete(self, path: str, _request: httpx.Request) -> httpx.Response:
        return httpx.Response(204 if self.files.pop(path, None) is not None else 404)
