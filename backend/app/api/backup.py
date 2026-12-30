import base64
import binascii
from typing import Any, Literal

from fastapi import APIRouter, HTTPException, Response
from pydantic import BaseModel, Field

from app.services.backup import MAX_BYTES, BackupError, backup_service
from app.services.webdav import WebDavError


router = APIRouter(prefix="/api/backup", tags=["backup"])


class BackupBody(BaseModel):
    """修改备份设置，未带的项不变。"""

    auto: bool | None = None
    password: str | None = Field(default=None, max_length=200)


class DavBody(BaseModel):
    """WebDAV 的地址和账号；修改时不带密码表示用原来的。"""

    url: str = Field(min_length=1, max_length=500)
    user: str = Field(default="", max_length=200)
    password: str | None = Field(default=None, max_length=500)
    folder: str = Field(default="norhaven", max_length=200)
    keep: int = Field(default=30, ge=1, le=365)


class RestoreBody(BaseModel):
    """恢复一份备份；从手机恢复时带上文件内容。"""

    place: Literal["server", "dav", "file"]
    name: str = Field(default="", max_length=200)
    content: str = Field(default="", max_length=MAX_BYTES * 4 // 3 + 4)
    password: str = Field(min_length=1, max_length=200)


def _run(action) -> Any:
    try:
        return action()
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except (ValueError, BackupError) as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except WebDavError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@router.get("")
def get_backup() -> dict[str, Any]:
    """读取备份设置和上次的结果。"""

    return backup_service.describe()


@router.put("")
def save_backup(body: BackupBody) -> dict[str, Any]:
    """修改自动备份和备份密码。"""

    return _run(lambda: backup_service.save(body.auto, body.password))


@router.put("/dav")
def save_dav(body: DavBody) -> dict[str, Any]:
    """检查并保存 WebDAV。"""

    return _run(lambda: backup_service.save_dav(body.url, body.user, body.password, body.folder, body.keep))


@router.delete("/dav")
def remove_dav() -> dict[str, Any]:
    """不再使用 WebDAV。"""

    return backup_service.remove_dav()


@router.post("/run")
def run_backup() -> dict[str, Any]:
    """马上备份一次。"""

    return _run(backup_service.run)


@router.get("/files")
def list_files(place: Literal["server", "dav"]) -> dict[str, Any]:
    """列出备份。"""

    return {"items": _run(lambda: backup_service.files(place))}


@router.get("/export")
def export_backup() -> Response:
    """生成一份备份，由手机保存。"""

    name, content = _run(backup_service.export)
    return Response(content, media_type="application/octet-stream", headers={"content-disposition": f'attachment; filename="{name}"'})


@router.post("/restore")
def restore_backup(body: RestoreBody) -> dict[str, int]:
    """恢复一份备份，替换现在的模块、脚本和设置。"""

    if body.place != "file":
        return _run(lambda: backup_service.restore_from(body.place, body.name, body.password))
    try:
        raw = base64.b64decode(body.content, validate=True)
    except binascii.Error as exc:
        raise HTTPException(status_code=400, detail="这不是 Norhaven 的备份文件") from exc
    return _run(lambda: backup_service.restore(raw, body.password))
