import asyncio
import logging
import sys
import time
from contextlib import asynccontextmanager
from pathlib import Path


if __package__ in {None, ""}:
    backend_root = Path(__file__).resolve().parents[1]
    if str(backend_root) not in sys.path:
        sys.path.insert(0, str(backend_root))

from fastapi import FastAPI, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse
from pydantic import ValidationError

from app import __version__
from app.api.assistant import router as assistant_router
from app.api.backup import router as backup_router
from app.api.docker import router as docker_router
from app.api.devices import router as devices_router
from app.api.events import router as events_router
from app.api.health import router as health_router
from app.api.hub import router as hub_router
from app.api.links import router as links_router
from app.api.notices import is_inbound, router as notices_router, safe_path
from app.api.push import router as push_router
from app.api.rules import router as rules_router
from app.api.system import router as system_router
from app.api.phone import router as phone_router
from app.api.telegram import router as telegram_router
from app.api.watch import router as watch_router
from app.core.auth_guard import LoginRateLimiter, password_matches, require_secure_admin_password
from app.core.config import get_settings
from app.core.logging import configure_logging
from app.db.credential_migration import prepare_stored_credentials
from app.db.device_repository import device_repository
from app.db.settings_repository import settings_repository
from app.services.backup import backup_service
from app.services.brief import brief_service
from app.services.docker import docker_service
from app.services.hub import hub_monitor
from app.services.incidents import incident_service
from app.services.mail_monitor import mail_monitor
from app.services.notices import notice_service
from app.services.rules import rule_service
from app.services.sites import site_monitor
from app.services.watchdog import watchdog
from app.services.web_push import web_push_service


settings = get_settings()
configure_logging(settings.log_level)
logger = logging.getLogger("app.main")


@asynccontextmanager
async def lifespan(_app: FastAPI):
    """管理 API 进程级后台任务生命周期。"""

    try:
        require_secure_admin_password(settings.admin_password)
        prepare_stored_credentials(settings_repository.engine)
    except RuntimeError as exc:
        logger.error("启动失败：%s", exc)
        raise
    web_push_service.start()
    notice_service.start()
    hub_monitor.steps = [docker_service.check, incident_service.refresh, rule_service.check, watchdog.check_quiet, brief_service.run_due, backup_service.run_due]
    notice_service.quiet = rule_service.is_quiet
    rule_service.start(asyncio.get_running_loop())
    hub_monitor.start()
    site_monitor.start()
    incident_service.start()
    mail_monitor.start()
    try:
        yield
    finally:
        mail_monitor.shutdown()
        incident_service.shutdown()
        site_monitor.shutdown()
        hub_monitor.shutdown()
        rule_service.shutdown()
        notice_service.shutdown()
        web_push_service.shutdown()


def create_app() -> FastAPI:
    """创建 FastAPI 应用并注册路由、中间件和异常处理器。"""

    # 接口直接对外，不提供自带的接口文档页面。
    app = FastAPI(title=settings.app_name, version=__version__, lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    login_limiter = LoginRateLimiter()
    app.state.login_limiter = login_limiter
    app.include_router(health_router)
    app.include_router(system_router)
    app.include_router(telegram_router)
    app.include_router(push_router)
    app.include_router(hub_router)
    app.include_router(notices_router)
    app.include_router(events_router)
    app.include_router(devices_router)
    app.include_router(watch_router)
    app.include_router(docker_router)
    app.include_router(phone_router)
    app.include_router(links_router)
    app.include_router(rules_router)
    app.include_router(assistant_router)
    app.include_router(backup_router)

    @app.middleware("http")
    async def admin_authentication(request: Request, call_next):
        """/api/ 路径需要手机自己的 Token，或者后台密码。"""

        token = request.headers.get("x-device-token")
        if token and request.url.path.startswith("/api/") and not is_inbound(request.url.path):
            # Token 是足够长的随机值，不需要限制次数；被退出的手机反复重试也不会连累别人。
            device = await run_in_threadpool(device_repository.find, token)
            if not device:
                return JSONResponse(status_code=401, content={"error": "这台手机已被退出，请重新登录"})
            request.state.device = device
        elif request.url.path.startswith("/api/") and not is_inbound(request.url.path):
            password = request.headers.get("x-admin-password")
            # 经反向代理转发时来源取自 X-Forwarded-For；该头可伪造，由限流器的全局上限兜底。
            forwarded_for = request.headers.get("x-forwarded-for", "").split(",")[0].strip()[:64]
            client_key = forwarded_for or (request.client.host if request.client else "unknown")
            if password and login_limiter.is_blocked(client_key):
                logger.warning("%s %s -> 429 too many failed logins", request.method, request.url.path)
                return JSONResponse(
                    status_code=429,
                    content={"error": "密码错误次数过多，请 5 分钟后再试"},
                    headers={"retry-after": str(login_limiter.WINDOW_SECONDS)},
                )
            if password_matches(password, settings.admin_password):
                login_limiter.record_success(client_key)
            else:
                if password:
                    login_limiter.record_failure(client_key)
                logger.warning("%s %s -> 401 unauthorized", request.method, request.url.path)
                return JSONResponse(status_code=401, content={"error": "unauthorized"})
        return await call_next(request)

    @app.middleware("http")
    async def request_logging(request: Request, call_next):
        """记录请求入口、响应状态和耗时。"""

        started_at = time.perf_counter()
        path = safe_path(request.url.path)
        logger.info("%s %s <- incoming", request.method, path)
        response = await call_next(request)
        elapsed_ms = (time.perf_counter() - started_at) * 1000
        logger.info("%s %s -> %s %.2fms", request.method, path, response.status_code, elapsed_ms)
        return response

    @app.exception_handler(ValidationError)
    async def validation_error_handler(_request: Request, exc: ValidationError):
        """将 Pydantic 校验错误转换为统一 400 响应。"""

        logger.warning("validation error: %s", exc)
        return JSONResponse(
            status_code=400,
            content={"error": "invalid input", "details": exc.errors()}
        )

    @app.exception_handler(HTTPException)
    async def http_error_handler(_request: Request, exc: HTTPException):
        """将 FastAPI HTTPException 转换为统一错误响应。"""

        logger.warning("http error: %s", exc.detail)
        return JSONResponse(
            status_code=exc.status_code,
            content={"error": exc.detail}
        )

    @app.exception_handler(ValueError)
    async def value_error_handler(_request: Request, exc: ValueError):
        """将业务参数错误转换为 JSON 响应。"""

        logger.warning("value error: %s", exc)
        return JSONResponse(
            status_code=500,
            content={"error": str(exc)}
        )

    @app.exception_handler(RuntimeError)
    async def runtime_error_handler(_request: Request, exc: RuntimeError):
        """将外部服务或运行时失败转换为 JSON 响应。"""

        logger.error("runtime error: %s", exc)
        return JSONResponse(
            status_code=500,
            content={"error": str(exc)}
        )

    @app.exception_handler(Exception)
    async def unhandled_error_handler(_request: Request, exc: Exception):
        """兜底捕获未处理异常，避免返回非结构化错误。"""

        logger.exception("unhandled error: %s", exc)
        return JSONResponse(
            status_code=500,
            content={"error": str(exc)}
        )

    return app


app = create_app()


def run_server() -> None:
    """从 IDE 或 python app/main.py 直接启动 FastAPI 开发服务器。"""

    import uvicorn

    logger.info("启动 Norhaven API：host=%s port=%s", settings.host, settings.port)
    uvicorn.run(
        app,
        host=settings.host,
        port=settings.port,
        log_config=None,
        access_log=False,
    )


if __name__ == "__main__":
    run_server()
