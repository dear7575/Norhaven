import json
import logging
import re
from contextlib import AsyncExitStack
from typing import Annotated, Any, Literal
from urllib.parse import quote, unquote, urlsplit

import httpx
from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.responses import StreamingResponse
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, BeforeValidator, Field

from app.core.credentials import encryption_enabled
from app.services.hub import hub_service
from app.services.incidents import incident_service
from app.services.mail_files import mail_files
from app.services.openlist import full_path
from app.services.outside import LoginRequired, ServiceError


router = APIRouter(prefix="/api/hub", tags=["hub"])
logger = logging.getLogger(__name__)
# 网址里的参数是文字，要先转成数字才能与固定取值比较。
HistoryHours = Annotated[Literal[1, 24, 168], BeforeValidator(int)]


class ServiceTest(BaseModel):
    """验证服务能否连接的请求。"""

    baseUrl: str = Field(min_length=1, max_length=500)
    secret: str = Field(default="", max_length=500)


class ServiceBody(BaseModel):
    """添加或修改服务的请求；修改时不带 secret 表示保留原来的。"""

    kind: Literal["komari"] = "komari"
    name: str = Field(min_length=1, max_length=40)
    baseUrl: str = Field(default="", max_length=500)
    secret: str | None = Field(default=None, max_length=500)


class ServiceLogin(BaseModel):
    """用账号或密钥登录服务的请求；带 id 表示重新登录已有的服务。"""

    id: str | None = Field(default=None, max_length=40)
    kind: Literal["clawemail", "npm", "substore", "renewlet", "mailpit", "komari", "sites", "docker", "openlist"]
    name: str = Field(min_length=1, max_length=40)
    # 网址监测和容器没有自己的地址。
    baseUrl: str = Field(default="", max_length=500)
    account: str = Field(default="", max_length=254)
    password: str = Field(default="", max_length=200)
    token: str = Field(default="", max_length=4000)
    shareUrl: str = Field(default="", max_length=500)


class ServiceState(BaseModel):
    """启用或停用服务。"""

    enabled: bool


class ServiceCode(BaseModel):
    """两步验证的验证码。"""

    code: str = Field(min_length=6, max_length=40)


# 上传证书等内容的大小上限。
MAX_BODY_BYTES = 1024 * 1024


def attachment_disposition(filename: str) -> str:
    """生成支持中文文件名且不可注入的下载响应头。"""

    cleaned = re.sub(r"[\x00-\x1f\x7f]", "", filename).strip() or "attachment"
    fallback = re.sub(r'[^\x20-\x7e]|["\\%]', "_", cleaned)
    encoded = quote(cleaned.encode("utf-8", "replace"), safe="")
    return f"attachment; filename=\"{fallback}\"; filename*=UTF-8''{encoded}"


def _run(action) -> Any:
    try:
        return action()
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except LoginRequired as exc:
        # 不能用 401，App 会当成自己的密码不正确。
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except ServiceError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@router.get("/overview")
def get_overview(fresh: bool = False) -> dict[str, Any]:
    """读取全部服务及其状态；encryption 表示能否保存账号登录信息。"""

    return {"items": hub_service.overview(fresh), "encryption": encryption_enabled(), "alerts": hub_service.alerts.firing(), "incidents": hub_service.alerts.repository.incidents()}


@router.get("/services")
def list_services() -> dict[str, Any]:
    """列出接入的服务，不连接它们。"""

    return {"items": [hub_service.public(service) for service in hub_service.repository.services()]}


@router.post("/services/test")
def test_service(body: ServiceTest) -> dict[str, int]:
    """验证地址和密钥。"""

    return {"nodes": _run(lambda: hub_service.test(body.baseUrl, body.secret))}


@router.post("/services")
def add_service(body: ServiceBody) -> dict[str, Any]:
    """添加服务。"""

    return _run(lambda: hub_service.save(None, body.name, body.baseUrl, body.secret))


@router.post("/services/login")
def login_service(body: ServiceLogin) -> dict[str, Any]:
    """登录并保存服务；开启了两步验证时返回 ticket。"""

    form = {"account": body.account, "password": body.password, "token": body.token, "share": body.shareUrl}
    return _run(lambda: hub_service.login(body.id, body.kind, body.name, body.baseUrl, form))


@router.post("/services/login/{ticket}")
def enter_service_code(ticket: str, body: ServiceCode) -> dict[str, Any]:
    """提交两步验证码。"""

    return _run(lambda: hub_service.enter_code(ticket, body.code))


@router.get("/jobs/{job_id}")
def get_job(job_id: str) -> dict[str, Any]:
    """读取较慢操作的结果；还没完成时返回 job。"""

    return _run(lambda: hub_service.jobs.result(job_id))


@router.put("/services/{service_id}")
def update_service(service_id: str, body: ServiceBody) -> dict[str, Any]:
    """修改服务。"""

    return _run(lambda: hub_service.save(service_id, body.name, body.baseUrl, body.secret))


@router.patch("/services/{service_id}")
def enable_service(service_id: str, body: ServiceState) -> dict[str, Any]:
    """启用或停用服务；停用后不读取也不提醒，登录信息保留。"""

    return _run(lambda: hub_service.enable(service_id, body.enabled))


@router.delete("/services/{service_id}")
def delete_service(service_id: str) -> dict[str, bool]:
    """移除服务。"""

    hub_service.delete(service_id)
    logger.info("服务已移除：id=%s", service_id)
    return {"success": True}


@router.get("/services/{service_id}/nodes/{node_id}/history")
def get_node_history(service_id: str, node_id: str, hours: HistoryHours = 24) -> dict[str, Any]:
    """读取节点的历史数据。"""

    return _run(lambda: hub_service.history(service_id, node_id, hours))


@router.get("/services/{service_id}/trends")
def get_node_trends(service_id: str) -> dict[str, Any]:
    """读取全部节点最近一小时的网速和延迟。"""

    return _run(lambda: hub_service.trends(service_id))


@router.get("/services/{service_id}/actions")
def list_actions(service_id: str) -> dict[str, Any]:
    """读取在 App 里做过的修改操作。"""

    return {"items": [
        {"id": row["id"], "action": row["action"], "target": row["target"], "error": row["error"], "createdAt": row["created_at"]}
        for row in hub_service.repository.actions(service_id)
    ]}


class AlertRules(BaseModel):
    """整个模块的告警规则。"""

    rules: dict[str, dict[str, Any]]
    recover: bool = True


class NodeRules(BaseModel):
    """单个节点的告警规则，只包含和模块不同的。"""

    rules: dict[str, dict[str, Any]] = {}
    level: str = ""


class NodePause(BaseModel):
    """暂停提醒多少秒；0 为恢复提醒，-1 为到这次恢复前。"""

    seconds: int = Field(ge=-1, le=31 * 86400)


@router.get("/services/{service_id}/alerts")
def get_alerts(service_id: str) -> dict[str, Any]:
    """读取告警规则和正在发生的告警。"""

    return hub_service.alerts.describe(service_id)


@router.put("/services/{service_id}/alerts")
def save_alerts(service_id: str, body: AlertRules) -> dict[str, Any]:
    """修改整个模块的规则。"""

    return _run(lambda: hub_service.alerts.save(service_id, body.rules, body.recover))


@router.put("/services/{service_id}/nodes/{node_id}/alerts")
def save_node_alerts(service_id: str, node_id: str, body: NodeRules) -> dict[str, Any]:
    """修改单个节点的规则和提醒方式。"""

    return _run(lambda: hub_service.alerts.save_node(service_id, node_id, body.rules, body.level))


@router.post("/services/{service_id}/nodes/{node_id}/pause")
def pause_node(service_id: str, node_id: str, body: NodePause) -> dict[str, Any]:
    """暂停或恢复一个节点的提醒。"""

    until = int(hub_service.alerts.clock()) + body.seconds if body.seconds > 0 else body.seconds
    return _run(lambda: hub_service.alerts.pause(service_id, node_id, until))


@router.get("/incidents/{incident_id}")
def get_incident(incident_id: int) -> dict[str, Any]:
    """一次服务器离线的经过和受影响的内容。"""

    return _run(lambda: incident_service.describe(incident_id))


def request_hosts(request: Request) -> set[str]:
    """App 连接服务器时使用的域名。"""

    values = [request.headers.get("host") or "", *(request.headers.get("x-forwarded-host") or "").split(",")]
    return {host.lower() for value in values if (host := urlsplit(f"//{value.strip()}").hostname)}


@router.get("/services/{service_id}/files/{message_id}/{part}")
def download_file(service_id: str, message_id: str, part: str) -> Response:
    """下载邮件附件；一律当作文件保存，不在浏览器里打开。"""

    name, content = _run(lambda: hub_service.file(service_id, message_id, part))
    return Response(content, media_type="application/octet-stream", headers={
        "content-disposition": attachment_disposition(name), "x-content-type-options": "nosniff",
    })


class MailSave(BaseModel):
    """某个发件人的附件自动存进网盘。"""

    mail: str = Field(max_length=40)
    sender: str = Field(min_length=3, max_length=254)
    folder: str = Field(min_length=1, max_length=2000)


@router.get("/services/{service_id}/saves")
def list_mail_saves(service_id: str) -> dict[str, Any]:
    """自动存附件的发件人。"""

    return {"items": _run(lambda: mail_files.rules(service_id))}


@router.post("/services/{service_id}/saves")
def add_mail_save(service_id: str, body: MailSave) -> dict[str, Any]:
    """以后这个发件人的附件都存进来。"""

    return {"items": _run(lambda: mail_files.add(service_id, body.mail, body.sender, body.folder))}


@router.delete("/services/{service_id}/saves/{rule_id}")
def delete_mail_save(service_id: str, rule_id: int) -> dict[str, Any]:
    """不再自动存。"""

    return {"items": _run(lambda: mail_files.remove(service_id, rule_id))}


@router.put("/services/{service_id}/content")
async def upload_content(service_id: str, path: str, request: Request) -> dict[str, Any]:
    """上传一个文件，边收边传给网盘；已经有同名的会换个名称，不覆盖。"""

    length = request.headers.get("content-length") or ""
    size = int(length) if length.isascii() and length.isdigit() else None

    def prepare() -> tuple[Any, str]:
        drive = hub_service.drive(service_id)
        return drive, drive.place(path)

    drive, target = await run_in_threadpool(_run, prepare)
    error = ""
    try:
        return await drive.upload(target, size, request.stream())
    except ServiceError as exc:
        error = str(exc)
        raise HTTPException(status_code=409 if isinstance(exc, LoginRequired) else 502, detail=error) from exc
    except LookupError as exc:
        error = str(exc)
        raise HTTPException(status_code=404, detail=error) from exc
    except Exception:
        error = "传到一半断开了"
        raise
    finally:
        await run_in_threadpool(hub_service.repository.add_action, service_id, "上传文件", target[-200:], error)


@router.get("/services/{service_id}/content")
async def download_content(service_id: str, path: str, request: Request) -> StreamingResponse:
    """手机连不上网盘时由服务器转发，不在服务器上存一份。"""

    def prepare() -> tuple[Any, tuple[str, str]]:
        drive = hub_service.drive(service_id)
        return drive, drive.raw_url(full_path(path))

    drive, (url, name) = await run_in_threadpool(_run, prepare)
    stack = AsyncExitStack()
    try:
        response = await stack.enter_async_context(drive.download(url, request.headers.get("range") or ""))
        if response.status_code not in {200, 206}:
            raise HTTPException(status_code=502, detail=f"网盘没有给出文件（{response.status_code}）")
    except httpx.HTTPError as exc:
        await stack.aclose()
        raise HTTPException(status_code=502, detail="服务器也连不上这个文件") from exc
    except BaseException:
        await stack.aclose()
        raise

    async def body():
        try:
            async for chunk in response.aiter_raw():
                yield chunk
        finally:
            await stack.aclose()

    kept = {key: value for key in ("content-length", "content-range", "accept-ranges") if (value := response.headers.get(key))}
    return StreamingResponse(body(), status_code=response.status_code, media_type="application/octet-stream", headers={
        **kept, "content-disposition": attachment_disposition(name), "x-content-type-options": "nosniff",
    })


@router.api_route("/services/{service_id}/api/{path:path}", methods=["GET", "POST", "PUT", "PATCH", "DELETE"])
async def call_service(service_id: str, path: str, request: Request) -> dict[str, Any]:
    """通过保存的登录信息调用服务的接口，只允许事先列出的操作。"""

    # 名称里可能有斜杠，要用未解码的路径来分段。
    raw = (request.scope.get("raw_path") or b"").decode("ascii", "ignore").split("?")[0]
    marker = f"/services/{service_id}/api/"
    segments = [unquote(part) for part in (raw.split(marker, 1)[1] if marker in raw else path).split("/")]
    content = bytearray()
    async for chunk in request.stream():
        content += chunk
        if len(content) > MAX_BODY_BYTES:
            raise HTTPException(status_code=413, detail="提交的内容太大")
    try:
        body = json.loads(content) if content else None
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="提交的内容格式不正确") from exc
    query, hosts = dict(request.query_params), request_hosts(request)
    return await run_in_threadpool(_run, lambda: hub_service.send(service_id, request.method, segments, query, body, hosts))
