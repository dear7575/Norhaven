import json

import httpx

from app.services.clawemail import ClawEmailClient


PASSWORD = "claw-admin-secret"


class FakeClawEmail:
    """按 ClawEmail 的接口模拟：读取一封会标为已读，编号只增不减。"""

    def __init__(self) -> None:
        self.password = PASSWORD
        self.outdated = False
        self.broken: httpx.Response | None = None
        self.last_id = 0
        self.mails: list[dict] = []
        self.connections = [{"id": "c1", "label": "工作", "userEmail": "me@example.com", "status": "active"}]
        self.mailpit_ids: set[str] = set()
        self.requests: list[tuple[str, str, dict, dict | None]] = []

    def add(self, subject: str = "Hello", code: str | None = None, mailpit: bool = False, old: bool = False, source: str = "Example <noreply@example.com>") -> str:
        """收到一封邮件；[old] 为邮箱接入以前就有的。"""

        self.last_id += 1
        self.mails.append({"id": self.last_id, "subject": subject, "verification_code": code, "source": source, "address": "a@claw.163.com",
                           "mailbox_email": "a@claw.163.com", "read_at": None, "mailpit": mailpit, "old": old})
        return str(self.last_id)

    def client(self, base_url: str, secret: dict | None = None, save=lambda _secret: None) -> ClawEmailClient:
        return ClawEmailClient(base_url, secret, save, self.http)

    def http(self, **kwargs) -> httpx.Client:
        return httpx.Client(transport=httpx.MockTransport(self.respond), **kwargs)

    def find(self, mail_id: str) -> dict | None:
        return next((one for one in self.mails if str(one["id"]) == mail_id), None)

    def respond(self, request: httpx.Request) -> httpx.Response:
        path, query = request.url.path.removeprefix("/api/"), dict(request.url.params)
        body = json.loads(request.content) if request.content else None
        self.requests.append((request.method, path, query, body))
        if self.broken:
            return self.broken
        if request.headers.get("x-admin-password") != self.password:
            return httpx.Response(401, json={"error": "unauthorized"})
        shown = [one for one in self.mails if query.get("mailpit") != "false" or not one["mailpit"]]
        unread = [one for one in shown if not one["read_at"]]
        if path == "events":
            return httpx.Response(200, text=": connected\n\nevent: mail\ndata: {}\n\n: ping\n\n")
        if path == "mails/stats":
            return httpx.Response(200, json={"total": len(shown), "unread": len(unread)})
        if path == "mails/new":
            if self.outdated:
                return httpx.Response(422, json={"detail": [{"msg": "Input should be a valid integer"}]})
            fresh = [one for one in unread if "after" in query and one["id"] > int(query["after"]) and not one["old"]]
            pending = [int(one) for one in query.get("pending", "").split(",") if one]
            alive = {one["id"] for one in self.mails if not one["read_at"]}
            return httpx.Response(200, json={"latest": max((one["id"] for one in self.mails), default=0), "total": len(fresh), "items": fresh[-50:],
                                             "gone": [one for one in pending if one not in alive]})
        if path == "mails" and request.method == "GET":
            return httpx.Response(200, json={"items": shown[::-1], "total": len(shown)})
        if path == "mails/mark-read":
            for one in unread:
                one["read_at"] = "now"
            return httpx.Response(200, json={"success": True, "updated": len(unread)})
        if path == "connections":
            return httpx.Response(200, json={"items": self.connections})
        if path == "connections/c1/logout":
            self.connections[0]["status"] = "disconnected"
            return httpx.Response(200, json={})
        if path == "inbucket/contains":
            return httpx.Response(200, json={"same": bool(self.mailpit_ids & set(body["ids"]))})
        if path == "send":
            return httpx.Response(400, json={"error": "from mailbox is not managed"}) if body["from"] != "a@claw.163.com" else httpx.Response(200, json={"status": "sent"})
        parts = path.split("/")
        mail = self.find(parts[1]) if parts[0] == "mails" and len(parts) > 1 else None
        if not mail:
            return httpx.Response(404, json={"error": "mail not found"})
        if len(parts) == 4:
            return httpx.Response(200, content=b"%PDF", headers={"content-disposition": "attachment; filename=\"__.pdf\"; filename*=UTF-8''%E6%8A%A5%E8%A1%A8.pdf"})
        if request.method == "DELETE":
            self.mails.remove(mail)
            return httpx.Response(200, json={"success": True})
        mail["read_at"] = "now"
        return httpx.Response(200, json=mail)
