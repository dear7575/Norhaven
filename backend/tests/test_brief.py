from datetime import datetime, timedelta

import pytest

from app.db.settings_repository import SettingsRepository
from app.services.brief import BriefService
from app.services.hub import HubService
from app.services.komari import KomariError
from app.services.outside import Outside, issue
from tests.test_hub import notices  # noqa: F401


GB = 1024 ** 3


class Komari:
    result: object = []

    def __init__(self, *_args) -> None:
        pass

    def nodes(self) -> list[dict]:
        if isinstance(self.result, Exception):
            raise self.result
        return self.result


class Mail(Outside):
    kind, label, unread = "mailpit", "临时邮箱", 4

    def overview(self) -> dict:
        return {"summary": "", "issues": [issue("full", "磁盘快满了")] if self.unread == 9 else [], "counts": {"unread": self.unread}}


def node(name: str, used: int, online: bool = True) -> dict:
    return {"id": name, "name": name, "online": online, "trafficUp": used, "trafficDown": 0}


@pytest.fixture
def brief(notices):  # noqa: F811
    Komari.result, Mail.unread = [node("香港", 100 * GB), node("东京", 50 * GB)], 4
    hub = HubService(notices.repository, Komari, kinds={"mailpit": Mail}, notices=notices)
    found = BriefService(hub, notices, SettingsRepository(notices.repository.engine), lambda _zone: found.time)
    found.time = datetime(2026, 12, 29, 8, 0)
    found.komari = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
    found.mail = notices.repository.add_service("mailpit", "临时邮箱", "https://mail.example.com", "{}")
    return found


def sent(brief) -> list[dict]:
    return brief.notices.repository.notices(20)[0]


def test_sent_once_a_day_when_something_is_wrong(brief) -> None:
    assert brief.describe() == {"on": False, "at": "08:30", "skipQuiet": True}
    brief.run_due()
    brief.save(True, "08:30", True)
    brief.run_due()
    assert sent(brief) == []
    brief.time += timedelta(minutes=31)
    # 没事时不发。
    brief.run_due()
    assert sent(brief) == []
    Komari.result = [node("香港", 191 * GB), node("东京", 50 * GB, online=False)]
    brief.hub.alerts.check(brief.hub.repository.service(brief.komari), [node("香港", 0), node("东京", 0)])
    brief.hub.alerts.clock = lambda: __import__("time").time() + 60
    brief.hub.alerts.check(brief.hub.repository.service(brief.komari), Komari.result)
    brief.hub.alerts.clock = lambda: __import__("time").time() + 240
    brief.hub.alerts.check(brief.hub.repository.service(brief.komari), Komari.result)
    before = len(sent(brief))
    brief.run_due()
    assert len(sent(brief)) == before
    brief.time += timedelta(days=1)
    brief.hub.cache.clear()
    brief.run_due()
    brief.run_due()
    rows = sent(brief)
    assert len(rows) == before + 1 and rows[0]["title"] == "今天有 1 件事要处理"
    assert rows[0]["body"] == "东京 离线\n1 / 2 在线 · 近一天流量 91 GB · 4 封未读" and rows[0]["alert"] == 0
    assert brief.notices.push.sent[-1]["about"] == {"type": "brief"}


def test_traffic_is_only_compared_with_yesterday(brief) -> None:
    brief.build()
    Komari.result = [node("香港", 150 * GB)]
    brief.hub.cache.clear()
    brief.time += timedelta(days=3)
    assert "流量" not in str(brief.build())


def test_late_start_makes_up_but_not_too_late(brief) -> None:
    brief.save(True, "08:30", False)
    brief.time = brief.time.replace(hour=11)
    brief.run_due()
    assert [row["title"] for row in sent(brief)] == ["今天没有要处理的事"]
    brief.time = brief.time.replace(hour=20) + timedelta(days=1)
    brief.run_due()
    assert len(sent(brief)) == 1
    # 改到今天已经过去的时间，从明天开始。
    brief.time = brief.time.replace(hour=9) + timedelta(days=1)
    brief.save(True, "08:45", False)
    brief.run_due()
    assert len(sent(brief)) == 1


def test_only_added_modules_and_nothing_ignored(brief) -> None:
    Mail.unread = 9
    Komari.result = KomariError("Komari 响应超时")
    assert brief.build()[0:2] == ("今天有 2 件事要处理", ["Komari 连不上", "磁盘快满了", "9 封未读"])
    brief.settings.store("phone.layout", {"ignored": [f"down:{brief.komari}:lost", f"issue:{brief.mail}:full"]})
    assert brief.build() == ("今天没有要处理的事", ["9 封未读"], False)
    brief.hub.delete(brief.mail)
    assert brief.build() == ("今天没有要处理的事", [], False)


def test_long_list_is_cut(brief) -> None:
    for index in range(8):
        brief.hub.repository.add_service("komari", f"K{index}", "https://k.example.com", "")
    Komari.result = KomariError("x")
    title, lines, busy = brief.build()
    assert title == "今天有 9 件事要处理" and busy and lines[6] == "还有 3 件" and len(lines) == 8


def test_endpoints(test_client, brief, monkeypatch) -> None:
    import app.api.phone as api

    monkeypatch.setattr(api, "brief_service", brief)
    assert test_client.put("/api/brief", json={"on": True, "at": "25:00"}).status_code == 422
    assert test_client.put("/api/brief", json={"on": True, "at": "07:05", "skipQuiet": False}).json() == {"on": True, "at": "07:05", "skipQuiet": False}
    assert test_client.post("/api/brief/test").json() == {"success": True} and len(sent(brief)) == 1
    assert test_client.get("/api/phone").json() == {"layout": None}
    assert test_client.put("/api/phone", json={"layout": {"order": ["a"]}}).json() == {"success": True}
    assert test_client.get("/api/phone").json() == {"layout": {"order": ["a"]}}
    assert test_client.put("/api/phone", json={"zone": "../etc/passwd"}).status_code == 400
