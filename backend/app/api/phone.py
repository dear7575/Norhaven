import json
import re
from typing import Any
from zoneinfo import ZoneInfo

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from app.services.brief import LAYOUT_KEY, brief_service
from app.services.clock import ZONE_KEY


router = APIRouter(tags=["phone"])
MAX_LAYOUT = 64 * 1024


class PhoneBody(BaseModel):
    """手机所在的时区，以及看板布局这类只存在手机里的设置，放进备份里用。"""

    zone: str = Field(default="", max_length=60)
    layout: dict[str, Any] | None = None


class BriefBody(BaseModel):
    """每日简报的设置。"""

    on: bool
    at: str = Field(pattern=r"^([01]\d|2[0-3]):[0-5]\d$")
    skipQuiet: bool = True


@router.get("/api/phone")
def get_phone() -> dict[str, Any]:
    """读取保存过的手机设置，恢复备份后使用。"""

    return {"layout": brief_service.settings.load(LAYOUT_KEY)}


@router.put("/api/phone")
def save_phone(body: PhoneBody) -> dict[str, bool]:
    """保存手机的时区和设置。"""

    if body.zone:
        try:
            ZoneInfo(body.zone if re.fullmatch(r"[\w+\-/]+", body.zone) else "")
        except (ValueError, OSError, KeyError) as exc:
            raise HTTPException(status_code=400, detail="没有这个时区") from exc
        brief_service.settings.set(ZONE_KEY, body.zone)
    if body.layout is not None:
        if len(json.dumps(body.layout)) > MAX_LAYOUT:
            raise HTTPException(status_code=413, detail="内容太大")
        brief_service.settings.store(LAYOUT_KEY, body.layout)
    return {"success": True}


@router.get("/api/brief")
def get_brief() -> dict[str, Any]:
    """读取每日简报的设置。"""

    return brief_service.describe()


@router.put("/api/brief")
def save_brief(body: BriefBody) -> dict[str, Any]:
    """修改每日简报的设置。"""

    return brief_service.save(body.on, body.at, body.skipQuiet)


@router.post("/api/brief/test")
def test_brief() -> dict[str, bool]:
    """马上发一条看看。"""

    brief_service.send(force=True)
    return {"success": True}
