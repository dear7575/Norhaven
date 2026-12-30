from typing import Any

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import PlainTextResponse
from pydantic import BaseModel, Field, field_validator

from app.services.watchdog import SCRIPT, watchdog


router = APIRouter(tags=["watch"])


class WatcherBody(BaseModel):
    """添加检查的机器。"""

    name: str = Field(min_length=1, max_length=40)

    @field_validator("name")
    @classmethod
    def trim_name(cls, value: str) -> str:
        """名称不能只有空格。"""

        if not value.strip():
            raise ValueError("请填写名称")
        return value.strip()


@router.get("/api/watchers")
def list_watchers() -> dict[str, Any]:
    """列出检查的机器；phones 为能收到这种提醒的手机数量。"""

    return {"items": watchdog.list(), "phones": len(watchdog.push.repository.list())}


@router.post("/api/watchers")
def add_watcher(body: WatcherBody) -> dict[str, str]:
    """添加一台机器，返回只显示一次的 Token。"""

    return watchdog.add(body.name)


@router.delete("/api/watchers/{watcher_id}")
def remove_watcher(watcher_id: str) -> dict[str, bool]:
    """移除一台机器。"""

    watchdog.remove(watcher_id)
    return {"success": True}


@router.post("/api/watchers/{watcher_id}/test")
def test_watcher(watcher_id: str) -> dict[str, bool]:
    """让它下次来检查时发一条试试。"""

    try:
        watchdog.test(watcher_id)
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"success": True}


# ---------- 检查的机器调用，只认它自己的 Token ----------


def _watcher(request: Request) -> dict[str, Any]:
    found = watchdog.find(request.headers.get("x-watch-token", ""))
    if not found:
        raise HTTPException(status_code=401, detail="Token 不正确")
    return found


@router.get("/api/watch/install")
def get_script(request: Request) -> PlainTextResponse:
    """安装和检查用的脚本，里面没有地址和 Token。"""

    _watcher(request)
    return PlainTextResponse(SCRIPT.read_text(encoding="utf-8"))


@router.get("/api/watch/pack")
def get_pack(request: Request, down: int = 0) -> PlainTextResponse:
    """报到，并取走准备好的提醒。"""

    content, testing = watchdog.visit(_watcher(request), max(0, min(down, 366 * 86400)))
    return PlainTextResponse(content, headers={"x-watch-test": "1"} if testing else {})
