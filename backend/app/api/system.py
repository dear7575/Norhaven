import logging

from fastapi import APIRouter

from app import __version__
from app.services.network_settings import (
    NetworkSettings,
    NetworkSettingsUpdate,
    network_settings_service,
)

router = APIRouter(tags=["system"])
logger = logging.getLogger(__name__)


@router.get("/api/server")
def get_server() -> dict[str, str]:
    """App 登录时用来确认连上的是 Norhaven，以及它的版本。"""

    return {"name": "Norhaven", "version": __version__}


@router.get("/api/system/network-settings", response_model=NetworkSettings, response_model_by_alias=True)
def get_system_network_settings() -> NetworkSettings:
    """读取系统网络设置。"""

    return network_settings_service.get()


@router.put("/api/system/network-settings", response_model=NetworkSettings, response_model_by_alias=True)
def update_system_network_settings(body: NetworkSettingsUpdate) -> NetworkSettings:
    """更新系统网络设置。"""

    logger.info("API 更新系统网络设置：hasProxy=%s timeoutMs=%s", bool(body.proxy_url), body.timeout_ms)
    return network_settings_service.save(body)
