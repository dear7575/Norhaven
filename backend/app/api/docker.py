from typing import Any

from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, PlainTextResponse

from app.api.body import read_json
from app.services.docker import SCRIPT, docker_service


# 都由机器上的小程序调用，只认它自己的 Token。
router = APIRouter(prefix="/api/docker", tags=["docker"])
MAX_REPORT_BYTES = 2 * 1024 * 1024
POLL_SECONDS = 25


class _Refused(Exception):
    def __init__(self, gone: bool) -> None:
        self.gone = gone


def _host(request: Request) -> dict[str, Any]:
    host, gone = docker_service.find(request.headers.get("x-docker-token", ""))
    if not host:
        raise _Refused(gone)
    return host


def _refuse(gone: bool) -> Response:
    # 带这个标记时小程序会自己卸载，只在确实移除过时才带。
    return JSONResponse({"error": "Token 不正确"}, status_code=401, headers={"x-docker-gone": "1"} if gone else {})


@router.get("/install")
def get_script(request: Request) -> Response:
    """安装脚本，里面没有地址和 Token。"""

    try:
        _host(request)
    except _Refused as exc:
        return _refuse(exc.gone)
    return PlainTextResponse(SCRIPT.read_text(encoding="utf-8"))


@router.post("/agent/report")
async def report(request: Request) -> Response:
    """上报容器状态。"""

    try:
        host = await run_in_threadpool(_host, request)
    except _Refused as exc:
        return _refuse(exc.gone)
    body = await read_json(request, MAX_REPORT_BYTES)
    await run_in_threadpool(docker_service.report, host, body)
    return Response(status_code=204)


@router.get("/agent/poll")
async def poll(request: Request) -> Response:
    """领取下一个操作，没有时等一会儿再返回。"""

    try:
        host = await run_in_threadpool(_host, request)
    except _Refused as exc:
        return _refuse(exc.gone)
    await run_in_threadpool(docker_service.seen, host)
    found = await docker_service.poll(host["id"], POLL_SECONDS, request.is_disconnected)
    return JSONResponse(found) if found else Response(status_code=204)


@router.post("/agent/tasks/{task_id}")
async def finish(task_id: str, request: Request) -> Response:
    """回报进度或结果。"""

    try:
        host = await run_in_threadpool(_host, request)
    except _Refused as exc:
        return _refuse(exc.gone)
    body = await read_json(request, MAX_REPORT_BYTES)
    try:
        await run_in_threadpool(docker_service.result, host, task_id, body)
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    return Response(status_code=204)
