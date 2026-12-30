import base64
import json
import os
import shutil
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi.testclient import TestClient

from app.db.push_repository import PushRepository
from app.db.settings_repository import SettingsRepository
from app.services import web_push
from app.services.watchdog import SCRIPT, Watchdog
from app.services.web_push import WebPushService, b64url_decode, b64url_encode
from tests.test_hub import notices  # noqa: F401


PHONE = ec.derive_private_key(7, ec.SECP256R1())
PHONE_KEY = b64url_encode(web_push._public_bytes(PHONE))
PHONE_AUTH = b64url_encode(b"0123456789abcdef")


def open_push(body: bytes) -> dict:
    """像手机那样解开一条推送。"""

    salt, size = body[:16], body[20]
    server_public, encrypted = body[21:21 + size], body[21 + size:]
    shared = PHONE.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), server_public))
    key = web_push._hkdf(shared, b64url_decode(PHONE_AUTH), b"WebPush: info\x00" + web_push._public_bytes(PHONE) + server_public, 32)
    content = web_push._hkdf(key, salt, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = web_push._hkdf(key, salt, b"Content-Encoding: nonce\x00", 12)
    return json.loads(web_push.AESGCM(content).decrypt(nonce, encrypted, None)[:-1])


@pytest.fixture
def dog(notices):  # noqa: F811
    engine = notices.repository.engine
    push = WebPushService(PushRepository(engine), SettingsRepository(engine))
    found = Watchdog(notices.repository, push, notices, lambda: found.now)
    found.now = 1_800_000_000.0
    return found


def add_phone(dog: Watchdog, endpoint: str = "https://push.example.net/a") -> None:
    dog.push.repository.save(endpoint, PHONE_KEY, PHONE_AUTH, "手机")


def test_pack_can_be_read_only_by_the_phone(dog) -> None:
    add_phone(dog)
    token = dog.add("洛杉矶 01")["token"]
    pack, testing = dog.visit(dog.find(token))
    endpoint, authorization, body = pack.strip().split("\t")
    message = open_push(base64.b64decode(body))
    assert endpoint == "https://push.example.net/a" and authorization.startswith("vapid t=") and not testing
    assert message["title"] == "Norhaven 连不上" and "洛杉矶 01" in message["body"] and message["alert"] is True
    claims = json.loads(b64url_decode(authorization.split("t=")[1].split(".")[1]))
    import time

    assert 22 * 3600 < claims["exp"] - time.time() < 24 * 3600
    # 一小时内取到的是同一份；手机有变化时马上换。
    assert dog.visit(dog.find(token))[0] == pack
    add_phone(dog, "https://push.example.net/b")
    assert len(dog.visit(dog.find(token))[0].splitlines()) == 2
    assert dog.find("") is None and dog.find("wrong") is None


def test_test_message_and_recovery(dog) -> None:
    add_phone(dog)
    created = dog.add("洛杉矶 01")
    dog.test(created["id"])
    assert dog.list()[0]["testing"] is True and dog.list()[0]["ago"] is None
    pack, testing = dog.visit(dog.find(created["token"]))
    assert testing and open_push(base64.b64decode(pack.split("\t")[2]))["title"] == "失联检查正常"
    assert dog.visit(dog.find(created["token"]))[1] is False
    dog.visit(dog.find(created["token"]), down=600)
    row = dog.repository.notices(1)[0][0]
    assert (row["title"], row["body"]) == ("Norhaven 已恢复", "「洛杉矶 01」有 10 分钟连不上服务器。")


def test_silent_watcher_is_reported_once(dog) -> None:
    token = dog.add("洛杉矶 01")["token"]
    dog.check_quiet()
    dog.visit(dog.find(token))
    dog.now += 700
    dog.check_quiet()
    dog.check_quiet()
    assert [row["title"] for row in dog.repository.notices(5)[0]] == ["洛杉矶 01 的失联检查停了"]
    dog.visit(dog.find(token))
    assert dog.repository.notices(5)[0][0]["title"] == "洛杉矶 01 的失联检查已恢复"


def test_endpoints_need_the_right_secret(test_client, dog, monkeypatch) -> None:
    import app.api.watch as api

    monkeypatch.setattr(api, "watchdog", dog)
    plain = TestClient(test_client.app)
    created = test_client.post("/api/watchers", json={"name": " 洛杉矶 01 "}).json()
    headers = {"x-watch-token": created["token"]}
    assert created["name"] == "洛杉矶 01"
    # 检查用的 Token 只能用来检查，后台密码也不能代替它。
    assert plain.get("/api/watchers", headers=headers).status_code == 401
    assert [plain.get(path).status_code for path in ("/api/watch/install", "/api/watch/pack")] == [401, 401]
    assert test_client.get("/api/watch/pack").status_code == 401
    script = plain.get("/api/watch/install", headers=headers)
    assert script.text.startswith("#!/bin/sh") and created["token"] not in script.text
    assert plain.get("/api/watch/pack", headers=headers).status_code == 200
    assert test_client.post(f"/api/watchers/{created['id']}/test").status_code == 400
    assert created["token"] not in test_client.get("/api/watchers").text
    test_client.delete(f"/api/watchers/{created['id']}")
    assert plain.get("/api/watch/pack", headers=headers).status_code == 401
    assert test_client.post(f"/api/watchers/{created['id']}/test").status_code == 404


@pytest.mark.skipif(not shutil.which("sh") or not shutil.which("curl"), reason="需要 sh 和 curl")
def test_script_pushes_after_three_misses(dog, tmp_path) -> None:
    state = {"status": 200, "pushed": [], "queries": []}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            watcher = dog.find(self.headers.get("x-watch-token", ""))
            state["queries"].append(self.path.partition("?")[2].split("=")[0])
            content, testing = dog.visit(watcher) if state["status"] == 200 and watcher else ("", False)
            self.send_response(state["status"] if watcher else 401)
            if testing:
                self.send_header("x-watch-test", "1")
            self.send_header("content-length", str(len(content)))
            self.end_headers()
            self.wfile.write(content.encode())

        def do_POST(self) -> None:
            body = self.rfile.read(int(self.headers["content-length"]))
            ok = self.headers["authorization"].startswith("vapid t=") and self.headers["content-encoding"] == "aes128gcm" and self.headers["ttl"] == "86400"
            state["pushed"].append(open_push(body)["title"] if ok else "格式不对")
            self.send_response(201)
            self.send_header("content-length", "0")
            self.end_headers()

        def log_message(self, *_args) -> None:
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    address = f"http://127.0.0.1:{server.server_port}"
    add_phone(dog, f"{address}/push")
    created = dog.add("洛杉矶 01")
    conf, data = tmp_path / "conf", tmp_path / "data"
    conf.mkdir()
    (conf / "url").write_text(address + "\n", newline="\n")
    (conf / "header").write_text(f"X-Watch-Token: {created['token']}\n", newline="\n")

    def check(status: int) -> str:
        state["status"] = status
        env = {**os.environ, "NORHAVEN_WATCH_CONF": conf.as_posix(), "NORHAVEN_WATCH_DATA": data.as_posix()}
        return subprocess.run(["sh", SCRIPT.as_posix(), "check"], env=env, capture_output=True, encoding="utf-8", timeout=60).stdout

    try:
        assert "已连上" in check(200) and state["pushed"] == []
        assert "没有连上" in check(502)
        check(502)
        assert state["pushed"] == []
        check(502)
        assert state["pushed"] == ["Norhaven 连不上"]
        # 已经提醒过，不重复；恢复时把断开的时长告诉服务器。
        check(502)
        assert state["pushed"] == ["Norhaven 连不上"]
        check(200)
        assert state["queries"][-1] == "down" and not (data / "down").exists()
        dog.test(created["id"])
        check(200)
        assert state["pushed"][-1] == "失联检查正常"
        # 提醒里的内容不受测试影响。
        assert open_push(base64.b64decode((data / "pack").read_text().split("\t")[2]))["title"] == "Norhaven 连不上"
        assert not (data / "auth").exists() and not (data / "body").exists()
    finally:
        server.shutdown()
        server.server_close()
