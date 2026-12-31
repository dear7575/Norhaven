import json
from urllib.parse import unquote

import httpx

from app.services.openlist import OpenListClient


HOST = "https://files.example.com"


class FakeOpenList:
    """按 OpenList v4 的源码模拟：出错时状态码仍是 200，结果写在 code 里。"""

    def __init__(self) -> None:
        self.password = "correct-horse"
        self.otp = ""
        self.token = "openlist-static"
        self.valid: set[str] = {self.token}
        self.logins = 0
        self.down = False
        self.index = True
        self.writable = True
        self.requests: list[str] = []
        self.puts: list[dict] = []
        self.task = {"state": 1, "progress": 40.0, "error": ""}
        self.folders: dict[str, list[dict]] = {
            "/": [self.item("本地硬盘", folder=True, mount_details={"total_space": 960 * 2**30, "used_space": 412 * 2**30, "free_space": 548 * 2**30}), self.item("对象存储", folder=True)],
            "/本地硬盘": [self.item("备份", folder=True), self.item("说明.md", 3072, kind=4)],
            "/本地硬盘/备份": [self.item("录屏.mp4", 90_000_000, kind=2)],
            "/对象存储": [],
        }

    @staticmethod
    def item(name: str, size: int = 0, folder: bool = False, kind: int = 0, **more) -> dict:
        return {"name": name, "size": size, "is_dir": folder, "modified": "2026-12-30T03:00:00+08:00", "created": "2026-12-01T03:00:00+08:00", "sign": "", "thumb": "",
                "type": 1 if folder else kind, "hashinfo": "null", "hash_info": None, **more}

    def client(self, base_url: str, secret: dict | None = None, save=lambda _secret: None) -> OpenListClient:
        client = OpenListClient(base_url, secret, save, lambda **kwargs: httpx.Client(transport=httpx.MockTransport(self.respond), **kwargs))
        client.stream_factory = lambda **kwargs: httpx.AsyncClient(transport=httpx.MockTransport(self.respond), **kwargs)
        return client

    @staticmethod
    def reply(data=None, code: int = 200, message: str = "success") -> httpx.Response:
        return httpx.Response(200, json={"code": code, "message": message, "data": data})

    def expire(self) -> None:
        self.valid = {self.token}

    def respond(self, request: httpx.Request) -> httpx.Response:
        if self.down:
            raise httpx.ConnectError("refused", request=request)
        path = request.url.path
        self.requests.append(f"{request.method} {path}")
        if path.startswith("/p/"):
            content = b"0123456789"

            async def parts(data: bytes):
                yield data[:3]
                yield data[3:]

            if request.headers.get("range") == "bytes=4-":
                return httpx.Response(206, content=parts(content[4:]), headers={"content-range": "bytes 4-9/10"})
            assert "authorization" not in request.headers, "临时地址不需要登录信息"
            return httpx.Response(200, content=parts(content), headers={"content-length": "10"})
        body = json.loads(request.content) if request.content and path != "/api/fs/put" else {}
        if path == "/api/auth/login":
            self.logins += 1
            if (body["username"], body["password"]) != ("me", self.password):
                return self.reply(code=401, message="Invalid username or password")
            if self.otp and body["otp_code"] != self.otp:
                return self.reply(code=402, message="Invalid 2FA code")
            token = f"login-{self.logins}"
            self.valid.add(token)
            return self.reply({"token": token})
        if request.headers.get("authorization") not in self.valid:
            return self.reply(code=401, message="token is expired")
        return self.handle(request, path.removeprefix("/api/"), body)

    def handle(self, request: httpx.Request, path: str, body: dict) -> httpx.Response:
        if path == "me":
            return self.reply({"id": 2, "username": "me", "base_path": "/", "role": 0, "permission": 255, "otp": bool(self.otp)})
        if path == "auth/logout":
            return self.reply()
        if path == "fs/list":
            if body["refresh"] and not self.writable:
                return self.reply(code=403, message="Refresh without permission")
            if body["path"] not in self.folders:
                return self.reply(code=500, message="failed get objs: failed get dir: object not found")
            return self.reply({"content": self.folders[body["path"]] or None, "total": 1, "write": self.writable, "provider": "unknown" if body["path"] == "/" else "Local"})
        if path == "fs/search":
            if not self.index:
                return self.reply(code=404, message="search not available")
            return self.reply({"content": [{"parent": folder, "name": one["name"], "is_dir": one["is_dir"], "size": one["size"], "type": one["type"]}
                                           for folder, items in self.folders.items() for one in items if body["keywords"] in one["name"]], "total": 1})
        if path == "fs/get":
            folder, _, name = body["path"].rpartition("/")
            found = next((one for one in self.folders.get(folder or "/", []) if one["name"] == name), None)
            if not found:
                return self.reply(code=500, message="object not found")
            return self.reply({**found, "raw_url": "" if found["is_dir"] else f"{HOST}/p{request.url.copy_with(path=body['path']).raw_path.decode()}?sign=abc", "provider": "Local"})
        if path == "fs/put":
            target = unquote(request.headers["file-path"])
            folder, _, name = target.rpartition("/")
            if any(one["name"] == name for one in self.folders.get(folder, [])):
                return self.reply(code=403, message="file exists")
            self.puts.append({"path": target, "content": request.content, "task": request.headers["as-task"], "length": request.headers.get("content-length")})
            self.folders.setdefault(folder, []).append(self.item(name, len(request.content)))
            return self.reply({"task": {"id": "t-1", "state": 0, "progress": 0}} if request.headers["as-task"] == "true" else None)
        if path == "task/upload/info":
            return self.reply(self.task) if request.url.params["tid"] == "t-1" else self.reply(code=404, message="task not found")
        if not self.writable:
            return self.reply(code=403, message="permission denied")
        if path == "fs/mkdir":
            folder, _, name = body["path"].rpartition("/")
            self.folders[folder or "/"].append(self.item(name, folder=True))
            self.folders[body["path"]] = []
        elif path == "fs/rename":
            folder, _, name = body["path"].rpartition("/")
            if any(one["name"] == body["name"] for one in self.folders[folder]):
                return self.reply(code=403, message=f"file [{body['name']}] exists")
            next(one for one in self.folders[folder] if one["name"] == name)["name"] = body["name"]
        elif path in {"fs/move", "fs/copy"}:
            moved = [one for one in self.folders[body["src_dir"]] if one["name"] in body["names"]]
            self.folders[body["dst_dir"]] += [dict(one) for one in moved]
            if path == "fs/move":
                self.folders[body["src_dir"]] = [one for one in self.folders[body["src_dir"]] if one not in moved]
            if body["src_dir"].split("/")[1] != body["dst_dir"].split("/")[1]:
                return self.reply({"message": "Successfully created 1 task(s)", "tasks": [{"id": "m-1"}]})
        elif path == "fs/remove":
            self.folders[body["dir"]] = [one for one in self.folders[body["dir"]] if one["name"] not in body["names"]]
        else:
            return self.reply(code=404, message="page not found")
        return self.reply()
