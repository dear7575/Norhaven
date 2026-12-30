import asyncio

import pytest
from fastapi.testclient import TestClient

from app.db.device_repository import DeviceRepository
from app.db.settings_repository import SettingsRepository, create_settings_engine
from app.db.push_repository import PushRepository, subscription_id
from app.main import app
from app.services.sse import SseHub
from app.services.web_push import WebPushService
from tests.test_web_push import DEVICE_AUTH, DEVICE_KEY


@pytest.fixture
def phones(tmp_path, monkeypatch):
    import app.api.devices as api
    import app.api.push as push_api
    import app.main as main

    engine = create_settings_engine(f"sqlite:///{tmp_path / 'devices.db'}")
    devices, push = DeviceRepository(engine), WebPushService(PushRepository(engine), SettingsRepository(engine))
    for module in (api, main):
        monkeypatch.setattr(module, "device_repository", devices)
    for module in (api, push_api):
        monkeypatch.setattr(module, "web_push_service", push)
    return devices


def subscribe(client, endpoint: str) -> str:
    return client.post("/api/push/subscriptions", json={"endpoint": endpoint, "keys": {"p256dh": DEVICE_KEY, "auth": DEVICE_AUTH}, "label": "安卓手机"}).json()["id"]


def test_each_phone_has_its_own_token(phones, test_client) -> None:
    old = subscribe(test_client, "https://push.example.net/old")
    first = test_client.post("/api/devices", json={"name": "我的手机", "pushId": old}).json()
    second = test_client.post("/api/devices", json={"name": "备用机"}).json()
    one, two = (TestClient(app, headers={"x-device-token": item["token"]}) for item in (first, second))

    assert one.get("/api/server").status_code == 200 and two.get("/api/server").status_code == 200
    # 换了推送地址后只保留新的。
    new = subscribe(one, "https://push.example.net/new")
    found = one.get("/api/devices").json()
    assert [(item["name"], item["current"], item["pushId"]) for item in found["items"]] == [("我的手机", True, new), ("备用机", False, None)]
    assert found["others"] == [] and new == subscription_id("https://push.example.net/new")
    assert first["token"] not in one.get("/api/devices").text

    # 手机的 Token 不能用来登录别的手机。
    assert one.post("/api/devices", json={"name": "x"}).status_code == 400
    assert one.delete(f"/api/devices/{second['id']}").json() == {"success": True}
    gone = two.get("/api/server")
    assert gone.status_code == 401 and "已被退出" in gone.json()["error"]
    # 同时带着密码也不行，免得退出后悄悄换一种方式继续用。
    assert two.get("/api/server", headers={"x-admin-password": "admin@123456"}).status_code == 401
    assert one.delete("/api/devices/current").json() == {"success": True}
    assert one.get("/api/server").status_code == 401
    assert test_client.get("/api/devices").json() == {"items": [], "others": []}


def test_all_other_phones_can_be_signed_out(phones, test_client) -> None:
    tokens = [test_client.post("/api/devices", json={"name": name}).json()["token"] for name in ("a", "b", "c")]
    subscribe(test_client, "https://push.example.net/legacy")
    client = TestClient(app, headers={"x-device-token": tokens[1]})
    assert [item["name"] for item in client.get("/api/devices").json()["others"]] == ["安卓手机"]
    client.delete("/api/devices/others")
    found = client.get("/api/devices").json()
    assert [item["name"] for item in found["items"]] == ["b"] and found["others"] == []


def test_wrong_tokens_do_not_block_others(phones, test_client) -> None:
    stranger = TestClient(app, headers={"x-device-token": "wrong"})
    assert {stranger.get("/api/server").status_code for _ in range(20)} == {401}
    assert test_client.get("/api/server").status_code == 200


def test_signed_out_phone_loses_live_connection() -> None:
    async def run() -> tuple:
        hub = SseHub()
        mine, other = hub.add("a"), hub.add("b")
        hub.close("a")
        await asyncio.sleep(0)
        await mine.get(), await other.get()
        return mine.get_nowait(), other.empty()

    assert asyncio.run(run()) == (None, True)
