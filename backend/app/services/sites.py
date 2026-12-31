import html
import logging
import re
import socket
import ssl
import threading
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from urllib.parse import urlsplit

import httpx
from sqlalchemy import text
from sqlalchemy.engine import Engine

from app.db.hub_repository import service_source_id
from app.db.settings_repository import SettingsRepository
from app.services.alerts import MERGE_ABOVE, duration_text
from app.services.clock import local_zone
from app.services.hub import HubService, hub_service
from app.services.notices import NoticeRateError, NoticeService, notice_service
from app.services.outside import Outside, Rule, ServiceError, issue


logger = logging.getLogger(__name__)
EVERY = {60, 300, 1800}
SLOW = {2000, 5000, 10000}
# 连不上时最多等这么久。
TIMEOUT_SECONDS = 15
# 只看开头这么多内容，够找标题和文字。
READ_BYTES = 512 * 1024
# 第一次打不开时过一会儿再试，两次都打不开才算，避免网络抖动误报。
CONFIRM_SECONDS = 20
CONFIRM_TIMES = 2
KEEP_HOURS = 32 * 24
KEEP_BREAKS = 90 * 86400
CERT_WARN_DAYS = 14
CERT_URGENT_DAYS = 3
MAX_SITES = 100
REASONS = {
    404: "没有这个页面", 500: "网站程序出错", 502: "网站后面的程序没有响应", 503: "网站暂停服务", 504: "网站后面的程序响应超时",
    521: "网站的服务器拒绝连接", 522: "连不上网站的服务器", 523: "找不到网站的服务器", 525: "网站的证书有问题", 526: "网站的证书无效",
}


@dataclass
class Result:
    """一次检查的结果；[error] 为空表示能打开。"""

    ms: int | None = None
    error: str = ""
    cert_until: int | None = None
    title: str = ""


def tidy_address(value: str) -> str:
    """整理要监测的地址：网址，或者“主机:端口”。"""

    raw = value.strip()
    if not raw or any(char.isspace() for char in raw):
        raise ValueError("地址格式不正确")
    if "://" not in raw:
        host, _, port = raw.rpartition(":")
        # 写了端口又没有路径的，只检查连不连得上。
        raw = f"tcp://{raw}" if host and port.isdigit() else f"https://{raw}"
    try:
        target = urlsplit(raw)
        valid = target.scheme in {"http", "https", "tcp"} and bool(target.hostname) and (target.scheme != "tcp" or bool(target.port))
        _ = target.port
    except ValueError:
        valid = False
    if not valid or target.username or target.password:
        raise ValueError("地址格式不正确")
    return raw


def _cert_until(stream: Any) -> int | None:
    if stream is None:
        return None
    found = stream.get_extra_info("ssl_object")
    expires = (found.getpeercert() or {}).get("notAfter") if found else None
    return int(ssl.cert_time_to_seconds(expires)) if expires else None


def probe(url: str, keyword: str = "", slow_ms: int = 5000, client_factory: Callable[..., httpx.Client] = httpx.Client,
          connect: Callable[..., Any] = socket.create_connection, clock: Callable[[], float] = time.monotonic) -> Result:
    """打开一次网址，或者连一次端口。"""

    target, started = urlsplit(url), clock()
    if target.scheme == "tcp":
        try:
            connect((target.hostname, target.port), timeout=TIMEOUT_SECONDS).close()
        except TimeoutError:
            return Result(error="连接超时")
        except OSError:
            return Result(error="连不上这个端口")
        return Result(ms=round((clock() - started) * 1000))
    until = None
    try:
        # 可能在内网，不走代理。
        with (
            client_factory(timeout=TIMEOUT_SECONDS, follow_redirects=True, trust_env=False, headers={"user-agent": "Mozilla/5.0 (Norhaven)"}) as client,
            client.stream("GET", url) as response,
        ):
            # 只算到开始返回内容为止，下载快慢不算在内。
            spent = round((clock() - started) * 1000)
            until = _cert_until(response.extensions.get("network_stream")) if not response.history else None
            content = bytearray()
            for chunk in response.iter_bytes():
                content += chunk
                if len(content) >= READ_BYTES or clock() - started > TIMEOUT_SECONDS:
                    break
            page = bytes(content).decode(response.encoding or "utf-8", "replace")
            status = response.status_code
    except httpx.TimeoutException:
        return Result(error="连接超时")
    except httpx.TooManyRedirects:
        return Result(error="一直在跳转")
    except httpx.ConnectError as exc:
        reason: BaseException | None = exc
        while reason and not isinstance(reason, (socket.gaierror, ssl.SSLError)):
            reason = reason.__cause__ or reason.__context__
        if isinstance(reason, ssl.SSLCertVerificationError):
            return Result(error="证书无效或已过期")
        return Result(error="找不到这个域名" if isinstance(reason, socket.gaierror) else "无法建立安全连接" if reason else "连不上网站的服务器")
    except (httpx.HTTPError, httpx.InvalidURL, LookupError, UnicodeError):
        return Result(error="网站没有正常返回内容")
    found = re.search(r"<title[^>]*>(.*?)</title>", page, re.I | re.S)
    result = Result(ms=spent, cert_until=until, title=" ".join(html.unescape(found.group(1)).split())[:40] if found else "")
    # 要登录才能看的页面也算能打开。
    if status >= 400 and status not in {401, 403}:
        result.error = f"返回 {status}" + (f"，{REASONS[status]}" if status in REASONS else "")
    elif keyword and keyword not in page:
        result.error = f"网页里没有“{keyword}”"
    elif spent > slow_ms:
        result.error = f"响应太慢，{spent / 1000:.1f} 秒"
    return result


class SiteStore:
    """监测的网址和每次检查的结果。表由 HubRepository 建立。"""

    def __init__(self, engine: Engine) -> None:
        """使用模块所在的数据库。"""

        self.engine = engine

    def all(self, statement: str, **values: Any) -> list[dict[str, Any]]:
        """查询。"""

        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(text(statement), values).mappings().all()]

    def run(self, statement: str, **values: Any) -> Any:
        """执行一条修改，返回新行的编号。"""

        with self.engine.begin() as connection:
            return connection.execute(text(statement), values).lastrowid

    def sites(self, service_id: str) -> list[dict[str, Any]]:
        """一个模块里的全部网址，打不开的在前。"""

        return self.all("SELECT * FROM sites WHERE service_id = :id ORDER BY enabled DESC, state = 'down' DESC, id", id=service_id)

    def site(self, service_id: str, site_id: int) -> dict[str, Any]:
        """读取一个网址。"""

        rows = self.all("SELECT * FROM sites WHERE id = :site AND service_id = :id", site=site_id, id=service_id)
        if not rows:
            raise LookupError("这个网址已被删除")
        return rows[0]

    def record(self, site: dict[str, Any], result: Result, now: int, down: bool) -> None:
        """记下一次检查；[down] 为确认后的状态。"""

        state = "down" if down else "up"
        changed = state != site["state"]
        since = now if changed else site["since"]
        with self.engine.begin() as connection:
            connection.execute(text(
                "UPDATE sites SET state = :state, since = :since, last_at = :now, last_ms = :ms, error = :error, "
                "cert_until = COALESCE(:cert, cert_until) WHERE id = :id"
            ), {"id": site["id"], "state": state, "since": since, "now": now, "ms": result.ms, "error": result.error if down else "", "cert": result.cert_until})
            connection.execute(text(
                "INSERT INTO site_hours (site_id, hour, good, bad, ms) VALUES (:id, :hour, :good, :bad, :ms) "
                "ON CONFLICT(site_id, hour) DO UPDATE SET good = good + excluded.good, bad = bad + excluded.bad, ms = ms + excluded.ms"
            ), {"id": site["id"], "hour": now // 3600, "good": int(not result.error), "bad": int(bool(result.error)), "ms": 0 if result.error else result.ms or 0})
            if changed and down:
                connection.execute(text("INSERT INTO site_breaks (site_id, started, error) VALUES (:id, :now, :error)"), {"id": site["id"], "now": now, "error": result.error})
            elif changed:
                connection.execute(text("UPDATE site_breaks SET ended = :now WHERE site_id = :id AND ended IS NULL"), {"id": site["id"], "now": now})

    def clean(self, now: int) -> None:
        """清理太久以前的记录。"""

        self.run("DELETE FROM site_hours WHERE hour < :hour", hour=now // 3600 - KEEP_HOURS)
        self.run("DELETE FROM site_breaks WHERE ended IS NOT NULL AND ended < :at", at=now - KEEP_BREAKS)


def _share(good: int, bad: int) -> float | None:
    """能打开的比例，保留一位小数；没有全部成功就不写成 100%。"""

    if not good + bad:
        return None
    value = good / (good + bad) * 100
    return min(round(value, 1), 99.9) if bad else 100.0


class SitesClient(Outside):
    """网址监测。它没有外面的服务，内容都在自己的数据库里；做成模块的样子，添加、停用和移除与其他模块一致。"""

    kind = "sites"
    label = "网址监测"
    RULES = [
        Rule("GET", "sites"),
        Rule("GET", "sites/{id}"),
        Rule("GET", "candidates"),
        Rule("POST", "sites", "添加网址"),
        Rule("PUT", "sites/{id}", "修改网址"),
        Rule("DELETE", "sites/{id}", "删除网址"),
        Rule("POST", "sites/{id}/check"),
    ]
    probe = staticmethod(probe)

    def __init__(self, base_url: str, secret: dict[str, Any] | None = None, save: Callable[[dict[str, Any]], None] = lambda _secret: None,
                 store: SiteStore | None = None, clock: Callable[[], float] = time.time) -> None:
        """初始化；所属的模块由 HubService 填在 service_id 里。"""

        super().__init__(base_url, secret, save)
        self.store = store or SiteStore(hub_service.repository.engine)
        self.clock = clock

    def sign_in(self, form: dict[str, str]) -> None:
        """不需要登录。"""

        self.secret = {}

    # ---------- 概况 ----------

    def overview(self) -> dict[str, Any]:
        """能打开几个，以及打不开和证书快到期的。"""

        sites = [site for site in self.store.sites(self.service_id) if site["enabled"]]
        broken = [site for site in sites if site["state"] == "down"]
        issues = [
            # 打不开时监测自己已经提醒过，不再提醒一次。
            {**issue(f"down-{site['id']}-{site['since']}", f"{site['name']} 打不开", site["error"], f"sites/{site['id']}", True), "told": True}
            for site in broken
        ]
        issues += [found for site in sites if (found := self._cert_issue(site))]
        shown = f"{len(sites) - len(broken)} 个能打开" + (f" · {len(broken)} 个打不开" if broken else "")
        return {"summary": shown if sites else "还没有网址", "issues": issues, "counts": {"total": len(sites), "down": len(broken)}}

    def _cert_issue(self, site: dict[str, Any]) -> dict[str, Any] | None:
        left = ((site["cert_until"] or 0) - self.clock()) / 86400
        if not site["cert_until"] or left > CERT_WARN_DAYS or site["state"] == "down" or self._watched_elsewhere(site["url"]):
            return None
        stage = "urgent" if left <= CERT_URGENT_DAYS else "soon"
        return issue(f"cert-{site['id']}-{site['cert_until']}-{stage}", f"{site['name']} 的证书还有 {max(1, int(left))} 天到期", "", f"sites/{site['id']}", stage == "urgent")

    def _watched_elsewhere(self, url: str) -> bool:
        """反向代理模块也会提醒同一张证书，有它时不重复。"""

        return (urlsplit(url).hostname or "") in {name for name, _ in self._proxied()}

    def _proxied(self) -> list[tuple[str, str]]:
        """反向代理模块里启用的站点：域名和网址。"""

        found = []
        for enabled, other in self.others():
            if enabled and other.kind == "npm":
                try:
                    found += other.domains()
                except (ServiceError, LookupError):
                    continue
        return found

    def linkables(self) -> list[dict[str, Any]]:
        """监测的网址，可以关联到服务器。"""

        return [
            {"kind": "watch", "target": str(site["id"]), "name": site["name"], "note": site["url"].removeprefix("tcp://"), "value": "打不开" if site["state"] == "down" else "",
             "state": "bad" if site["state"] == "down" else "ok", "host": "", "domain": (urlsplit(site["url"]).hostname or "").lower()}
            for site in self.store.sites(self.service_id) if site["enabled"]
        ]

    # ---------- App 的操作 ----------

    def send(self, rule: Rule, segments: list[str], query: dict[str, str], body: Any) -> Any:
        """执行 App 发来的操作。"""

        if rule.path == "candidates":
            known = {(urlsplit(site["url"]).hostname or "").lower() for site in self.store.sites(self.service_id)}
            return [{"name": name, "url": url} for name, url in self._proxied() if name.lower() not in known]
        if rule.path == "sites":
            return self._list() if rule.method == "GET" else self._add(body or {})
        site = self.store.site(self.service_id, int(segments[1]))
        if rule.method == "GET":
            return self._detail(site)
        if rule.method == "DELETE":
            for table in ("site_hours", "site_breaks"):
                self.store.run(f"DELETE FROM {table} WHERE site_id = :id", id=site["id"])
            self.store.run("DELETE FROM sites WHERE id = :id", id=site["id"])
            return {"success": True}
        if rule.method == "PUT":
            self._change(site, body or {})
        else:
            result = self.probe(site["url"], site["keyword"], site["slow_ms"])
            # 手动检查打不开时不马上算断开，交给定时检查确认；已经断开的可以马上恢复。
            self.store.record(site, result, int(self.clock()), bool(result.error) and site["state"] == "down")
        return self._detail(self.store.site(self.service_id, site["id"]))

    def guard(self, rule: Rule, segments: list[str], body: Any, hosts: set[str]) -> str:
        """返回网址的名称，用于操作记录。"""

        return self.store.site(self.service_id, int(segments[1]))["name"] if len(segments) > 1 else str((body or {}).get("name") or (body or {}).get("url") or "")

    def _fields(self, body: dict[str, Any], site: dict[str, Any] | None = None) -> dict[str, Any]:
        site = site or {"every": 60, "keyword": "", "slow_ms": 5000, "enabled": 1, "name": "", "url": ""}
        try:
            every, slow = int(body.get("every", site["every"])), int(body.get("slow", site["slow_ms"]))
        except (TypeError, ValueError) as exc:
            raise ValueError("填写的内容不正确") from exc
        if every not in EVERY or slow not in SLOW:
            raise ValueError("填写的内容不正确")
        return {
            "name": str(body.get("name", site["name"]) or "").strip()[:40], "url": tidy_address(str(body.get("url", site["url"]))), "every": every, "slow": slow,
            "keyword": str(body.get("keyword", site["keyword"]) or "").strip()[:100], "enabled": int(bool(body.get("enabled", site["enabled"]))),
        }

    def _add(self, body: dict[str, Any]) -> dict[str, Any]:
        values = self._fields(body)
        sites = self.store.sites(self.service_id)
        if len(sites) >= MAX_SITES:
            raise ValueError(f"最多添加 {MAX_SITES} 个")
        if any(site["url"].rstrip("/") == values["url"].rstrip("/") for site in sites):
            raise ValueError("已经添加过这个网址")
        result = self.probe(values["url"], values["keyword"], values["slow"])
        if result.error and not body.get("force"):
            return {"error": result.error}
        target = urlsplit(values["url"])
        values["name"] = values["name"] or result.title or (target.netloc if target.scheme == "tcp" else target.hostname or "")
        site_id = self.store.run(
            "INSERT INTO sites (service_id, name, url, every, keyword, slow_ms, enabled) VALUES (:service, :name, :url, :every, :keyword, :slow, :enabled)",
            service=self.service_id, **values,
        )
        self.store.record(self.store.site(self.service_id, site_id), result, int(self.clock()), bool(result.error))
        return self._detail(self.store.site(self.service_id, site_id))

    def _change(self, site: dict[str, Any], body: dict[str, Any]) -> None:
        values = self._fields(body, site)
        values["name"] = values["name"] or site["name"]
        self.store.run("UPDATE sites SET name = :name, url = :url, every = :every, keyword = :keyword, slow_ms = :slow, enabled = :enabled WHERE id = :id", id=site["id"], **values)
        if values["url"] != site["url"] or values["enabled"] != site["enabled"] or values["keyword"] != site["keyword"]:
            # 换了检查的内容或暂停后重新判断，不算恢复。
            self.store.run("UPDATE sites SET state = '', since = 0, last_at = 0, error = '', cert_until = NULL WHERE id = :id", id=site["id"])
            self.store.run("UPDATE site_breaks SET ended = :now WHERE site_id = :id AND ended IS NULL", id=site["id"], now=int(self.clock()))

    def _public(self, site: dict[str, Any], hours: dict[int, dict[str, Any]]) -> dict[str, Any]:
        now = int(self.clock())
        slots = [hours.get(now // 3600 - 23 + index) for index in range(24)]
        good, bad = sum(row["good"] for row in hours.values()), sum(row["bad"] for row in hours.values())
        passed = sum(row["good"] for row in slots if row)
        return {
            "id": site["id"], "name": site["name"], "url": site["url"].removeprefix("tcp://"), "every": site["every"], "keyword": site["keyword"], "slow": site["slow_ms"],
            "enabled": bool(site["enabled"]), "state": site["state"] if site["enabled"] else "", "error": site["error"], "ms": site["last_ms"],
            "seconds": max(0, now - site["since"]) if site["since"] else None, "ago": max(0, now - site["last_at"]) if site["last_at"] else None,
            "certDays": int((site["cert_until"] - now) // 86400) if site["cert_until"] else None, "share": _share(good, bad),
            "average": round(sum(row["ms"] for row in slots if row) / passed) if passed else None,
            # 每小时打不开的比例，没有检查过的是 null。
            "hours": [round(row["bad"] / (row["good"] + row["bad"]), 2) if row else None for row in slots],
        }

    def _hours(self, site_id: int | None = None) -> dict[int, dict[int, dict[str, Any]]]:
        since = int(self.clock()) // 3600 - 30 * 24
        rows = self.store.all("SELECT h.* FROM site_hours h JOIN sites s ON s.id = h.site_id WHERE s.service_id = :service AND h.hour > :since"
                              + (" AND s.id = :site" if site_id else ""), service=self.service_id, since=since, **({"site": site_id} if site_id else {}))
        found: dict[int, dict[int, dict[str, Any]]] = {}
        for row in rows:
            found.setdefault(row["site_id"], {})[row["hour"]] = row
        return found

    def _list(self) -> dict[str, Any]:
        hours = self._hours()
        items = [self._public(site, hours.get(site["id"], {})) for site in self.store.sites(self.service_id)]
        rows = [row for item in items if item["enabled"] for row in hours.get(item["id"], {}).values()]
        speeds = [item["average"] for item in items if item["enabled"] and item["average"] is not None]
        return {
            "items": items, "share": _share(sum(row["good"] for row in rows), sum(row["bad"] for row in rows)),
            "average": round(sum(speeds) / len(speeds)) if speeds else None,
        }

    def _detail(self, site: dict[str, Any]) -> dict[str, Any]:
        now, hours = int(self.clock()), self._hours(site["id"]).get(site["id"], {})
        zone = local_zone(SettingsRepository(self.store.engine))
        today = datetime.fromtimestamp(now, zone).date()
        days: dict[int, list[int]] = {}
        for hour, row in hours.items():
            index = 29 - (today - datetime.fromtimestamp(hour * 3600, zone).date()).days
            if 0 <= index < 30:
                spot = days.setdefault(index, [0, 0])
                spot[0] += row["good"]
                spot[1] += row["bad"]
        breaks = self.store.all("SELECT * FROM site_breaks WHERE site_id = :id AND COALESCE(ended, :now) > :since ORDER BY id DESC LIMIT 100",
                                id=site["id"], now=now, since=now - 30 * 86400)
        recent = [hours.get(now // 3600 - 23 + index) for index in range(24)]
        return {
            **self._public(site, hours),
            "days": [round(days[index][1] / sum(days[index]), 3) if index in days else None for index in range(30)],
            "speeds": [round(row["ms"] / row["good"]) if row and row["good"] else None for row in recent],
            "downSeconds": sum((row["ended"] or now) - max(row["started"], now - 30 * 86400) for row in breaks),
            "breaks": [{"at": row["started"], "seconds": (row["ended"] or now) - row["started"], "over": row["ended"] is not None, "error": row["error"]} for row in breaks],
        }


class SiteMonitor:
    """按各自的间隔检查网址，确认打不开时马上提醒，恢复时再说一次。"""

    TICK_SECONDS = 2

    def __init__(self, hub: HubService = hub_service, notices: NoticeService = notice_service, clock: Callable[[], float] = time.time,
                 check: Callable[..., Result] = probe) -> None:
        """初始化网址监测。"""

        self.hub = hub
        self.notices = notices
        self.clock = clock
        self.check = check
        self.store = SiteStore(hub.repository.engine)
        self.stop_event = threading.Event()
        self.thread: threading.Thread | None = None
        self.next: dict[int, float] = {}
        self.fails: dict[int, int] = {}
        self.cleaned = 0.0
        # 告警合并填在这里：服务器离线引起的，不再单独提醒。
        self.hold: Callable[..., bool] = lambda *_args: False
        self.over: Callable[..., bool] = lambda *_args: False

    def start(self) -> None:
        """启动后台检查。"""

        self.stop_event.clear()
        self.thread = threading.Thread(target=self._run, name="site-monitor", daemon=True)
        self.thread.start()

    def shutdown(self) -> None:
        """停止后台检查。"""

        self.stop_event.set()
        if self.thread:
            self.thread.join(timeout=2)

    def _run(self) -> None:
        while not self.stop_event.wait(self.TICK_SECONDS):
            try:
                self.check_due()
            except Exception as exc:
                logger.exception("检查网址出错：%s", exc)

    def check_due(self) -> None:
        """检查到时间的网址。"""

        now = self.clock()
        services = {service["id"]: service for service in self.hub.repository.services() if service["kind"] == SitesClient.kind and service["enabled"]}
        if not services:
            return
        sites = [site for service_id in services for site in self.store.sites(service_id) if site["enabled"]]
        alive = {site["id"] for site in sites}
        self.next = {key: value for key, value in self.next.items() if key in alive}
        self.fails = {key: value for key, value in self.fails.items() if key in alive}
        due = [site for site in sites if self.next.get(site["id"], site["last_at"] + site["every"]) <= now or not site["last_at"]]
        if not due:
            return
        with ThreadPoolExecutor(max_workers=min(8, len(due))) as executor:
            results = list(executor.map(lambda site: self.check(site["url"], site["keyword"], site["slow_ms"]), due))
        changes: dict[str, list[tuple[dict[str, Any], Result, bool]]] = {}
        now = self.clock()
        for before, result in zip(due, results, strict=True):
            try:
                # 检查期间可能改了设置或已经删除。
                site = self.store.site(before["service_id"], before["id"])
            except LookupError:
                continue
            if site["url"] != before["url"] or not site["enabled"]:
                continue
            fails = self.fails[site["id"]] = self.fails.get(site["id"], 0) + 1 if result.error else 0
            down = bool(result.error) and (site["state"] == "down" or fails >= CONFIRM_TIMES)
            self.next[site["id"]] = now + (CONFIRM_SECONDS if result.error and not down else site["every"])
            if (site["state"] == "down") != down:
                changes.setdefault(site["service_id"], []).append((site, result, down))
            self.store.record(site, result, int(now), down)
        for service_id, found in changes.items():
            self.hub.statuses.pop(service_id, None)
            self._tell(services[service_id], found, int(now))
        if now - self.cleaned > 86400:
            self.cleaned = now
            self.store.clean(int(now))

    def _about(self, service: dict[str, Any], site: dict[str, Any]) -> dict[str, Any]:
        return {"type": "site", "service": service["id"], "id": str(site["id"]), "name": site["name"]}

    def _merged(self, service: dict[str, Any], site: dict[str, Any], result: Result, down: bool) -> bool:
        key = f"{service['id']}/{site['id']}"
        return self.hold("site", key, site["name"], f"{site['name']} 打不开", result.error, self._about(service, site)) if down else self.over("site", key)

    def _tell(self, service: dict[str, Any], found: list[tuple[dict[str, Any], Result, bool]], now: int) -> None:
        source = self.hub.repository.ensure_source(service_source_id(service["id"]), service["kind"], service["name"])
        for down in (True, False):
            group = [(site, result) for site, result, state in found if state == down and not self._merged(service, site, result, down)]
            if len(group) > MERGE_ABOVE:
                notices = [(f"{len(group)} 个网址{'打不开' if down else '恢复了'}", "、".join(site["name"] for site, _ in group), None)]
            else:
                notices = [
                    (f"{site['name']} {'打不开' if down else '恢复了'}", result.error if down else f"打不开了 {duration_text(now - site['since'])}",
                     self._about(service, site))
                    for site, result in group
                ]
            for title, body, about in notices:
                try:
                    self.notices.receive(source, title, body, alert=down, about=about)
                except NoticeRateError:
                    logger.warning("通知过于频繁，已跳过：title=%s", title)


hub_service.kinds[SitesClient.kind] = SitesClient
site_monitor = SiteMonitor()
