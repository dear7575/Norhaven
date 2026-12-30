import logging
from pathlib import Path
from typing import Any

from fastapi import APIRouter, HTTPException
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse, Response, StreamingResponse

from app import __version__
from app.services.app_update import app_update_service
from app.services.network_settings import (
    NetworkSettings,
    NetworkSettingsUpdate,
    network_settings_service,
)
from app.services.outside import ServiceError

router = APIRouter(tags=["system"])
logger = logging.getLogger(__name__)
APK_TYPE = "application/vnd.android.package-archive"


@router.get("/api/server")
def get_server() -> dict[str, str]:
    """App 登录时用来确认连上的是 Norhaven，以及它的版本。"""

    return {"name": "Norhaven", "version": __version__}


@router.get("/api/app/releases")
def list_app_releases(fresh: bool = False) -> dict[str, Any]:
    """App 发布过的版本和服务器自己的版本；查不到时说明原因，服务器的版本照样返回。"""

    try:
        return {"server": __version__, "items": app_update_service.releases(fresh), "error": None}
    except ServiceError as exc:
        return {"server": __version__, "items": [], "error": str(exc)}


@router.get("/api/app/releases/{version}/apk")
async def download_app(version: str) -> Response:
    """转发一个版本的安装包，取过的直接发存好的文件。"""

    try:
        item, source = await run_in_threadpool(app_update_service.package, version)
        if isinstance(source, Path):
            return FileResponse(source, media_type=APK_TYPE)
        await source.started()
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="没有这个版本") from exc
    except ServiceError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    return StreamingResponse(source.read(), media_type=APK_TYPE, headers={"content-length": str(item["size"])})


@router.get("/api/system/network-settings", response_model=NetworkSettings, response_model_by_alias=True)
def get_system_network_settings() -> NetworkSettings:
    """读取系统网络设置。"""

    return network_settings_service.get()


@router.put("/api/system/network-settings", response_model=NetworkSettings, response_model_by_alias=True)
def update_system_network_settings(body: NetworkSettingsUpdate) -> NetworkSettings:
    """更新系统网络设置。"""

    logger.info("API 更新系统网络设置：hasProxy=%s timeoutMs=%s", bool(body.proxy_url), body.timeout_ms)
    return network_settings_service.save(body)
