"""提问时带的文件：图片和 PDF 原样发给模型，其他的转成文字。只临时放着，过几小时就删。"""

import re
import secrets
import shutil
import tempfile
import threading
import time
import zipfile
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from xml.etree import ElementTree

from app.services.model_client import Attached


MAX_FILE_BYTES = 20 * 1024 * 1024
MAX_TOTAL_BYTES = 300 * 1024 * 1024
KEEP_SECONDS = 3 * 3600
MAX_TEXT = 200_000
# 解压以后的上限，避免很小的压缩包解出很大的内容。
MAX_UNPACKED = 60 * 1024 * 1024
IMAGES = ((b"\xff\xd8\xff", "image/jpeg"), (b"\x89PNG\r\n\x1a\n", "image/png"), (b"GIF8", "image/gif"))
_WORD = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
_SHEET = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
_DRAW = "{http://schemas.openxmlformats.org/drawingml/2006/main}"


def _image(content: bytes) -> str | None:
    if content[:4] == b"RIFF" and content[8:12] == b"WEBP":
        return "image/webp"
    return next((media for lead, media in IMAGES if content.startswith(lead)), None)


def _xml(package: zipfile.ZipFile, name: str) -> ElementTree.Element | None:
    if name not in package.namelist():
        return None
    content = package.read(name)
    if b"<!DOCTYPE" in content[:2000] or b"<!ENTITY" in content[:2000]:
        raise ValueError("这个文件读不了")
    return ElementTree.fromstring(content)


def _order(name: str) -> int:
    return int((re.findall(r"\d+", name) or ["0"])[-1])


def _docx(package: zipfile.ZipFile) -> str:
    root = _xml(package, "word/document.xml")
    lines = []
    for paragraph in root.iter(f"{_WORD}p") if root is not None else ():
        parts = []
        for node in paragraph.iter():
            if node.tag == f"{_WORD}t":
                parts.append(node.text or "")
            elif node.tag in {f"{_WORD}tab", f"{_WORD}br"}:
                parts.append("\t" if node.tag.endswith("tab") else "\n")
        lines.append("".join(parts))
    return "\n".join(lines)


def _xlsx(package: zipfile.ZipFile) -> str:
    shared = _xml(package, "xl/sharedStrings.xml")
    words = ["".join(node.text or "" for node in item.iter(f"{_SHEET}t")) for item in shared.iter(f"{_SHEET}si")] if shared is not None else []
    book = _xml(package, "xl/workbook.xml")
    titles = [sheet.get("name") or "" for sheet in book.iter(f"{_SHEET}sheet")] if book is not None else []
    lines: list[str] = []
    names = sorted((name for name in package.namelist() if re.fullmatch(r"xl/worksheets/sheet\d+\.xml", name)), key=_order)
    for index, name in enumerate(names):
        lines.append(f"【{titles[index] if index < len(titles) else index + 1}】")
        for row in _xml(package, name).iter(f"{_SHEET}row"):
            cells: list[str] = []
            for cell in row.iter(f"{_SHEET}c"):
                # 空的格子不写在文件里，按列号补上。
                letters = re.sub(r"\d", "", cell.get("r") or "")
                column = 0
                for letter in letters:
                    column = column * 26 + ord(letter) - 64
                cells += [""] * (min(column, 200) - 1 - len(cells))
                value = cell.findtext(f"{_SHEET}v") or ""
                if cell.get("t") == "s" and value.isdigit() and int(value) < len(words):
                    value = words[int(value)]
                elif cell.get("t") == "inlineStr":
                    value = "".join(node.text or "" for node in cell.iter(f"{_SHEET}t"))
                cells.append(value.replace("\n", " "))
            if any(cells):
                lines.append("\t".join(cells))
    return "\n".join(lines)


def _pptx(package: zipfile.ZipFile) -> str:
    pages = sorted((name for name in package.namelist() if re.fullmatch(r"ppt/slides/slide\d+\.xml", name)), key=_order)
    return "\n\n".join(
        f"【第 {index} 页】\n" + "\n".join("".join(node.text or "" for node in line.iter(f"{_DRAW}t")) for line in _xml(package, name).iter(f"{_DRAW}p")) for index, name in enumerate(pages, 1)
    )


def _office(path: Path) -> str | None:
    """取出文档、表格和幻灯片里的文字；不是这几种时为空。"""

    try:
        with zipfile.ZipFile(path) as package:
            if sum(item.file_size for item in package.infolist()) > MAX_UNPACKED:
                raise ValueError("这个文件太大了")
            names = set(package.namelist())
            for mark, read in (("word/document.xml", _docx), ("xl/workbook.xml", _xlsx), ("ppt/presentation.xml", _pptx)):
                if mark in names:
                    return read(package)
    except (zipfile.BadZipFile, ElementTree.ParseError, NotImplementedError, RuntimeError, OSError) as exc:
        raise ValueError("这个文件读不了，可能损坏或者加了密码") from exc
    return None


def _plain(content: bytes) -> str | None:
    """文本和代码；像是二进制的为空。"""

    if content.startswith((b"\xff\xfe", b"\xfe\xff")):
        return content.decode("utf-16", "replace")
    if b"\0" in content[:8000]:
        return None
    for encoding in ("utf-8-sig", "gb18030"):
        try:
            return content.decode(encoding)
        except UnicodeDecodeError:
            continue
    return None


@dataclass
class Stored:
    """临时放着的一个文件。"""

    id: str
    name: str
    kind: str
    media: str
    size: int
    at: float
    path: Path
    text: str = ""
    cut: bool = False

    def public(self) -> dict[str, Any]:
        """告诉 App 的内容。"""

        return {"id": self.id, "name": self.name, "kind": self.kind, "size": self.size, "cut": self.cut}


class FileStore:
    """临时放着要发给模型的文件。"""

    def __init__(self, folder: Path | None = None, clock: Callable[[], float] = time.time) -> None:
        """初始化；上次运行留下的先清掉。"""

        self.folder = folder or Path(tempfile.gettempdir()) / "norhaven-assistant"
        self.clock = clock
        self.items: dict[str, Stored] = {}
        self.lock = threading.Lock()
        shutil.rmtree(self.folder, ignore_errors=True)

    def _clean(self) -> None:
        now, total = self.clock(), 0
        for item in sorted(self.items.values(), key=lambda one: one.at, reverse=True):
            total += item.size
            if now - item.at > KEEP_SECONDS or total > MAX_TOTAL_BYTES:
                item.path.unlink(missing_ok=True)
                del self.items[item.id]

    def add(self, name: str, content: bytes) -> Stored:
        """放一个文件；认不出内容的不收。"""

        if not content:
            raise ValueError("这个文件是空的")
        if len(content) > MAX_FILE_BYTES:
            raise ValueError(f"一个文件最大 {MAX_FILE_BYTES // 1024 // 1024} MB")
        name = re.sub(r"[\x00-\x1f\x7f/\\]", "", name).strip()[-120:] or "文件"
        file_id = secrets.token_urlsafe(12)
        self.folder.mkdir(parents=True, exist_ok=True)
        path = self.folder / file_id
        path.write_bytes(content)
        try:
            kind, media, text = self._look(path, content)
        except ValueError:
            path.unlink(missing_ok=True)
            raise
        item = Stored(file_id, name, kind, media, len(content), self.clock(), path, text[:MAX_TEXT], len(text) > MAX_TEXT)
        with self.lock:
            self.items[file_id] = item
            self._clean()
        return item

    @staticmethod
    def _look(path: Path, content: bytes) -> tuple[str, str, str]:
        if media := _image(content):
            return "image", media, ""
        if b"%PDF-" in content[:1024]:
            return "pdf", "application/pdf", ""
        found = _office(path) if content.startswith(b"PK") else _plain(content)
        if found is None:
            raise ValueError("这种文件现在读不了")
        if not found.strip():
            raise ValueError("这个文件里没有文字")
        return "text", "text/plain", found

    def get(self, file_id: str) -> Stored:
        """取一个文件；过期的要重新传。"""

        with self.lock:
            self._clean()
            item = self.items.get(file_id)
        if not item:
            raise LookupError("文件已过期，请重新添加")
        return item

    def attach(self, ids: list[str]) -> tuple[str, list[Attached]]:
        """要一起发的内容：文字类的写进问题里，图片和 PDF 单独带上。"""

        words, files = [], []
        for item in (self.get(file_id) for file_id in ids):
            if item.kind == "text":
                note = "（太长，只有前面一部分）" if item.cut else ""
                words.append(f"<文件 名称=\"{item.name}\">{note}\n{item.text}\n</文件>")
            else:
                files.append(Attached(item.kind, item.name, item.media, item.path.read_bytes()))
        return "\n\n".join(words), files
