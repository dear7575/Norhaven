"""模块自己的图标：检查收到的图片，以及从网站上取图标。"""

import base64
import binascii
import hashlib
import html
import re
import time
from collections.abc import Callable
from urllib.parse import urljoin, urlsplit

import httpx

from app.services.sites import tidy_address


TIMEOUT_SECONDS = 8.0
# 找图标最多花这么久，网站慢时不让 App 一直等。
TOTAL_SECONDS = 20.0
MOST_BYTES = 1024 * 1024
# App 存上来的已经缩小过。
PICTURE_BYTES = 96 * 1024
TRIES = 6
PNG = b"\x89PNG\r\n\x1a\n"
LINK = re.compile(r"<link\b[^>]*>", re.I)
ATTRIBUTE = re.compile(r"""([a-z-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""", re.I)


class PictureError(ValueError):
    """图片不能用，内容可以直接显示给用户。"""


def read_picture(encoded: str) -> tuple[str, bytes]:
    """检查 App 传来的图片，返回编号和内容；内容相同编号就相同。"""

    try:
        raw = base64.b64decode(encoded, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise PictureError("图片格式不正确") from exc
    if not raw.startswith(PNG):
        raise PictureError("图片格式不正确")
    if len(raw) > PICTURE_BYTES:
        raise PictureError("图片太大")
    return hashlib.sha256(raw).hexdigest()[:16], raw


def is_image(raw: bytes) -> bool:
    """是不是安卓能打开的图片；只看内容，网站写的类型不一定对。"""

    return raw.startswith((PNG, b"\xff\xd8\xff", b"GIF8", b"\x00\x00\x01\x00")) or (raw[:4] == b"RIFF" and raw[8:12] == b"WEBP")


def icon_links(page: str, base: str) -> list[str]:
    """网页里写明的图标，大的在前；手机打不开的 SVG 不要。"""

    found: list[tuple[int, str]] = []
    for tag in LINK.findall(page):
        values = {name.lower(): html.unescape(a or b or c) for name, a, b, c in ATTRIBUTE.findall(tag)}
        rel, href = values.get("rel", "").lower().split(), values.get("href", "").strip()
        touch = any(one.startswith("apple-touch-icon") for one in rel)
        if not href or not (touch or "icon" in rel) or "svg" in values.get("type", "") or urlsplit(href).path.lower().endswith(".svg"):
            continue
        sizes = [int(one) for one in re.findall(r"(\d+)x\d+", values.get("sizes", "").lower())]
        found.append((max(sizes, default=180 if touch else 16), urljoin(base, href)))
    return [link for _, link in sorted(found, key=lambda one: -one[0]) if urlsplit(link).scheme in {"http", "https"}]


def _get(client: httpx.Client, url: str, until: float) -> tuple[str, bytes]:
    with client.stream("GET", url) as response:
        response.raise_for_status()
        content = bytearray()
        for chunk in response.iter_bytes():
            content += chunk
            if len(content) > MOST_BYTES or time.monotonic() > until:
                break
        return str(response.url), bytes(content)


def site_icon(address: str, client_factory: Callable[..., httpx.Client] = httpx.Client) -> bytes:
    """取一个网站的图标：先看网页里写明的，再试常见的位置。"""

    url = tidy_address(address)
    if urlsplit(url).scheme not in {"http", "https"}:
        url = f"http://{urlsplit(url).netloc}"
    until = time.monotonic() + TOTAL_SECONDS
    # 可能在内网，不走代理。
    with client_factory(timeout=TIMEOUT_SECONDS, follow_redirects=True, trust_env=False, headers={"user-agent": "Mozilla/5.0 (Norhaven)"}) as client:
        reached, links = url, []
        try:
            reached, raw = _get(client, url, until)
            # 给的就是一张图片的地址。
            if is_image(raw) and len(raw) <= MOST_BYTES:
                return raw
            page = raw.decode("utf-8", "replace")
            base = re.search(r"""<base\b[^>]*href\s*=\s*["']([^"']+)""", page, re.I)
            links = icon_links(page, urljoin(reached, html.unescape(base.group(1))) if base else reached)
        except httpx.HTTPStatusError as exc:
            # 首页要登录的网站，图标多半还能取到。
            reached = str(exc.response.url)
        except httpx.ConnectError as exc:
            raise PictureError("服务器连不上这个网站") from exc
        except (httpx.HTTPError, httpx.InvalidURL, UnicodeError) as exc:
            raise PictureError("这个网站没有正常返回内容") from exc
        usual = [urljoin(reached, path) for path in ("/apple-touch-icon.png", "/favicon.png", "/favicon.ico")]
        for link in list(dict.fromkeys(links[: TRIES - len(usual)] + usual)):
            if time.monotonic() > until:
                break
            try:
                _, raw = _get(client, link, until)
            except (httpx.HTTPError, httpx.InvalidURL, UnicodeError):
                continue
            if is_image(raw) and len(raw) <= MOST_BYTES:
                return raw
    raise PictureError("这个网站没有能用的图标，可以从相册选一张")
