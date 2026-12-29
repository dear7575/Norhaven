import logging
import re
from collections.abc import Callable
from datetime import datetime, timedelta, timezone
from typing import Any
from urllib.parse import quote, unquote

import httpx

from app.services.outside import SLOW_SECONDS, TIMEOUT_SECONDS, LoginRequired, Outside, Rule, ServiceError, issue, parse_time


logger = logging.getLogger(__name__)
MAX_FILE_BYTES = 40 * 1024 * 1024
# 附件由 ClawEmail 现去邮箱服务器读取，要多等一会儿。
FILE_SECONDS = 60
# 比较两边的 Mailpit 是不是同一个时看最近这么多封；刚收到的可能还没同步过去。
COMPARED = 50
SYNC_DELAY = timedelta(minutes=10)
MAX_PENDING = 100
# 这些接口能排除从 Mailpit 同步来的邮件。
WITHOUT_MAILPIT = {
    ("GET", "mails"), ("GET", "mails/stats"), ("GET", "mails/daily"), ("GET", "mailboxes"), ("POST", "mails/mark-read"), ("DELETE", "mails"),
}
RANGE = frozenset({"keyword", "connectionId", "mailbox"})
OUTDATED = "ClawEmail 的版本太旧，请先更新它的镜像"


class ClawEmailClient(Outside):
    """连接 ClawEmail，在 App 里收发邮件、管理邮箱和 Duck 地址。"""

    kind = "clawemail"
    label = "ClawEmail"
    RULES = [
        Rule("GET", "mails", query=RANGE | {"limit", "offset", "codes", "unread", "sync"}, slow=True),
        Rule("GET", "mails/stats"),
        Rule("GET", "mails/daily", query=frozenset({"days", "utcOffset"})),
        # 一次查多个邮箱时，地址用逗号隔开。
        Rule("GET", "mails/mailbox-summary", query=frozenset({"connectionId", "mailbox"})),
        # 读取一封邮件时会把它标为已读。
        Rule("GET", "mails/{id}"),
        Rule("POST", "mails/mark-read", query=RANGE),
        Rule("DELETE", "mails/{id}", "删除邮件", slow=True),
        Rule("DELETE", "mails", "清空邮件", query=RANGE, slow=True),
        Rule("POST", "send", "发送邮件", slow=True),
        Rule("POST", "reply", "回复邮件", slow=True),
        Rule("GET", "mailboxes", query=frozenset({"sync", "connectionId"}), slow=True),
        Rule("POST", "mailboxes", "新建邮箱", slow=True),
        Rule("DELETE", "mailboxes/{name}", "删除邮箱", slow=True),
        Rule("POST", "mailboxes/{name}/comm-settings", "修改收发规则", slow=True),
        Rule("GET", "connections"),
        Rule("POST", "connections/send-code", slow=True),
        Rule("POST", "connections/verify-code", "登录 Claw 账号", slow=True),
        Rule("POST", "connections/{name}/refresh", slow=True),
        Rule("POST", "connections/{name}/logout", "断开 Claw 账号", slow=True),
        Rule("POST", "connections/{name}/delete", "移除 Claw 账号", slow=True),
        Rule("GET", "listeners"),
        Rule("GET", "listener-settings"),
        Rule("PUT", "listener-settings", "修改收信设置"),
        Rule("GET", "system/network-settings"),
        Rule("PUT", "system/network-settings", "修改网络设置"),
        Rule("GET", "telegram/settings"),
        Rule("PUT", "telegram/settings", "修改 Telegram 设置"),
        Rule("POST", "telegram/send", slow=True),
        Rule("POST", "telegram/commands/install", "开启 Telegram 命令", slow=True),
        Rule("DELETE", "telegram/commands", "关闭 Telegram 命令", slow=True),
        Rule("GET", "duck/accounts"),
        Rule("POST", "duck/accounts", "添加 Duck 账号"),
        Rule("PATCH", "duck/accounts/{name}", "更换 Duck Token"),
        Rule("DELETE", "duck/accounts/{name}", "移除 Duck 账号"),
        Rule("GET", "duck/addresses", query=frozenset({"accountId", "keyword", "limit", "offset"})),
        Rule("POST", "duck/accounts/{name}/addresses", "生成 Duck 地址", slow=True),
        Rule("PATCH", "duck/addresses/{id}", "修改 Duck 地址"),
        Rule("DELETE", "duck/addresses/{id}", "删除 Duck 地址"),
        Rule("GET", "duck/addresses/{id}/openai-password"),
        Rule("PATCH", "duck/addresses/{id}/openai-password", "修改 Duck 地址"),
    ]

    # ---------- 登录 ----------

    def sign_in(self, form: dict[str, str]) -> None:
        """验证地址和管理密码。"""

        password = form.get("password") or ""
        same = self.previous.get("base_url") == self.base_url
        if not password and same:
            password = self.previous.get("password") or ""
        if not password:
            raise ServiceError("请填写 ClawEmail 的管理密码")
        self.secret = {"password": password, "share": form.get("share") or "", "apart": bool(same and self.previous.get("apart"))}
        try:
            stats = self._call("GET", "mails/stats")
            if not isinstance(stats, dict) or not {"total", "unread"} <= stats.keys():
                raise ServiceError("这个地址返回的不是 ClawEmail 的内容")
            self.news(None, [])
        except LoginRequired as exc:
            raise ServiceError("管理密码不正确") from exc
        except LookupError as exc:
            raise ServiceError("这个地址没有找到 ClawEmail，请检查地址") from exc

    # ---------- 请求 ----------

    def headers(self) -> dict[str, str]:
        """每次请求都要带上的管理密码。"""

        return {"x-admin-password": self.secret.get("password") or ""}

    def _request(self, method: str, path: str, **options: Any) -> httpx.Response:
        try:
            response = self.http(method, f"/api/{path}", headers=self.headers(), **options)
        except UnicodeEncodeError as exc:
            # 请求头里只能写英文、数字和符号，别的字符一定不是正确的密码。
            raise LoginRequired("管理密码不正确，请重新填写") from exc
        if response.status_code == 401:
            raise LoginRequired("管理密码已更换，请重新填写")
        if response.status_code < 400:
            return response
        try:
            found = response.json()
            message = str(found.get("error") or "") if isinstance(found, dict) else ""
        except ValueError:
            message = ""
        if response.status_code == 404:
            raise LookupError(message if _is_chinese(message) else "没有找到，可能已经被删除")
        if response.status_code in {400, 422}:
            raise ValueError(message if _is_chinese(message) else "填写的内容不正确")
        raise ServiceError(message if _is_chinese(message) else f"ClawEmail 没有完成这个操作（{response.status_code}）")

    def _call(self, method: str, path: str, timeout: float = TIMEOUT_SECONDS, **options: Any) -> Any:
        return self.parse(self._request(method, path, timeout=timeout, **options))

    def send(self, rule: Rule, segments: list[str], query: dict[str, str], body: Any) -> Any:
        """执行一次 App 发来的请求。"""

        params: dict[str, Any] = dict(query)
        if rule.path == "mails/mailbox-summary":
            params["mailbox"] = [one for one in (query.get("mailbox") or "").split(",") if one]
        if self.secret.get("apart") and (rule.method, rule.path) in WITHOUT_MAILPIT:
            params["mailpit"] = "false"
        options = {"json": body} if body is not None else {}
        return self._call(rule.method, self.join(segments), SLOW_SECONDS if rule.slow else TIMEOUT_SECONDS, params=params or None, **options)

    def file(self, message_id: str, part: str) -> tuple[str, bytes]:
        """下载一个附件，返回名称和内容。"""

        if not (message_id.isascii() and message_id.isdigit()) or part in {"", ".", ".."}:
            raise ValueError("附件编号不正确")
        response = self._request("GET", f"mails/{message_id}/attachments/{quote(part, safe='')}", timeout=FILE_SECONDS, limit=MAX_FILE_BYTES)
        name = re.search(r"filename\*=UTF-8''([^;]+)", response.headers.get("content-disposition") or "")
        return unquote(name.group(1)) if name else "附件", response.content

    # ---------- 修改 ----------

    def guard(self, rule: Rule, segments: list[str], body: Any, hosts: set[str]) -> str:
        """返回操作对象的名称，用于操作记录；不包含邮件内容、密码和 Token。"""

        body = body if isinstance(body, dict) else {}
        if rule.path == "send":
            to = body.get("to")
            return "、".join(str(one) for one in to) if isinstance(to, list) else str(to or "")
        if rule.path == "reply":
            return f"邮件 {body.get('mailId')}"
        if rule.path == "mails/{id}":
            return f"邮件 {segments[1]}"
        return str(body.get("suffix") or body.get("email") or body.get("label") or "")

    def touched(self, rule: Rule, segments: list[str], query: dict[str, str], body: Any, result: Any) -> tuple[bool, list[str] | None]:
        """读过或删除了哪些邮件；按条件批量操作时不知道是哪些，由收信监听去核对。"""

        if rule.path == "mails/{id}":
            return True, [segments[1]]
        if rule.path == "mails/mark-read" or (rule.path == "mails" and rule.method == "DELETE"):
            everything = not self.secret.get("apart") and not any(query.values()) and not (isinstance(result, dict) and result.get("failed"))
            return True, None if everything else []
        return False, None

    def expected(self, rule: Rule, segments: list[str]) -> list[str]:
        """自己断开的账号不提醒。"""

        return [f"claw:{segments[1]}"] if rule.path == "connections/{name}/logout" else []

    # ---------- 概况和新邮件 ----------

    def overview(self) -> dict[str, Any]:
        """未读和总数；Claw 账号断开时提醒，否则收不到新邮件也不知道。"""

        params = {"mailpit": "false"} if self.secret.get("apart") else None
        stats = self._call("GET", "mails/stats", params=params)
        total, unread = int(stats.get("total") or 0), int(stats.get("unread") or 0)
        issues = []
        for one in self._call("GET", "connections").get("items") or []:
            if one.get("status") == "disconnected":
                name = one.get("label") or one.get("userEmail") or one.get("user_email") or "Claw"
                issues.append(issue(f"claw:{one.get('id')}", "Claw 连接已断开", f"{name} 收不到新邮件，请重新登录", "accounts", bad=True))
        return {"summary": f"{unread} 封未读" if unread else "没有未读" if total else "还没有邮件", "issues": issues, "counts": {"unread": unread, "total": total}}

    def news(self, after: int | None, pending: list[str]) -> dict[str, Any]:
        """编号在 [after] 之后的新邮件，以及 [pending] 里已经读过或删除的。

        [after] 为空时只返回现在最大的编号。邮箱接入以前就有的旧邮件不算新邮件。
        """

        params: dict[str, Any] = {"pending": ",".join(pending[:MAX_PENDING])} if pending else {}
        if after is not None:
            params["after"] = after
        if self.secret.get("apart"):
            params["mailpit"] = "false"
        try:
            found = self._call("GET", "mails/new", params=params or None)
        except (ValueError, LookupError) as exc:
            # 旧版本会把 new 当成邮件编号。
            raise ServiceError(OUTDATED) from exc
        if not isinstance(found, dict) or not isinstance(found.get("latest"), int):
            raise ServiceError(OUTDATED)
        return found

    def settle(self, others: Callable[[], list[tuple[bool, Outside]]]) -> None:
        """单独添加了 Mailpit，而 ClawEmail 也在同步它时，那些邮件只在 Mailpit 里显示和提醒。"""

        before, apart = bool(self.secret.get("apart")), False
        for enabled, other in others():
            if other.kind != "mailpit":
                continue
            if not enabled:
                # 停用的不去连接，保持原来的结果。
                apart = apart or before
                continue
            try:
                rows = other.recent(COMPARED)
            except (ServiceError, LookupError) as exc:
                logger.info("暂时没有比较两边的 Mailpit：%s", exc)
                apart = apart or before
                continue
            found = self._call("POST", "inbucket/contains", json={"baseUrl": other.base_url, "ids": [str(row.get("ID")) for row in rows]})
            limit = datetime.now(timezone.utc) - SYNC_DELAY
            # 没有更早的邮件时无法判断，保持原来的结果。
            known = any((at := parse_time(row.get("Created"))) and at < limit for row in rows)
            apart = apart or bool(found.get("same")) or (before and not known)
        if apart != before:
            self.remember({**self.secret, "apart": apart})


def _is_chinese(message: str) -> bool:
    """ClawEmail 的部分错误只有英文，这种换成能看懂的说明。"""

    return bool(re.search(r"[\u4e00-\u9fff]", message))
