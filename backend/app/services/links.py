import ipaddress
import logging
import re
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from typing import Any

from sqlalchemy import text

from app.services.hub import HubService, account_of, hub_service
from app.services.outside import ServiceError


logger = logging.getLogger(__name__)
CACHE_SECONDS = 60
# 名称里不能说明是哪台机器的词。
COMMON_WORDS = re.compile(r"vps|vds|server|cloud|host|node|服务器|主机|节点|云|\d+|[\W_]+", re.I)


def stem(name: str) -> str:
    """去掉编号和“VPS”这类词，用来比较名称是不是指同一台。"""

    return COMMON_WORDS.sub("", name).lower()


def is_local(host: str) -> bool:
    """转发到本机或容器名称，说明站点就在反向代理那台机器上。"""

    try:
        found = ipaddress.ip_address(host)
    except ValueError:
        return "." not in host or host.endswith((".internal", ".local"))
    # Docker 默认使用 172.16.0.0/12。
    return found.is_loopback or found in ipaddress.ip_network("172.16.0.0/12")


class LinkService:
    """服务器、站点、续费和脚本之间的关联。

    能对上的先推荐，用户确认后才算关联；只读取已添加并启用的模块，少了哪个都不影响其他的。
    """

    def __init__(self, hub: HubService = hub_service, clock: Callable[[], float] = time.monotonic) -> None:
        """初始化关联。"""

        self.hub = hub
        self.engine = hub.repository.engine
        self.clock = clock
        self.cache: dict[str, tuple[float, list[dict[str, Any]]]] = {}

    def saved(self) -> dict[str, str]:
        """用户确认过的关联；值为空表示说过不关联。"""

        with self.engine.connect() as connection:
            return {row["object"]: row["node"] for row in connection.execute(text("SELECT * FROM hub_links")).mappings()}

    def _read(self, service: dict[str, Any]) -> list[dict[str, Any]]:
        cached = self.cache.get(service["id"])
        if cached and self.clock() - cached[0] < CACHE_SECONDS:
            return cached[1]
        try:
            if service["kind"] == "komari":
                found = [{"id": node["id"], "name": node["name"], "online": node["online"], "ips": []} for node in self.hub.watch(service)["nodes"]]
                if account_of(service) is not None:
                    # 登录管理后才看得到节点的地址。
                    ips = {row.get("uuid"): [row[key] for key in ("ipv4", "ipv6") if row.get(key)] for row in self.hub.outside(service).addresses()}
                    found = [{**node, "ips": ips.get(node["id"], [])} for node in found]
            else:
                found = self.hub.outside(service).linkables()
        except (ServiceError, LookupError, ValueError) as exc:
            logger.info("读取关联内容失败：service=%s error=%s", service["id"], exc)
            return cached[1] if cached else []
        except Exception as exc:
            logger.exception("读取关联内容出错：service=%s error=%s", service["id"], exc)
            return cached[1] if cached else []
        self.cache[service["id"]] = (self.clock(), found)
        return found

    def everything(self) -> dict[str, Any]:
        """全部节点，和可以关联到节点的内容。"""

        services = [service for service in self.hub.repository.services() if service["enabled"] and service["kind"] in {"komari", "npm", "renewlet", "docker", "sites"}]
        with ThreadPoolExecutor(max_workers=8) as executor:
            read = dict(zip((service["id"] for service in services), executor.map(self._read, services), strict=True))
        saved = self.saved()
        nodes = [
            {"id": f"{service['id']}/{node['id']}", "name": node["name"], "online": node["online"], "ips": node["ips"]}
            for service in services if service["kind"] == "komari" for node in read[service["id"]]
        ]
        known = {node["id"] for node in nodes}
        homes = [{"service": service["id"], "name": service["name"], "node": saved.get(f"{service['id']}/home") or ""} for service in services if service["kind"] == "npm"]
        at_home = {home["service"]: home["node"] for home in homes}
        objects = []
        for service in services:
            for item in read[service["id"]] if service["kind"] != "komari" else []:
                key = f"{service['id']}/{item['target']}"
                local = service["kind"] == "npm" and is_local(item["host"])
                objects.append({**item, "id": key, "service": service["id"], "serviceKind": service["kind"], "local": local}
                               | self._place(key, item, nodes, saved, at_home.get(service["id"], "") if local else ""))
        for source in self.hub.repository.sources():
            if source["kind"] == "script" and source["enabled"]:
                key = f"script/{source['id']}"
                item = {"kind": "script", "target": source["id"], "name": source["name"], "note": "", "value": "", "state": "ok", "host": ""}
                objects.append({**item, "id": key, "service": "", "serviceKind": "script", "local": False} | self._place(key, item, nodes, saved, ""))
        self._follow(objects, saved)
        for item in objects:
            for name in ("host", "domain", "domains"):
                item.pop(name, None)
            # 节点已经删除的关联不显示。
            item["node"] = item["node"] if item["node"] in known else ""
        return {"nodes": [{key: node[key] for key in ("id", "name", "online")} for node in nodes], "objects": objects, "homes": homes}

    @staticmethod
    def _follow(objects: list[dict[str, Any]], saved: dict[str, str]) -> None:
        """监测的网址和反向代理里的站点是同一个域名时，算在同一台服务器上。"""

        places: dict[str, dict[str, Any]] = {name: item for item in objects for name in item.get("domains") or []}
        for item in objects:
            site = places.get(item.get("domain") or "")
            if site and item["id"] not in saved:
                item |= {"node": site["node"], "suggested": site["suggested"], "reason": "和反向代理里的站点相同" if site["suggested"] else ""}

    @staticmethod
    def _place(key: str, item: dict[str, Any], nodes: list[dict[str, Any]], saved: dict[str, str], home: str) -> dict[str, str]:
        if key in saved:
            return {"node": saved[key], "suggested": "", "reason": ""}
        if home:
            return {"node": home, "suggested": "", "reason": ""}
        host = item["host"]
        if host:
            found = [node["id"] for node in nodes if host in node["ips"]]
            return {"node": "", "suggested": found[0], "reason": "转发到这台的地址"} if len(found) == 1 else {"node": "", "suggested": "", "reason": ""}
        same = [node["id"] for node in nodes if node["name"].strip().lower() == item["name"].strip().lower()]
        word = stem(item["name"])
        close = same or [node["id"] for node in nodes if len(word) >= 2 and stem(node["name"]) == word]
        # 有几台都像时不猜。
        return {"node": "", "suggested": close[0] if len(close) == 1 else "", "reason": ("名称相同" if same else "名称相近") if len(close) == 1 else ""}

    def save(self, node: str, on: list[str], off: list[str]) -> dict[str, Any]:
        """把 [on] 关联到节点，[off] 不再关联。"""

        with self.engine.begin() as connection:
            for keys, value in ((on, node), (off, "")):
                for key in keys:
                    connection.execute(text("INSERT OR REPLACE INTO hub_links (object, node) VALUES (:object, :node)"), {"object": key, "node": value})
        return self.everything()

    def set_home(self, service_id: str, node: str) -> dict[str, Any]:
        """说明反向代理装在哪台服务器，转发到本机的站点都算在这台上。"""

        with self.engine.begin() as connection:
            if node:
                connection.execute(text("INSERT OR REPLACE INTO hub_links (object, node) VALUES (:object, :node)"), {"object": f"{service_id}/home", "node": node})
            else:
                connection.execute(text("DELETE FROM hub_links WHERE object = :object"), {"object": f"{service_id}/home"})
        return self.everything()


link_service = LinkService()
