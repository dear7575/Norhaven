import ipaddress
import json
import logging
import secrets
import threading
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from typing import Any
from urllib.parse import parse_qs, urlsplit

from app.core.credentials import encryption_enabled
from app.db.hub_repository import HubRepository, hub_repository, service_source_id
from app.services.alerts import AlertService
from app.services.bot_menu import BotMenus, bot_menus
from app.services.clawemail import ClawEmailClient
from app.services.komari import KomariClient
from app.services.komari_admin import KomariAdmin
from app.services.mailpit import MailpitClient
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.npm import NpmClient
from app.services.openlist import OpenListClient
from app.services.outside import CodeRequired, Jobs, LoginRequired, Outside, Rule, ServiceError
from app.services.renewlet import RenewletClient
from app.services.substore import SubStoreClient


logger = logging.getLogger(__name__)
CACHE_SECONDS = 3
# 站点、证书这类内容变化不快，不用每次打开都重新读取。
STATUS_SECONDS = 60
# 没有地址和账号，直接添加的模块。
PLAIN = {"sites", "docker"}
# 输入两步验证码的时限和次数。
TICKET_SECONDS = 300
TICKET_TRIES = 5
CLIENTS: dict[str, type[Outside]] = {client.kind: client for client in (ClawEmailClient, NpmClient, SubStoreClient, RenewletClient, MailpitClient, KomariAdmin, OpenListClient)}


def normalize_url(value: str) -> str:
    """整理服务地址，没写协议时使用 https。"""

    raw = value.strip()
    if raw and "://" not in raw:
        raw = f"https://{raw}"
    try:
        target = urlsplit(raw)
        valid = target.scheme in {"http", "https"} and bool(target.hostname) and not target.query and not target.fragment
        # 读取端口时才会检查它是否有效。
        _ = target.port
    except ValueError:
        valid = False
    if not valid or any(char.isspace() for char in raw):
        raise ValueError("地址格式不正确")
    if target.username or target.password:
        raise ValueError("地址里不要包含账号密码")
    return raw.rstrip("/")


def account_of(service: dict[str, Any]) -> dict[str, Any] | None:
    """用账号接入时返回登录信息；Komari 只查看时保存的是 API Key，返回 None。"""

    secret = service["secret"] or ""
    if service["kind"] != "komari":
        return json.loads(secret or "{}")
    if not secret.startswith("{"):
        return None
    try:
        found = json.loads(secret)
    except ValueError:
        return None
    return found if isinstance(found, dict) else None


def linked_address(value: str) -> str:
    """Sub-Store 的一键配置链接把后台地址写在 api 参数里，粘贴这种链接时取出来。"""

    try:
        return (parse_qs(urlsplit(value.strip()).query).get("api") or [value])[0]
    except ValueError:
        return value


def is_internal(address: str) -> bool:
    """判断没写协议的地址是不是在内网；内网一般没有证书，用 http 连接。"""

    try:
        host = urlsplit(f"//{address.strip()}").hostname or ""
    except ValueError:
        return False
    try:
        found = ipaddress.ip_address(host)
    except ValueError:
        return "." not in host or host.endswith((".internal", ".local", ".lan"))
    # 100.64.0.0/10 是 Tailscale 等组网软件使用的地址。
    return found.is_private or found in ipaddress.ip_network("100.64.0.0/10")


class HubService:
    """管理接入的服务并读取它们的状态。"""

    def __init__(
        self,
        repository: HubRepository = hub_repository,
        client: Callable[[str, str], KomariClient] = KomariClient,
        clock: Callable[[], float] = time.monotonic,
        kinds: dict[str, type[Outside]] | None = None,
        notices: NoticeService = notice_service,
    ) -> None:
        """初始化服务管理；[kinds] 为用账号接入的服务。"""

        self.notices = notices

        self.repository = repository
        self.client = client
        self.clock = clock
        self.kinds = CLIENTS if kinds is None else kinds
        self.cache: dict[str, tuple[float, list[dict[str, Any]]]] = {}
        self.trend_cache: dict[str, tuple[float, dict[str, Any]]] = {}
        self.statuses: dict[str, tuple[float, dict[str, Any]]] = {}
        self.tickets: dict[str, dict[str, Any]] = {}
        self.jobs = Jobs()
        self.alerts = AlertService(repository, notices)

    def _client(self, service: dict[str, Any]) -> KomariClient:
        return self.client(service["base_url"], service["secret"])

    def test(self, base_url: str, secret: str) -> int:
        """验证地址和密钥，返回读到的节点数。"""

        return self.client(normalize_url(base_url), secret.strip()).check()

    def save(self, service_id: str | None, name: str, base_url: str, secret: str | None) -> dict[str, Any]:
        """验证后保存；修改时密钥为 None 表示保留原来的。

        异常:
            LookupError: 要修改的服务不存在。
            ValueError: 地址格式不正确。
            ServiceError: 连接失败。
        """

        current = self.repository.service(service_id) if service_id else None
        if service_id and not current:
            raise LookupError("这个服务已被删除")
        if current and current["kind"] != "komari":
            return self._rename(current, name, base_url, secret)
        url = normalize_url(base_url)
        signed = current and account_of(current)
        if signed and secret is None:
            return self._rename(current, name, base_url, None)
        if secret is None:
            # 换了地址时不能把旧密钥发给新地址。
            if current and current["secret"] and current["base_url"] != url:
                raise ValueError("更换地址后需要重新填写 API Key")
            secret = current["secret"] if current else ""
        self.test(url, secret)
        if service_id:
            self.repository.update_service(service_id, name.strip(), url, secret.strip())
            self._drop(service_id)
            if signed:
                # 改成只查看后退出原来的登录。
                self._leave_later(current)
        else:
            service_id = self.repository.add_service("komari", name.strip(), url, secret.strip())
        logger.info("服务已保存：id=%s hasSecret=%s", service_id, bool(secret))
        return self.public(self.repository.service(service_id) or {})

    def _rename(self, current: dict[str, Any], name: str, base_url: str, secret: str | None) -> dict[str, Any]:
        # 用账号接入的服务换地址或账号时要重新登录，这里只改名称。
        if current["base_url"] and (secret or normalize_url(base_url) != current["base_url"]):
            raise ValueError("更换地址或账号需要重新登录")
        self.repository.update_service(current["id"], name.strip(), current["base_url"], current["secret"])
        return self.public(self.repository.service(current["id"]) or {})

    @staticmethod
    def public(service: dict[str, Any]) -> dict[str, Any]:
        """返回给客户端的内容，不包含密钥。"""

        shown = {
            "id": service["id"], "kind": service["kind"], "name": service["name"],
            "baseUrl": service["base_url"], "hasSecret": bool(service["secret"]), "enabled": bool(service["enabled"]),
        }
        secret = account_of(service)
        if secret is None:
            return {**shown, "method": "key" if service["secret"] else "guest"}
        shown |= {"account": secret.get("account") or "", "method": secret.get("method") or ""}
        # 分享链接用对外的域名，没有填写时就是服务自己的地址。
        return {**shown, "shareUrl": secret.get("share") or service["base_url"]} if service["kind"] in {"clawemail", "substore", "renewlet", "openlist"} else shown

    # ---------- 用账号接入的服务 ----------

    def login(self, service_id: str | None, kind: str, name: str, base_url: str, form: dict[str, str]) -> dict[str, Any]:
        """登录并保存服务，返回 {"service"}；需要验证码时返回 {"ticket"}。

        异常:
            LookupError: 要修改的服务不存在。
            ValueError: 填写的内容不正确，或服务器没有开启凭据加密。
            ServiceError: 连接或登录失败。
        """

        if kind in PLAIN:
            return {"service": self._add_plain(service_id, kind, name)}
        if not encryption_enabled():
            raise ValueError("请先在服务器上设置 CREDENTIAL_ENCRYPTION_KEY，再用账号接入服务")
        current = self.repository.service(service_id) if service_id else None
        if service_id and (not current or current["kind"] != kind):
            raise LookupError("这个服务已被删除")
        if not current and kind == ClawEmailClient.kind and any(one["kind"] == kind for one in self.repository.services()):
            raise ValueError("已经添加过邮件了，要换一个请在它的设置里修改")
        form = {**form, "share": normalize_url(form["share"]) if form.get("share") else ""}
        base_url = linked_address(base_url)
        if base_url and "://" not in base_url and (kind == MailpitClient.kind or (kind in {ClawEmailClient.kind, OpenListClient.kind} and is_internal(base_url))):
            # Mailpit 一般在内网，没有证书。
            base_url = f"http://{base_url}"
        client = self.kinds[kind](normalize_url(base_url))
        if current:
            client.previous = {**(account_of(current) or {}), "base_url": current["base_url"]}
        target = {"id": service_id, "kind": kind, "name": name.strip(), "client": client}
        try:
            client.sign_in({key: value.strip() if key != "password" else value for key, value in form.items()})
        except CodeRequired as exc:
            now = self.clock()
            self.tickets = {key: item for key, item in self.tickets.items() if item["until"] > now}
            ticket = secrets.token_urlsafe(24)
            self.tickets[ticket] = {**target, "state": exc.state, "until": now + TICKET_SECONDS, "tries": 0}
            return {"ticket": ticket, "seconds": TICKET_SECONDS, "recovery": exc.recovery}
        except LoginRequired as exc:
            raise ServiceError("登录没有成功，请检查填写的内容") from exc
        return {"service": self._store(target)}

    def _add_plain(self, service_id: str | None, kind: str, name: str) -> dict[str, Any]:
        """添加不需要地址和账号的模块，只能有一个。"""

        if service_id:
            raise LookupError("这个模块不需要登录")
        if any(one["kind"] == kind for one in self.repository.services()):
            raise ValueError("已经添加过了")
        service_id = self.repository.add_service(kind, name.strip(), "", "")
        return self.public(self.repository.service(service_id) or {})

    def enter_code(self, ticket: str, code: str) -> dict[str, Any]:
        """提交两步验证码完成登录。"""

        item = self.tickets.get(ticket)
        if not item or item["until"] <= self.clock() or item["tries"] >= TICKET_TRIES:
            self.tickets.pop(ticket, None)
            raise LookupError("验证已过期，请返回重新登录")
        item["tries"] += 1
        item["client"].enter_code(item["state"], code.strip())
        self.tickets.pop(ticket, None)
        return {"service": self._store(item)}

    def _store(self, target: dict[str, Any]) -> dict[str, Any]:
        client, service_id = target["client"], target["id"]
        secret = json.dumps(client.secret, ensure_ascii=False)
        if service_id:
            if not self.repository.service(service_id):
                raise LookupError("这个服务已被删除")
            self.repository.update_service(service_id, target["name"], client.base_url, secret)
        else:
            service_id = self.repository.add_service(target["kind"], target["name"], client.base_url, secret)
        self._forget(service_id, target["kind"])
        self._drop(service_id)
        logger.info("服务已登录：id=%s kind=%s", service_id, target["kind"])
        return self.public(self.repository.service(service_id) or {})

    def outside(self, service: dict[str, Any]) -> Outside:
        """建立带登录信息的客户端，登录信息更新时自动保存。"""

        client = self.kinds[service["kind"]](
            service["base_url"], account_of(service) or {},
            lambda secret: self.repository.update_secret(service["id"], json.dumps(secret, ensure_ascii=False)),
        )
        client.service_id = service["id"]
        client.others = lambda: self._others(service["id"])
        return client

    def status(self, service: dict[str, Any], fresh: bool = False) -> dict[str, Any]:
        """读取用账号接入的服务的概况；一分钟内重复读取时使用刚才的结果。"""

        cached = self.statuses.get(service["id"])
        if not fresh and cached and self.clock() - cached[0] < STATUS_SECONDS:
            return cached[1]
        found: dict[str, Any] = {"state": "ok", "error": None, "summary": "", "issues": [], "counts": {}}
        try:
            client = self.outside(service)
            client.settle(lambda: self._others(service["id"]))
            found |= client.overview()
        except LoginRequired as exc:
            found |= {"state": "login", "error": str(exc)}
        except (ServiceError, LookupError) as exc:
            found |= {"state": "down", "error": str(exc)}
        except Exception as exc:
            # 服务升级后返回的内容可能变化，不能影响其他服务。
            logger.exception("读取服务概况出错：service=%s error=%s", service["id"], exc)
            found |= {"state": "down", "error": "返回的内容无法识别，可能是服务升级后有变化"}
        self.statuses[service["id"]] = (self.clock(), found)
        return found

    def _others(self, service_id: str) -> list[tuple[bool, Outside]]:
        return [
            (bool(other["enabled"]), self.outside(other)) for other in self.repository.services()
            if other["id"] != service_id and other["kind"] in self.kinds and account_of(other) is not None
        ]

    def send(self, service_id: str, method: str, segments: list[str], query: dict[str, str], body: Any, hosts: set[str], automatic: bool = False) -> dict[str, Any]:
        """执行 App 发来的操作，修改操作留下记录；[automatic] 表示是自动处理的规则做的，记录里会写明。"""

        service = self.repository.service(service_id)
        if not service or service["kind"] not in self.kinds:
            raise LookupError("这个服务已被删除")
        if account_of(service) is None:
            raise ValueError("现在是只查看，登录后才能管理")
        client = self.outside(service)
        rule = client.rule(method, segments)
        params = {key: value for key, value in query.items() if key in rule.query}
        label = f"{rule.label}（自动）" if automatic else rule.label

        def work() -> Any:
            try:
                return run()
            except LoginRequired:
                # 概况里也要马上显示需要重新登录。
                self.statuses.pop(service_id, None)
                raise

        def run() -> Any:
            if not rule.label:
                return self._after_mail(service, client, rule, segments, params, body, client.send(rule, segments, params, body))
            target = ""
            try:
                target = client.guard(rule, segments, body, hosts)
                result = client.send(rule, segments, params, body)
            except Exception as exc:
                self.repository.add_action(service_id, label, target, str(exc) or type(exc).__name__)
                raise
            finally:
                self.statuses.pop(service_id, None)
                self._drop(service_id)
            self.repository.add_action(service_id, label, target)
            for key in client.expected(rule, segments):
                self.repository.add_alert(service_id, key)
            return self._after_mail(service, client, rule, segments, params, body, result)

        return self.jobs.run(work) if rule.slow else {"data": work()}

    def _after_mail(self, service: dict[str, Any], client: Outside, rule: Rule, segments: list[str], query: dict[str, str], body: Any, result: Any) -> Any:
        """读过或删除了邮件：未读数要重新读取，手机上的提醒也收起。"""

        changed, ids = client.touched(rule, segments, query, body, result)
        if changed:
            self.statuses.pop(service["id"], None)
            self.notices.read_mails(service_source_id(service["id"]), ids)
        return result

    def file(self, service_id: str, message_id: str, part: str) -> tuple[str, bytes]:
        """下载邮件里的附件。"""

        service = self.repository.service(service_id)
        if not service or service["kind"] not in self.kinds or account_of(service) is None:
            raise LookupError("这个服务已被删除")
        return self.outside(service).file(message_id, part)

    def drive(self, service_id: str) -> OpenListClient:
        """网盘，用来直接传文件。"""

        service = self.repository.service(service_id)
        if not service or service["kind"] != OpenListClient.kind:
            raise LookupError("这个服务已被删除")
        return self.outside(service)

    def _forget(self, service_id: str, kind: str) -> None:
        """下次重新读取概况；Mailpit 有变动时，别的服务也要重新比较有没有重复的邮件。"""

        if kind == "mailpit":
            self.statuses.clear()
        else:
            self.statuses.pop(service_id, None)

    def enable(self, service_id: str, enabled: bool) -> dict[str, Any]:
        """启用或停用服务；停用后不再连接它，登录信息保留。"""

        service = self.repository.service(service_id)
        if not service:
            raise LookupError("这个服务已被删除")
        self.repository.enable_service(service_id, enabled)
        self._drop(service_id)
        self._forget(service_id, service["kind"])
        logger.info("服务已%s：id=%s", "启用" if enabled else "停用", service_id)
        return self.public(self.repository.service(service_id) or {})

    def delete(self, service_id: str) -> None:
        """移除服务。"""

        service = self.repository.service(service_id)
        self.repository.delete_service(service_id)
        self._drop(service_id)
        self._forget(service_id, service["kind"] if service else "")
        if service and service["kind"] in self.kinds and account_of(service) is not None:
            self._leave_later(service)

    def _leave_later(self, service: dict[str, Any]) -> None:
        # 服务可能已经连不上，不让用户等。
        threading.Thread(target=self._leave, args=(self.outside(service),), name="service-leave", daemon=True).start()

    @staticmethod
    def _leave(client: Outside) -> None:
        try:
            client.leave()
        except Exception as exc:
            logger.info("移除服务时没有退出登录：kind=%s error=%s", client.kind, exc)

    def nodes(self, service: dict[str, Any], fresh: bool = False) -> list[dict[str, Any]]:
        """读取节点；几秒内重复读取时使用刚才的结果。"""

        cached = self.cache.get(service["id"])
        if not fresh and cached and self.clock() - cached[0] < CACHE_SECONDS:
            return cached[1]
        nodes = self._read(service, lambda client: client.nodes())
        self.cache[service["id"]] = (self.clock(), nodes)
        return nodes

    def _drop(self, service_id: str) -> None:
        self.cache.pop(service_id, None)
        self.trend_cache.pop(service_id, None)

    def _read(self, service: dict[str, Any], action: Callable[[KomariClient], Any]) -> Any:
        return action(self._client(service)) if account_of(service) is None else self.outside(service).read(action)

    def watch(self, service: dict[str, Any], fresh: bool = False) -> dict[str, Any]:
        """读取 Komari 的节点；登录失效时仍按访客身份读取能看到的节点。"""

        try:
            return {"state": "ok", "error": None, "nodes": self.nodes(service, fresh)}
        except LoginRequired as exc:
            found = {"state": "login", "error": str(exc), "nodes": []}
        except ServiceError as exc:
            return {"state": "down", "error": str(exc), "nodes": []}
        try:
            found["nodes"] = self.outside(service).guest().nodes()
        except ServiceError as exc:
            logger.info("登录失效后没有读到节点：service=%s error=%s", service["id"], exc)
        return found

    def overview(self, fresh: bool = False) -> list[dict[str, Any]]:
        """同时读取全部服务，单个服务出错不影响其他服务；[fresh] 表示用户主动刷新。"""

        services = self.repository.services()
        if not services:
            return []

        def read(service: dict[str, Any]) -> dict[str, Any]:
            if not service["enabled"]:
                return {**self.public(service), "nodes": [], "state": "ok", "error": None, "summary": "", "issues": [], "counts": {}}
            if service["kind"] == "komari":
                return {**self.public(service), **self.watch(service)}
            return {**self.public(service), "nodes": [], **self.status(service, fresh)}

        with ThreadPoolExecutor(max_workers=min(8, len(services))) as executor:
            return list(executor.map(read, services))

    def history(self, service_id: str, node_id: str, hours: int) -> dict[str, Any]:
        """读取单个节点的历史数据。"""

        return self._look(self._komari(service_id), lambda client: client.history(node_id, hours))

    def trends(self, service_id: str) -> dict[str, Any]:
        """读取全部节点最近一小时的走势；一分钟内重复读取时使用刚才的结果。"""

        service = self._komari(service_id)
        cached = self.trend_cache.get(service_id)
        if cached and self.clock() - cached[0] < STATUS_SECONDS:
            return cached[1]
        found = self._look(service, lambda client: client.trends())
        self.trend_cache[service_id] = (self.clock(), found)
        return found

    def _komari(self, service_id: str) -> dict[str, Any]:
        service = self.repository.service(service_id)
        if not service or service["kind"] != "komari":
            raise LookupError("这个服务已被删除")
        return service

    def _look(self, service: dict[str, Any], action: Callable[[KomariClient], Any]) -> Any:
        """登录失效时按访客身份读取。"""

        try:
            return self._read(service, action)
        except LoginRequired:
            return action(self.outside(service).guest())


class HubMonitor:
    """定时检查接入的服务，节点掉线、证书到期等情况发出通知。"""

    INTERVAL_SECONDS = 60
    # 连续几次异常才算数，避免网络抖动误报。
    SERVICE_MISSES = 3
    # 同时出现的事项超过这个数时合并成一条。
    MERGE_ABOVE = 3
    # 用账号接入的服务隔几分钟检查一次。
    STATUS_INTERVAL = 300
    # 带菜单的脚本连续几次检查都没有连上时提醒。
    MENU_MISSES = 3

    def __init__(
        self,
        hub: HubService,
        notices: NoticeService = notice_service,
        clock: Callable[[], float] = time.monotonic,
        menus: BotMenus = bot_menus,
        alerts: AlertService | None = None,
    ) -> None:
        """初始化检查任务。"""

        self.alerts = alerts or AlertService(hub.repository, notices)
        # 每轮检查时顺便做的事，例如每日简报。
        self.steps: list[Callable[[], Any]] = []

        self.hub = hub
        self.notices = notices
        self.clock = clock
        self.stop_event = threading.Event()
        self.thread: threading.Thread | None = None
        self.states: dict[str, dict[str, Any]] = {}
        self.menus = menus
        self.menu_misses: dict[str, int] = {}
        # 告警合并填在这里：服务器离线引起的，不再单独提醒。
        self.hold: Callable[..., bool] = lambda *_args: False
        self.over: Callable[..., bool] = lambda *_args: False

    def start(self) -> None:
        """启动后台检查。"""

        self.stop_event.clear()
        self.thread = threading.Thread(target=self._run, name="hub-monitor", daemon=True)
        self.thread.start()

    def shutdown(self) -> None:
        """停止后台检查。"""

        self.stop_event.set()
        if self.thread:
            self.thread.join(timeout=2)

    def _run(self) -> None:
        while not self.stop_event.is_set():
            # 各做各的，一项出错不影响其他。
            for step in (self.check_once, self.check_menus, self.hub.repository.delete_expired, *self.steps):
                try:
                    step()
                except Exception as exc:
                    logger.exception("检查服务状态出错：%s", exc)
            self.stop_event.wait(self.INTERVAL_SECONDS)

    def check_once(self) -> None:
        """检查一遍全部服务。"""

        services = self.hub.repository.services()
        progress = self.alerts.repository
        for service_id in set(self.states) - {service["id"] for service in services if service["enabled"]}:
            del self.states[service_id]
        for service in services:
            if self.stop_event.is_set():
                return
            if not service["enabled"]:
                # 停用的服务不检查；重新启用后从头记录，不会补发停用期间的变化。
                if progress.watch(service["id"]):
                    progress.forget(service["id"])
                continue
            # 换了地址后重新开始记录，不拿旧站点的节点来比较；重启后接着上次的进度。
            watch = progress.watch(service["id"])
            if not watch or watch["url"] != service["base_url"]:
                progress.start_watch(service["id"], service["base_url"])
                watch = {"down": False}
                self.states.pop(service["id"], None)
            state = self.states.setdefault(service["id"], {"misses": 0, "down": watch["down"], "next": None})
            if service["kind"] != "komari":
                self._check_status(service, state)
                continue
            try:
                found = self.hub.watch(service, fresh=True)
            except Exception as exc:
                logger.exception("读取服务出错：service=%s error=%s", service["id"], exc)
                continue
            if found["state"] == "down":
                self._service_failed(service, state, found["error"])
                continue
            self._service_back(service, state)
            if found["state"] == "login":
                self._login_lost(service, found["error"])
                # 访客看不到节点时先不比较，恢复登录后接着原来的记录。
                if not found["nodes"]:
                    continue
            else:
                self.hub.repository.sync_alerts(service["id"], [])
            self.alerts.check(service, found["nodes"], partial=found["state"] == "login")

    def _service_back(self, service: dict[str, Any], state: dict[str, Any]) -> None:
        if state["down"]:
            self.alerts.repository.set_down(service["id"], False)
            self._notify(service, f"{service['name']} 已恢复连接", "", False)
        state["misses"], state["down"] = 0, False

    def _check_status(self, service: dict[str, Any], state: dict[str, Any]) -> None:
        # 连不上时每次都检查，尽快确认是不是真的断了。
        if state["next"] is not None and self.clock() < state["next"] and not state["misses"]:
            return
        state["next"] = self.clock() + self.STATUS_INTERVAL
        status = self.hub.status(service, fresh=True)
        if status["state"] == "down":
            self._service_failed(service, state, status["error"])
            return
        self._service_back(service, state)
        if status["state"] == "login":
            # 登录失效时读不到其他内容，之前的事项先保留，避免恢复后重复提醒。
            self._login_lost(service, status["error"])
            if not status.get("partial"):
                return
        issues = status["issues"]
        keys = [item["key"] for item in issues] + (["login"] if status["state"] == "login" else [])
        fresh_keys = self.hub.repository.sync_alerts(service["id"], keys)
        # 网址打不开由监测自己马上提醒，这里只记下来。
        fresh = [item for item in issues if item["key"] in fresh_keys and not item.get("told")]
        if len(fresh) > self.MERGE_ABOVE:
            self._notify(service, f"{service['name']} 有 {len(fresh)} 项需要留意", "\n".join(item["title"] for item in fresh), any(item["bad"] for item in fresh))
        else:
            for item in fresh:
                self._notify(service, item["title"], item["note"], item["bad"])

    def _login_lost(self, service: dict[str, Any], error: str) -> None:
        if self.hub.repository.add_alert(service["id"], "login"):
            self._notify(service, f"{service['name']} 需要重新登录", f"{error}。请打开 App 重新登录。", True)

    def check_menus(self) -> None:
        """脚本停止接收指令时，它的提醒多半也发不出来，要告诉用户。"""

        for source_id in list(self.menus.sessions):
            source = self.notices.repository.source(source_id)
            if not source or not source["menu"] or not source["enabled"]:
                continue
            misses = 0 if self.menus.online(source_id) else self.menu_misses.get(source_id, 0) + 1
            before, self.menu_misses[source_id] = self.menu_misses.get(source_id, 0), misses
            try:
                key, title, body = f"script/{source_id}", f"{source['name']} 连不上", "脚本已停止响应，它的提醒可能也发不出来。"
                if misses == self.MENU_MISSES:
                    if not self.hold("script", key, source["name"], title, body, {"type": "script", "service": "", "id": source_id, "name": source["name"]}):
                        self.notices.receive(source, title, body, alert=True)
                elif not misses and before >= self.MENU_MISSES and not self.over("script", key):
                    self.notices.receive(source, f"{source['name']} 已恢复连接", "", alert=False)
            except NoticeRateError:
                logger.warning("通知过于频繁，已跳过：source=%s", source_id)

    def _service_failed(self, service: dict[str, Any], state: dict[str, Any], error: str) -> None:
        state["misses"] += 1
        if state["misses"] >= self.SERVICE_MISSES and not state["down"]:
            state["down"] = True
            self.alerts.repository.set_down(service["id"], True)
            self._notify(service, f"{service['name']} 连不上", error, True)

    def _notify(self, service: dict[str, Any], title: str, body: str, alert: bool) -> None:
        source = self.hub.repository.ensure_source(service_source_id(service["id"]), service["kind"], service["name"])
        try:
            self.notices.receive(source, title, body, alert=alert)
        except NoticeRateError:
            logger.warning("通知过于频繁，已跳过：service=%s title=%s", service["id"], title)


hub_service = HubService()
hub_monitor = HubMonitor(hub_service)
