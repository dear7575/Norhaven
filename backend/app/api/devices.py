import logging
from typing import Any

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field

from app.db.device_repository import device_repository
from app.services.sse import sse_hub
from app.services.web_push import web_push_service


router = APIRouter(prefix="/api/devices", tags=["devices"])
logger = logging.getLogger(__name__)


class DeviceLogin(BaseModel):
    """手机登录；pushId 是旧版 App 已经登记的推送。"""

    name: str = Field(min_length=1, max_length=60)
    pushId: str = Field(default="", max_length=64)


class DeviceName(BaseModel):
    """修改名称。"""

    name: str = Field(min_length=1, max_length=60)


def _current(request: Request) -> str:
    return getattr(request.state, "device", "")


@router.post("")
def add_device(body: DeviceLogin, request: Request) -> dict[str, str]:
    """用后台密码登录一台手机，返回它自己的 Token；以后不再需要密码。"""

    if _current(request):
        raise HTTPException(status_code=400, detail="登录新手机需要后台密码")
    found = device_repository.add(body.name.strip() or "未命名手机")
    if body.pushId:
        web_push_service.repository.link(body.pushId, found["id"])
    logger.info("手机已登录：device=%s", found["id"])
    return found


@router.get("")
def list_devices(request: Request) -> dict[str, Any]:
    """列出登录过的手机；others 是旧版 App 登记的推送，不知道属于哪台手机。"""

    pushes = web_push_service.repository.list()
    by_device = {push["device"]: push for push in pushes if push["device"]}
    current = _current(request)
    items = [
        {
            "id": row["id"], "name": row["name"], "current": row["id"] == current, "lastAt": row["last_at"], "createdAt": row["created_at"],
            "pushId": by_device.get(row["id"], {}).get("id"), "lastSentAt": by_device.get(row["id"], {}).get("last_sent_at"),
        }
        for row in device_repository.list()
    ]
    known = {item["id"] for item in items}
    others = [{"id": push["id"], "name": push["label"], "createdAt": push["created_at"], "lastSentAt": push["last_sent_at"]} for push in pushes if push["device"] not in known]
    return {"items": sorted(items, key=lambda item: not item["current"]), "others": others}


@router.patch("/{device_id}")
def rename_device(device_id: str, body: DeviceName) -> dict[str, bool]:
    """修改手机的名称。"""

    device_repository.rename(device_id, body.name.strip() or "未命名手机")
    return {"success": True}


def _remove(device_id: str) -> None:
    device_repository.delete(device_id)
    web_push_service.repository.delete_of(device_id)
    # 正连着的也要断开，不能等它自己下次重连。
    sse_hub.close(device_id)
    logger.info("手机已退出：device=%s", device_id)


@router.delete("/{device_id}")
def remove_device(device_id: str, request: Request) -> dict[str, bool]:
    """退出一台手机；编号为 current 时是正在使用的这台，others 是除它以外的全部。"""

    current = _current(request)
    if device_id == "others":
        for row in device_repository.list():
            if row["id"] != current:
                _remove(row["id"])
        for push in web_push_service.repository.list():
            if not push["device"]:
                web_push_service.repository.delete(push["id"])
    elif device_id != "current":
        _remove(device_id)
    elif current:
        _remove(current)
    return {"success": True}
