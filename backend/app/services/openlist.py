import logging
import re
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any
from urllib.parse import quote, urljoin

import httpx

from app.services.outside import SLOW_SECONDS, TIMEOUT_SECONDS, CodeRequired, LoginRequired, Outside, Rule, ServiceError, issue


logger = logging.getLogger(__name__)
MAX_PATH = 2000
MAX_NAMES = 500
MAX_NAME_BYTES = 255
SEARCH_LIMIT = 100
# 比这大的文件交给 OpenList 自己在后台传到网盘，免得等太久被反向代理断开。
TASK_BYTES = 8 * 1024 * 1024
# 传文件时两次收到内容之间最多等多久。
STREAM_SECONDS = 120
# 剩余空间低于这个比例时提醒。
LOW_SPACE = 0.03
TASK_DONE, TASK_CANCELED, TASK_FAILED = 2, 4, 7
KINDS = {1: "folder", 2: "video", 3: "audio", 4: "text", 5: "image"}
# OpenList 的说明是英文，常见的换成中文。
MESSAGES = (
    ("search not available", "OpenList 还没有打开搜索，请先在它的后台建立索引"),
    ("build index is running", "OpenList 正在建立索引，请稍后再搜索"),
    ("exists", "已经有同名的文件"),
    ("without permission", "OpenList 没有给这个用户权限"),
    ("permission denied", "OpenList 没有给这个用户权限"),
    ("no permission", "OpenList 没有给这个用户权限"),
    ("too many", "尝试次数过多，请 5 分钟后再试"),
)
MISSING = re.compile(r"not found|no such file", re.IGNORECASE)


def full_path(value: Any) -> str:
    """检查并整理一个路径，总是以斜杠开头。"""

    path = value if isinstance(value, str) else ""
    parts = [part for part in path.split("/") if part]
    if not path.startswith("/") or len(path) > MAX_PATH or any(part in {".", ".."} for part in parts) or re.search(r"[\\\x00-\x1f\x7f]", path):
        # OpenList 把反斜杠也当成斜杠。
        raise ValueError("文件位置不正确")
    return "/" + "/".join(parts)


def file_name(value: Any) -> str:
    """检查一个名称，不能包含斜杠。"""

    name = value.strip() if isinstance(value, str) else ""
    if not name or name in {".", ".."} or len(name.encode()) > MAX_NAME_BYTES or re.search(r"[/\\\x00-\x1f\x7f]", name):
        raise ValueError("名称不正确，不能包含斜杠")
    return name


def split(path: str) -> tuple[str, str]:
    """拆成文件夹和名称。"""

    folder, _, name = path.rpartition("/")
    return folder or "/", name


def free_name(name: str, taken: set[str]) -> str:
    """已经有同名的就在后面加上序号，不覆盖原来的文件。"""

    known = {one.casefold() for one in taken}
    stem, dot, tail = name.rpartition(".")
    if not stem:
        stem, dot, tail = name, "", ""
    found, number = name, 2
    while found.casefold() in known:
        found = f"{stem} ({number}){dot}{tail}"
        number += 1
    return found


class OpenListClient(Outside):
    """通过 OpenList 网页使用的接口管理网盘里的文件。"""

    kind = "openlist"
    label = "OpenList"
    RULES = [
        Rule("GET", "list", query=frozenset({"path", "fresh"})),
        Rule("GET", "search", query=frozenset({"path", "keyword"})),
        Rule("GET", "link", query=frozenset({"path"})),
        Rule("GET", "uploads/{name}"),
        Rule("POST", "mkdir", "新建文件夹"),
        Rule("POST", "rename", "改名"),
        Rule("POST", "move", "移动文件"),
        Rule("POST", "copy", "复制文件"),
        Rule("POST", "remove", "删除文件", slow=True),
        # 把邮件里的附件存进来，内容不经过手机。
        Rule("POST", "save", "存附件", slow=True),
    ]
    stream_factory: Any = staticmethod(httpx.AsyncClient)

    # ---------- 登录 ----------

    def sign_in(self, form: dict[str, str]) -> None:
        """用账号密码或令牌登录。

        OpenList 的登录默认两天就过期，所以密码也加密保存，过期时自动重新登录；
        开了两步验证的没法自动登录，适合填令牌。
        """

        share = form.get("share") or ""
        if form.get("token"):
            self.secret = {"token": form["token"], "method": "token", "share": share}
            self._accept()
            return
        account, password = form.get("account") or "", form.get("password") or ""
        if not account or not password:
            raise ValueError("请填写账号和密码")
        try:
            token = self._login(account, password)
        except CodeRequired as exc:
            raise CodeRequired({"account": account, "password": password, "share": share}) from exc
        self.secret = {"token": token, "password": password, "account": account, "method": "account", "share": share}
        self._accept()

    def enter_code(self, state: dict[str, Any], code: str) -> None:
        """提交两步验证的验证码；这种登录过期后需要重新输入，不保存密码。"""

        try:
            token = self._login(state["account"], state["password"], code)
        except CodeRequired as exc:
            raise ServiceError("验证码不正确") from exc
        self.secret = {"token": token, "account": state["account"], "method": "code", "share": state.get("share") or ""}
        self._accept()

    def _login(self, account: str, password: str, code: str = "") -> str:
        reply = self._body(self.http("POST", "/api/auth/login", json={"username": account, "password": password, "otp_code": code}))
        if reply["code"] == 402:
            raise CodeRequired({})
        if reply["code"] in {400, 401}:
            raise ServiceError("账号或密码不正确")
        token = (self._result(reply) or {}).get("token")
        if not isinstance(token, str) or not token:
            raise ServiceError("这个地址返回的不是 OpenList 的内容")
        return token

    def _accept(self) -> None:
        try:
            me = self._call("GET", "me")
        except LoginRequired as exc:
            raise ServiceError("令牌不正确或已失效") from exc
        if not isinstance(me, dict) or "username" not in me:
            raise ServiceError("这个地址返回的不是 OpenList 的内容")
        self.remember({**self.secret, "account": str(me["username"]), "base": str(me.get("base_path") or "/")})

    # ---------- 请求 ----------

    def _body(self, response: httpx.Response) -> dict[str, Any]:
        """OpenList 出错时状态码仍是 200，结果写在 code 里。"""

        body = self.parse(response)
        if not isinstance(body, dict) or not isinstance(body.get("code"), int):
            raise ServiceError("这个地址返回的不是 OpenList 的内容")
        return body

    def _result(self, body: dict[str, Any]) -> Any:
        code, message = body["code"], str(body.get("message") or "")
        if code == 200:
            return body.get("data")
        if code == 401:
            raise LoginRequired("登录已失效，请重新登录")
        known = next((text for words, text in MESSAGES if words in message.lower()), None)
        if known:
            raise ServiceError(known)
        if MISSING.search(message):
            raise LookupError("没有找到，可能已被移走或删除")
        raise ServiceError("OpenList 没有给这个用户权限" if code == 403 else f"OpenList：{message or f'返回错误 {code}'}"[:300])

    def _headers(self) -> dict[str, str]:
        # 前面没有 Bearer。
        return {"authorization": self.secret.get("token") or ""}

    def _call(self, method: str, path: str, timeout: float = TIMEOUT_SECONDS, **options: Any) -> Any:
        body = self._body(self.http(method, f"/api/{path}", timeout, headers=self._headers(), **options))
        if body["code"] == 401 and self.secret.get("password"):
            self._again()
            body = self._body(self.http(method, f"/api/{path}", timeout, headers=self._headers(), **options))
        return self._result(body)

    def _again(self) -> None:
        """登录过期后自动重新登录。"""

        try:
            token = self._login(self.secret["account"], self.secret["password"])
        except (CodeRequired, ServiceError) as exc:
            if isinstance(exc, ServiceError) and "账号或密码" not in str(exc):
                raise
            # 密码改了就不再尝试，否则会被 OpenList 锁住。
            self.remember({key: value for key, value in self.secret.items() if key != "password"})
            raise LoginRequired("登录已失效，请重新登录") from exc
        self.remember({**self.secret, "token": token})

    def send(self, rule: Rule, segments: list[str], query: dict[str, str], body: Any) -> Any:
        """执行一次 App 发来的请求。"""

        if rule.path == "list":
            return self.listing(full_path(query.get("path") or "/"), query.get("fresh") == "true")
        if rule.path == "search":
            return self.search(full_path(query.get("path") or "/"), (query.get("keyword") or "").strip()[:200])
        if rule.path == "link":
            return self.link(full_path(query.get("path")))
        if rule.path == "uploads/{name}":
            return self.upload_state(segments[1])
        body = body if isinstance(body, dict) else {}
        if rule.path == "mkdir":
            return self._call("POST", "fs/mkdir", json={"path": self._inside(body.get("path"))})
        if rule.path == "rename":
            return self._call("POST", "fs/rename", json={"path": self._inside(body.get("path")), "name": file_name(body.get("name")), "overwrite": False})
        folder, names = full_path(body.get("folder")), self._names(body)
        if rule.path == "save":
            return self.save_files(folder, str(body.get("service") or ""), str(body.get("message") or ""), names)
        if rule.path == "remove":
            return self._call("POST", "fs/remove", SLOW_SECONDS, json={"dir": folder, "names": names})
        target = full_path(body.get("to"))
        if rule.path == "move" and target == folder:
            raise ValueError("已经在这个文件夹里了")
        if any(f"{target}/".startswith(f"{folder.rstrip('/')}/{name}/") for name in names):
            raise ValueError("不能放进它自己里面")
        found = self._call("POST", f"fs/{rule.path}", json={"src_dir": folder, "dst_dir": target, "names": names, "overwrite": False}) or {}
        # 跨存储时在后台进行，要过一会儿才看得到。
        return {"later": bool(found.get("tasks"))}

    @staticmethod
    def _inside(value: Any) -> str:
        path = full_path(value)
        if path == "/":
            raise ValueError("文件位置不正确")
        file_name(split(path)[1])
        return path

    @staticmethod
    def _names(body: dict[str, Any]) -> list[str]:
        names = body.get("names")
        if not isinstance(names, list) or not 0 < len(names) <= MAX_NAMES:
            raise ValueError("没有选择文件")
        return [file_name(name) for name in names]

    # ---------- 浏览 ----------

    @staticmethod
    def shown(item: dict[str, Any]) -> dict[str, Any]:
        """列表里的一项；容量只有部分存储提供。"""

        space = item.get("mount_details") or {}
        total = int(space.get("total_space") or 0)
        folder = bool(item.get("is_dir"))
        return {
            "name": str(item.get("name") or ""), "folder": folder, "size": 0 if folder else int(item.get("size") or 0), "at": item.get("modified"),
            "kind": "folder" if folder else KINDS.get(item.get("type") or 0, "file"),
            "used": int(space.get("used_space") or 0) if total > 0 else None, "total": total if total > 0 else None,
        }

    def _entries(self, path: str, fresh: bool = False) -> dict[str, Any]:
        ask = {"path": path, "page": 1, "per_page": 0, "password": ""}
        try:
            return self._call("POST", "fs/list", json={**ask, "refresh": fresh}) or {}
        except ServiceError as exc:
            if not fresh or "权限" not in str(exc):
                raise
        # 没有写入权限的用户不能让 OpenList 重新读取，只看它记着的。
        return self._call("POST", "fs/list", json={**ask, "refresh": False}) or {}

    def listing(self, path: str, fresh: bool = False) -> dict[str, Any]:
        """一个文件夹里的内容；[mounts] 表示这一层放的是各个存储。"""

        found = self._entries(path, fresh)
        return {
            "items": [self.shown(item) for item in found.get("content") or []],
            "write": bool(found.get("write") or found.get("write_content_bypass")), "mounts": path == "/" and found.get("provider") == "unknown",
        }

    def search(self, path: str, keyword: str) -> dict[str, Any]:
        """按名称搜索，要先在 OpenList 里建立索引。"""

        if not keyword:
            return {"items": []}
        found = self._call("POST", "fs/search", json={"parent": path, "keywords": keyword, "scope": 0, "page": 1, "per_page": SEARCH_LIMIT, "password": ""}) or {}
        base = (self.secret.get("base") or "/").rstrip("/")
        # 限制了根目录的用户，搜到的位置要去掉前面那一段。
        return {"items": [{**self.shown(item), "at": None, "path": str(item.get("parent") or "/").removeprefix(base) or "/"} for item in found.get("content") or []]}

    def _raw(self, path: str) -> dict[str, Any]:
        found = self._call("POST", "fs/get", json={"path": path, "password": ""}) or {}
        if found.get("is_dir") or not found.get("raw_url"):
            raise LookupError("这个文件不能下载")
        return found

    def link(self, path: str) -> dict[str, Any]:
        """临时的下载地址，手机直接去那里下载。"""

        found = self._raw(path)
        url, share = urljoin(f"{self.base_url}/", str(found["raw_url"])), self.secret.get("share") or ""
        if share and url.startswith(f"{self.base_url}/"):
            # 服务器用内网地址连接时，手机要用对外的地址。
            url = share + url.removeprefix(self.base_url)
        return {"url": url, "name": str(found.get("name") or split(path)[1]), "size": int(found.get("size") or 0)}

    # ---------- 上传和下载 ----------

    def place(self, path: str) -> str:
        """上传前确定名称，已经有同名的换一个。"""

        folder, name = split(self._inside(path))
        taken = {str(item.get("name")) for item in self._entries(folder).get("content") or []}
        return f"{folder.rstrip('/')}/{free_name(file_name(name), taken)}"

    def _upload_headers(self, path: str, size: int | None, later: bool) -> dict[str, str]:
        headers = {**self._headers(), "file-path": quote(path, safe=""), "overwrite": "false", "as-task": "true" if later else "false", "content-type": "application/octet-stream"}
        return headers if size is None else {**headers, "content-length": str(size)}

    async def upload(self, path: str, size: int | None, chunks: AsyncIterator[bytes]) -> dict[str, Any]:
        """边收边传，不在服务器上存一份；返回 [task] 时还要等 OpenList 传到网盘。"""

        try:
            async with self.stream_factory(timeout=httpx.Timeout(STREAM_SECONDS, connect=TIMEOUT_SECONDS), follow_redirects=False, trust_env=False) as client:
                response = await client.put(f"{self.base_url}/api/fs/put", headers=self._upload_headers(path, size, size is None or size > TASK_BYTES), content=chunks)
        except httpx.TimeoutException as exc:
            raise ServiceError("OpenList 响应超时，请稍后看看文件在不在") from exc
        except httpx.HTTPError as exc:
            raise ServiceError("传到 OpenList 时断开了") from exc
        if response.status_code == 413:
            raise ServiceError("文件太大，OpenList 前面的反向代理不接收")
        data = self._result(self._body(response)) or {}
        return {"name": split(path)[1], "task": (data.get("task") or {}).get("id")}

    def upload_state(self, task_id: str) -> dict[str, Any]:
        """OpenList 把文件传到网盘的进度。"""

        found = self._call("POST", "task/upload/info", params={"tid": task_id}) or {}
        state = found.get("state")
        return {
            "state": "done" if state == TASK_DONE else "failed" if state in {TASK_CANCELED, TASK_FAILED} else "running",
            "progress": min(max(float(found.get("progress") or 0), 0), 100), "error": str(found.get("error") or "")[:300],
        }

    @asynccontextmanager
    async def download(self, url: str, span: str) -> AsyncIterator[httpx.Response]:
        """手机连不上时由服务器转发；[span] 为手机要的那一段。"""

        headers = {"accept-encoding": "identity", **({"range": span} if span else {})}
        async with (
            self.stream_factory(timeout=httpx.Timeout(STREAM_SECONDS, connect=TIMEOUT_SECONDS), follow_redirects=True, trust_env=False) as client,
            client.stream("GET", url, headers=headers) as response,
        ):
            yield response

    def raw_url(self, path: str) -> tuple[str, str]:
        """服务器自己下载时用的地址，以及文件名。"""

        found = self._raw(path)
        return urljoin(f"{self.base_url}/", str(found["raw_url"])), str(found.get("name") or split(path)[1])

    def put(self, folder: str, name: str, content: bytes) -> str:
        """存一个小文件，返回最后的名称；文件夹不存在时 OpenList 会自动建立。"""

        try:
            path = self.place(f"{folder.rstrip('/')}/{name}")
        except LookupError:
            path = f"{folder.rstrip('/')}/{file_name(name)}"
        response = self.http("PUT", "/api/fs/put", SLOW_SECONDS, headers=self._upload_headers(path, len(content), False), content=content)
        self._result(self._body(response))
        return split(path)[1]

    def save_files(self, folder: str, service_id: str, message_id: str, parts: list[str]) -> dict[str, Any]:
        """把另一个模块里某封邮件的附件存进来。"""

        mail = next((other for enabled, other in self.others() if enabled and other.service_id == service_id), None)
        if not mail:
            raise LookupError("没有找到这封邮件")
        saved = []
        for part in parts:
            name, content = mail.file(message_id, part)
            saved.append(self.put(folder, safe_name(name), content))
        return {"names": saved}

    # ---------- 修改 ----------

    def guard(self, rule: Rule, segments: list[str], body: Any, hosts: set[str]) -> str:
        """返回操作对象的名称，用于操作记录。"""

        body = body if isinstance(body, dict) else {}
        names = body.get("names")
        if rule.path == "save":
            return f"{len(names) if isinstance(names, list) else 0} 个到 {body.get('folder')}"[:200]
        if isinstance(names, list) and names:
            first = str(names[0])
            return (first if len(names) == 1 else f"{first} 等 {len(names)} 个")[:200]
        return str(body.get("path") or "")[-200:]

    def overview(self) -> dict[str, Any]:
        """有几个存储；空间快满时提醒。"""

        found = self.listing("/")
        folders = [item for item in found["items"] if item["folder"]]
        issues = [
            issue(f"space:{item['name']}", f"{item['name']} 快满了", f"还剩 {(item['total'] - item['used']) / 2**30:.1f} GB", "files")
            for item in folders if item["total"] and item["total"] - item["used"] < item["total"] * LOW_SPACE
        ]
        count = len(folders)
        return {"summary": f"{count} 个{'存储' if found['mounts'] else '文件夹'}", "issues": issues, "counts": {"storages": count}}

    def leave(self) -> None:
        """退出登录；令牌是用户自己的，不动它。"""

        if self.secret.get("method") != "token":
            self._call("GET", "auth/logout")


def safe_name(name: str) -> str:
    """附件的名称可能带有路径或不能用的符号。"""

    cleaned = re.sub(r"[\x00-\x1f\x7f]", "", re.sub(r"[/\\]", "_", name)).strip().strip(".") or "附件"
    while len(cleaned.encode()) > MAX_NAME_BYTES - 10:
        stem, dot, tail = cleaned.rpartition(".")
        cleaned = f"{stem[:-1]}{dot}{tail}" if stem and len(tail) < 20 else cleaned[:-1]
    return cleaned
