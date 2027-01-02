import base64

import httpx
import pytest

from app.db.hub_repository import service_source_id
from app.services.pictures import PictureError, icon_links, read_picture, site_icon
from tests.test_backup import dav, fill, make  # noqa: F401
from tests.test_hub import inbound, notices  # noqa: F401


PNG = b"\x89PNG\r\n\x1a\n" + b"a" * 40
ICO = b"\x00\x00\x01\x00" + b"b" * 40


def encoded(raw: bytes) -> str:
    return base64.b64encode(raw).decode()


def web(pages: dict[str, httpx.Response | Exception], asked: list[str] | None = None):
    """只有 [pages] 里这些地址的网站。"""

    def answer(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        if asked is not None:
            asked.append(url)
        found = pages.get(url, httpx.Response(404))
        if isinstance(found, Exception):
            raise found
        return found

    return lambda **options: httpx.Client(transport=httpx.MockTransport(answer), **{key: value for key, value in options.items() if key != "trust_env"})


def test_biggest_icon_first() -> None:
    page = """<link rel="stylesheet" href="/a.css"><link rel='icon' sizes="32x32" href='/small.png'><link rel="icon" type="image/svg+xml" href="/logo">
    <LINK REL="shortcut icon" href=favicon.ico><link rel="apple-touch-icon" href="//cdn.example.com/touch.png?a=1&amp;b=2"><link rel="icon" href="/x.svg?v=1">
    <link rel="icon" sizes="192x192" href="big.png"><link rel="icon" href="data:image/png;base64,AAAA"><link rel="mask-icon" href="/mask.png">"""
    assert icon_links(page, "https://example.com/app/") == [
        "https://example.com/app/big.png", "https://cdn.example.com/touch.png?a=1&b=2", "https://example.com/small.png", "https://example.com/app/favicon.ico",
    ]


def test_site_icon_is_found() -> None:
    page = httpx.Response(200, text='<link rel="icon" href="/gone.png"><link rel="icon" href="/page.png">')
    # 写明的打不开，或者给的是网页，接着试下一个。
    pages = {"https://example.com": page, "https://example.com/page.png": httpx.Response(200, text="<html>"), "https://example.com/favicon.ico": httpx.Response(200, content=ICO)}
    assert site_icon("example.com", web(pages)) == ICO
    # 跳转后按最后的地址找。
    moved = {"https://example.com": httpx.Response(302, headers={"location": "https://www.example.com/home"}), "https://www.example.com/home": httpx.Response(200, text="<html>"),
             "https://www.example.com/apple-touch-icon.png": httpx.Response(200, content=PNG)}
    assert site_icon("https://example.com", web(moved)) == PNG
    # 首页要登录，图标还能取到；给的是图片地址就直接用。
    assert site_icon("https://a.example.com", web({"https://a.example.com": httpx.Response(401), "https://a.example.com/favicon.png": httpx.Response(200, content=PNG)})) == PNG
    assert site_icon("https://example.com/logo.png", web({"https://example.com/logo.png": httpx.Response(200, content=PNG)})) == PNG
    # 只写了主机和端口的，按网页打开。
    assert site_icon("nas.example.com:5000", web({"http://nas.example.com:5000": httpx.Response(200, content=PNG)})) == PNG


def test_site_without_icon() -> None:
    asked: list[str] = []
    with pytest.raises(PictureError, match="没有能用的图标"):
        site_icon("https://example.com", web({"https://example.com": httpx.Response(200, text="".join(f'<link rel="icon" href="/{n}.png">' for n in range(50)))}, asked))
    assert len(asked) == 7
    with pytest.raises(PictureError, match="连不上"):
        site_icon("https://example.com", web({"https://example.com": httpx.ConnectError("x")}))
    with pytest.raises(ValueError, match="地址格式"):
        site_icon("https://user:secret@example.com", web({}))
    # 太大的图标不要。
    with pytest.raises(PictureError):
        site_icon("https://example.com", web({"https://example.com": httpx.Response(200, text=""), "https://example.com/favicon.ico": httpx.Response(200, content=ICO + b"x" * 1024 * 1024)}))


def test_only_small_png_is_kept() -> None:
    assert read_picture(encoded(PNG)) == read_picture(encoded(PNG)) and read_picture(encoded(PNG))[0] != read_picture(encoded(PNG + b"1"))[0]
    for wrong in ("不是图片", encoded(ICO), encoded(b"<svg>"), encoded(PNG + b"a" * 100_000)):
        with pytest.raises(PictureError):
            read_picture(wrong)


def test_emoji_picture_and_own_colour(test_client, inbound, notices, monkeypatch) -> None:
    source = test_client.post("/api/notice-sources", json={"name": "备份脚本"}).json()
    url = f"/api/notice-sources/{source['id']}"
    assert source["pictures"] is True and test_client.get(f"{url}/picture").status_code == 404
    for emoji in ("🐳", "👨‍👩‍👧‍👦", "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "☎️"):
        assert test_client.patch(url, json={"icon": f"emoji:{emoji}", "hue": "#0b7f78"}).json()["icon"] == f"emoji:{emoji}"
    for wrong in ({"icon": "emoji:"}, {"icon": "emoji:a b"}, {"icon": "emoji:<b>"}, {"icon": "image:abc"}, {"hue": "#0B7F7"}, {"hue": "#red"}):
        assert test_client.patch(url, json=wrong).status_code == 422
    assert test_client.patch(url, json={"picture": encoded(ICO)}).status_code == 400

    saved = test_client.patch(url, json={"picture": encoded(PNG), "hue": ""}).json()
    got = test_client.get(f"{url}/picture")
    assert saved["icon"] == f"image:{read_picture(encoded(PNG))[0]}" and got.content == PNG and got.headers["content-type"] == "image/png"
    # 只改别的设置，图片还在；换成别的图标就删掉。
    assert test_client.patch(url, json={"level": "list"}).json()["icon"] == saved["icon"] and test_client.get(f"{url}/picture").status_code == 200
    test_client.patch(url, json={"icon": "car"})
    assert test_client.get(f"{url}/picture").status_code == 404

    asked = []
    monkeypatch.setattr("app.api.notices.site_icon", lambda address: asked.append(address) or ICO)
    assert test_client.post(f"{url}/site-icon", json={}).status_code == 400
    assert test_client.post(f"{url}/site-icon", json={"url": "example.com"}).json() == {"picture": encoded(ICO)}
    # 服务不用填，取它自己的。
    service = notices.repository.add_service("komari", "Komari", "https://status.example.com", "")
    own = f"/api/notice-sources/{service_source_id(service)}"
    assert test_client.post(f"{own}/site-icon", json={}).status_code == 200 and asked == ["example.com", "https://status.example.com"]
    test_client.patch(own, json={"picture": encoded(PNG)})
    notices.repository.delete_service(service)
    assert notices.repository.picture(service_source_id(service)) is None


def test_pictures_are_backed_up(make, dav) -> None:  # noqa: F811
    old, new = make("old"), make("new")
    fill(old)
    chosen = old.repository.sources()[0]["id"]
    old.repository.set_picture(chosen, "abc", encoded(PNG))
    old.repository.update_source(chosen, {"icon": "image:abc"})
    old.save(True, "my backup password")
    old.save_dav("https://nas.example.com/dav", "backup", "p@ss", "备份", 2)
    old.run()
    new.restore(next(iter(dav.files.values())), "my backup password")
    assert new.repository.source(chosen)["icon"] == "image:abc" and new.repository.picture(chosen) == encoded(PNG)
