import time

import pytest

import app.services.hub as hub_module
from app.db.hub_repository import HubRepository
from app.db.settings_repository import create_settings_engine
from app.services.hub import HubService
from app.services.komari import KomariClient
from app.services.komari_admin import KomariAdmin
from app.services.links import LinkService, is_local, stem
from app.services.renewlet import RenewletClient
from tests.fake_komari import ACCOUNT, PASSWORD, FakeKomari, node
from tests.fake_npm import FakeNpm, _date
from tests.fake_renewlet import EMAIL, FakeRenewlet
from tests.fake_renewlet import PASSWORD as RENEW_PASSWORD


@pytest.fixture
def world(tmp_path, monkeypatch):
    """登录好的 Komari、NPM 和 Renewlet，以及一个脚本。"""

    for shared in (KomariAdmin.sessions, KomariAdmin.locks, RenewletClient.sessions, RenewletClient.locks, RenewletClient.views, RenewletClient.rates):
        shared.clear()
    monkeypatch.setattr(hub_module, "encryption_enabled", lambda: True)
    komari, npm, renewlet = FakeKomari(), FakeNpm(), FakeRenewlet()
    komari.nodes["hk"]["name"] = "香港 01"
    komari.nodes["jp"].update(name="东京 02", ipv4="192.0.2.7", hidden=False)
    for site in npm.data["proxy-hosts"]:
        site["certificate"] = npm.data["certificates"][0] if site["certificate_id"] else None
    npm.data["proxy-hosts"][1]["forward_host"] = "192.0.2.7"
    repository = HubRepository(create_settings_engine(f"sqlite:///{(tmp_path / 'hub.db').as_posix()}"))
    hub = HubService(repository, client=lambda url, key: KomariClient(url, key, komari.http),
                     kinds={"komari": komari.client, "npm": npm.client, "renewlet": renewlet.client})
    found = LinkService(hub)
    found.fakes = (komari, npm, renewlet)
    found.komari = hub.login(None, "komari", "Komari", "https://status.example.net", {"account": ACCOUNT, "password": PASSWORD})["service"]["id"]
    found.npm = hub.login(None, "npm", "NPM", "https://npm.example.net", {"account": "me@example.com", "password": "correct-horse"})["service"]["id"]
    found.renewlet = hub.login(None, "renewlet", "Renewlet", "https://renew.example.net", {"account": EMAIL, "password": RENEW_PASSWORD})["service"]["id"]
    return found


def shown(found: dict) -> dict:
    return {item["name"]: item for item in found["objects"]}


def test_suggestions_are_not_links_until_confirmed(world) -> None:
    found = world.everything()
    hk, jp = f"{world.komari}/hk", f"{world.komari}/jp"
    assert {node["id"]: node["name"] for node in found["nodes"]} == {hk: "香港 01", jp: "东京 02"}
    items = shown(found)
    # 停用的站点和已取消的续费不出现。
    assert set(items) == {"app.example.com", "blog.example.com", "香港 VPS", "example.org", "音乐会员"}
    assert (items["香港 VPS"]["suggested"], items["香港 VPS"]["reason"], items["香港 VPS"]["value"], items["香港 VPS"]["state"]) == (hk, "名称相近", "明天到期", "warn")
    assert (items["blog.example.com"]["suggested"], items["blog.example.com"]["reason"]) == (jp, "转发到这台的地址")
    assert items["app.example.com"]["local"] is True and items["app.example.com"]["suggested"] == ""
    assert items["app.example.com"]["note"].startswith("证书还剩 ") and items["app.example.com"]["value"] == "正常"
    assert {item["node"] for item in items.values()} == {""}
    assert "192.0.2" not in str(found) and "host" not in items["app.example.com"]


def test_links_are_saved_and_can_be_refused(world) -> None:
    hk = f"{world.komari}/hk"
    vps = f"{world.renewlet}/vps"
    items = shown(world.save(hk, [vps], [f"{world.npm}/proxy-hosts/2"]))
    assert items["香港 VPS"]["node"] == hk
    # 说过不关联的不再推荐。
    assert (items["blog.example.com"]["node"], items["blog.example.com"]["suggested"]) == ("", "")
    # 说明反向代理装在哪台后，转发到本机的都算在这台，单独改过的除外。
    assert shown(world.set_home(world.npm, hk))["app.example.com"]["node"] == hk
    assert shown(world.save(hk, [], [f"{world.npm}/proxy-hosts/1"]))["app.example.com"]["node"] == ""
    assert world.set_home(world.npm, "")["homes"] == [{"service": world.npm, "name": "NPM", "node": ""}]
    # 节点删除后关联不显示；移除模块后关联一起删除。
    del world.fakes[0].nodes["hk"]
    world.hub.cache.clear()
    world.cache.clear()
    assert shown(world.everything())["香港 VPS"]["node"] == ""
    world.hub.delete(world.renewlet)
    assert vps not in world.saved()


def test_names_that_fit_several_are_not_guessed(world) -> None:
    world.fakes[0].nodes["hk2"] = node("hk2", "香港 02", 3)
    world.hub.cache.clear()
    world.hub.repository.add_source("东京 02")
    items = shown(world.everything())
    assert items["香港 VPS"]["suggested"] == ""
    assert (items["东京 02"]["kind"], items["东京 02"]["suggested"], items["东京 02"]["reason"]) == ("script", f"{world.komari}/jp", "名称相同")


def test_one_broken_module_does_not_hide_others(world) -> None:
    world.fakes[1].down = True
    assert "香港 VPS" in shown(world.everything())
    world.fakes[1].down = False
    world.cache.clear()
    assert "app.example.com" in shown(world.everything())
    # 后来又连不上时，先用之前读到的。
    world.fakes[1].down = True
    world.cache = {key: (time.monotonic() - 3600, rows) for key, (_, rows) in world.cache.items()}
    assert "app.example.com" in shown(world.everything())


def test_expiring_certificate_is_marked(world) -> None:
    world.fakes[1].data["certificates"][0]["expires_on"] = _date(5.5)
    item = shown(world.everything())["app.example.com"]
    assert (item["state"], item["value"], item["note"]) == ("warn", "快到期", "证书还剩 5 天")


def test_endpoints(test_client, world, monkeypatch) -> None:
    import app.api.links as api

    monkeypatch.setattr(api, "link_service", world)
    hk = f"{world.komari}/hk"
    assert len(test_client.get("/api/links").json()["nodes"]) == 2
    saved = test_client.put("/api/links", json={"node": hk, "on": [f"{world.renewlet}/vps"], "off": []}).json()
    assert shown(saved)["香港 VPS"]["node"] == hk
    assert test_client.put("/api/links/home", json={"service": world.npm, "node": hk}).json()["homes"][0]["node"] == hk


@pytest.mark.parametrize(("host", "local"), [
    ("127.0.0.1", True), ("172.17.0.1", True), ("nextcloud", True), ("host.docker.internal", True), ("203.0.113.5", False), ("app.example.com", False), ("10.0.0.3", False),
])
def test_local_hosts(host, local) -> None:
    assert is_local(host) is local


def test_stem() -> None:
    assert stem("香港 VPS") == stem("香港-01") == "香港" and stem("LA Server 2") == stem("la") == "la"
