import hashlib
import re
from pathlib import Path

import httpx
import pytest

from app import __version__
from app.services import app_update
from app.services.app_update import KEEP_SECONDS, RETRY_SECONDS, AppUpdateService, read_notes

ROOT = Path(__file__).resolve().parents[2]
APK = b"apk" * 50_000


def release(version, **changes):
    asset = {"name": f"Norhaven-{version}.apk", "size": len(APK), "digest": "sha256:" + hashlib.sha256(APK).hexdigest()}
    return {"tag_name": f"v{version}", "published_at": "2026-12-30T03:34:05Z", "body": "- 第一条\n- 第二条", "assets": [asset | changes.pop("asset", {})]} | changes


class GitHub:
    def __init__(self, *releases):
        self.releases, self.apk, self.fail, self.seen, self.now = list(releases), APK, None, [], 0.0
        self.service = AppUpdateService(httpx.MockTransport(self.answer), lambda: self.now)

    def answer(self, request):
        self.seen.append(str(request.url))
        if self.fail:
            raise httpx.ConnectError("连不上")
        if request.url.host == "api.github.com":
            return httpx.Response(200, json=self.releases) if isinstance(self.releases, list) else self.releases
        if request.url.host == "github.com":
            return httpx.Response(302, headers={"location": "https://files.example.com/apk"})
        return httpx.Response(200, content=self.apk)


@pytest.fixture
def github(monkeypatch):
    fake = GitHub(release("3.4.0"), release("3.10.0"), release("3.9.0"))
    monkeypatch.setattr("app.api.system.app_update_service", fake.service)
    return fake


def test_lists_newest_first_and_reads_notes(github, test_client):
    body = test_client.get("/api/app/releases").json()
    assert (body["server"], body["error"]) == (__version__, None)
    assert [item["version"] for item in body["items"]] == ["3.10.0", "3.9.0", "3.4.0"]
    assert body["items"][0] == {
        "version": "3.10.0", "publishedAt": "2026-12-30T03:34:05Z", "size": len(APK),
        "sha256": hashlib.sha256(APK).hexdigest(), "notes": ["第一条", "第二条"],
    }


def test_skips_releases_that_cannot_be_installed():
    fake = GitHub(
        release("3.5.0", draft=True), release("3.5.1", prerelease=True), release("3.5.2", asset={"digest": None}),
        release("3.5.3", asset={"name": "别的.apk"}), release("3.5.4", asset={"size": app_update.MAX_APK_BYTES + 1}),
        release("3.5.5", tag_name="v3.5.5-beta"), release("3.5.6", assets=[]), "乱写的", release("3.4.0"),
    )
    assert [item["version"] for item in fake.service.releases()] == ["3.4.0"]


def test_generated_notes_keep_only_titles():
    body = "## What's Changed\n* 走势图（3.4.0） by @someone in https://github.com/x/y/pull/25\n\n**Full Changelog**: https://github.com/x"
    assert read_notes(body) == ["走势图（3.4.0）"]
    assert read_notes(None) == []


def test_asks_github_only_now_and_then(github):
    service = github.service
    service.releases()
    service.releases(fresh=True)
    assert len(github.seen) == 1
    github.now += RETRY_SECONDS
    service.releases()
    assert len(github.seen) == 1
    service.releases(fresh=True)
    assert len(github.seen) == 2
    github.now += KEEP_SECONDS
    service.releases()
    assert len(github.seen) == 3


def test_problem_is_explained_and_retried_later(github, test_client):
    github.fail = True
    body = test_client.get("/api/app/releases").json()
    assert body["server"] == __version__ and body["items"] == [] and "网络代理" in body["error"]
    github.fail = None
    assert test_client.get("/api/app/releases?fresh=true").json()["error"]
    github.now += RETRY_SECONDS
    assert len(test_client.get("/api/app/releases").json()["items"]) == 3
    github.releases = httpx.Response(403, json={"message": "rate limit"})
    github.now += RETRY_SECONDS
    assert "过一会" in test_client.get("/api/app/releases?fresh=true").json()["error"]


def test_passes_the_package_on(github, test_client):
    response = test_client.get("/api/app/releases/3.9.0/apk")
    assert response.status_code == 200 and response.content == APK
    assert response.headers["content-length"] == str(len(APK))
    assert "https://github.com/dear7575/Norhaven/releases/download/v3.9.0/Norhaven-3.9.0.apk" in github.seen


def test_package_problems(github, test_client):
    assert test_client.get("/api/app/releases/1.0.0/apk").status_code == 404
    assert not any("download" in url for url in github.seen)
    github.fail = True
    assert test_client.get("/api/app/releases/3.9.0/apk").status_code == 502


def test_stops_when_package_is_larger_than_promised(github):
    github.apk = APK + b"more" * 100_000
    _, content = github.service.download("3.9.0")
    assert sum(map(len, content)) <= len(APK)


def test_needs_password(github, test_client):
    for path in ("/api/app/releases", "/api/app/releases/3.9.0/apk"):
        assert test_client.get(path, headers={"x-admin-password": "wrong"}).status_code == 401
    assert github.seen == []


def test_current_version_has_notes_everywhere():
    """发布新版本前要写更新说明，几处版本号也要一致。"""

    text = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
    first = re.split(r"^## ", text, flags=re.M)[1]
    assert first.splitlines()[0] == __version__ and read_notes(first)
    assert f'versionName = "{__version__}"' in (ROOT / "android/app/build.gradle.kts").read_text(encoding="utf-8")
    assert f'version = "{__version__}"' in (ROOT / "backend/pyproject.toml").read_text(encoding="utf-8")
