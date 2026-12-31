import asyncio
import json
from collections.abc import Callable
from typing import Any, Literal

import httpx
from fastapi import APIRouter, HTTPException, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.api.hub import request_hosts
from app.services.assistant import Run, assistant_service
from app.services.assistant_files import MAX_FILE_BYTES
from app.services.openlist import full_path
from app.services.outside import ServiceError


router = APIRouter(prefix="/api/assistant", tags=["assistant"])
# 比反向代理的 60 秒短，避免模型想得久时被断开。
PING_SECONDS = 15
TOO_BIG = f"一个文件最大 {MAX_FILE_BYTES // 1024 // 1024} MB"


class ChangeBody(BaseModel):
    """没有带的不改。manage 开头的是 Norhaven 模式的。"""

    on: bool | None = None
    model: str | None = Field(default=None, min_length=1, max_length=200)
    chatPrompt: str | None = Field(default=None, max_length=20_000)
    manage: bool | None = None
    act: bool | None = None
    manageModel: str | None = Field(default=None, max_length=200)
    managePrompt: str | None = Field(default=None, max_length=20_000)
    turns: int | None = None
    remind: int | None = None
    budget: int | None = None


class ModelBody(BaseModel):
    """接口和模型；不带 key 表示用原来的密钥。"""

    style: str
    url: str = Field(max_length=500)
    key: str | None = Field(default=None, max_length=16_000)
    model: str = Field(default="", max_length=200)


class Turn(BaseModel):
    """前面的一问一答；note 是确认执行后的结果，files 只有上一轮的才有用。"""

    question: str = Field(max_length=200_000)
    answer: str = Field(default="", max_length=400_000)
    note: str = Field(default="", max_length=4000)
    names: list[str] = Field(default=[], max_length=20)
    files: list[str] = Field(default=[], max_length=20)


class RunBody(BaseModel):
    """一个问题；history 是还没有压缩的前面几轮，summary 是更早的。"""

    mode: Literal["chat", "norhaven"] = "chat"
    text: str = Field(default="", max_length=200_000)
    files: list[str] = Field(default=[], max_length=20)
    history: list[Turn] = Field(default=[], max_length=200)
    summary: str = Field(default="", max_length=20_000)
    model: str = Field(default="", max_length=200)
    over: bool = False


class CompactBody(BaseModel):
    """要压缩的几轮。"""

    mode: Literal["chat", "norhaven"] = "chat"
    turns: list[Turn] = Field(max_length=500)
    summary: str = Field(default="", max_length=20_000)
    model: str = Field(default="", max_length=200)


class PlanBody(BaseModel):
    """用户选中的几件事。"""

    steps: list[str] = Field(max_length=50)


class DriveFile(BaseModel):
    """网盘里的一个文件。"""

    service: str = Field(max_length=40)
    path: str = Field(max_length=4000)


class MailBody(BaseModel):
    """正在看的一封邮件。"""

    subject: str = Field(default="", max_length=2000)
    text: str = Field(max_length=500_000)


def _run(action: Callable[[], Any]) -> Any:
    try:
        return action()
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except ServiceError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


# ---------- 设置 ----------


@router.get("")
def describe() -> dict[str, Any]:
    """AI 助手的设置。"""

    return assistant_service.describe()


@router.patch("")
def change(body: ChangeBody) -> dict[str, Any]:
    """修改设置。"""

    return _run(lambda: assistant_service.change(**body.model_dump()))


@router.put("/model")
def connect(body: ModelBody) -> dict[str, Any]:
    """保存接口和模型。"""

    return _run(lambda: assistant_service.connect(body.style, body.url, body.key, body.model))


@router.delete("/model")
def disconnect() -> dict[str, Any]:
    """去掉接口、模型和密钥。"""

    return assistant_service.disconnect()


@router.post("/models")
def models(body: ModelBody) -> dict[str, Any]:
    """获取模型列表。"""

    return {"models": _run(lambda: assistant_service.models(body.style, body.url, body.key))}


@router.post("/test")
def test(body: ModelBody) -> dict[str, Any]:
    """问一句试试，再看能不能用工具。"""

    return _run(lambda: assistant_service.test(body.style, body.url, body.key, body.model))


@router.get("/usage")
def usage(days: int = 31) -> dict[str, Any]:
    """每天的用量，按用途和模型分开。"""

    return assistant_service.usage(max(1, min(days, 400)))


# ---------- 提问 ----------


@router.post("/runs")
def ask(body: RunBody, request: Request) -> dict[str, Any]:
    """开始回答，返回 {"run"} 或 {"limit"}。"""

    history = [turn.model_dump() for turn in body.history]
    return _run(lambda: assistant_service.ask(body.mode, body.text, body.files, history, body.summary, body.model, body.over, request_hosts(request)))


def _message(number: int, event: dict[str, Any]) -> str:
    return f"id: {number}\ndata: {json.dumps(event, ensure_ascii=False)}\n\n"


async def _follow(run: Run, start: int, request: Request):
    """有新内容就发；连着的几段文字合成一段。"""

    while True:
        events = await run_in_threadpool(run.wait, start, PING_SECONDS)
        if not events:
            if run.done and len(run.events) <= start:
                return
            yield ": ping\n\n"
        held = ""
        for event in events:
            start += 1
            if event["type"] == "text":
                held += event["text"]
                continue
            if held:
                yield _message(start - 1, {"type": "text", "text": held})
                held = ""
            yield _message(start, event)
        if held:
            yield _message(start, {"type": "text", "text": held})
        if await request.is_disconnected():
            return
        # 生成得很快时不用一个字发一次。
        await asyncio.sleep(0.05)


@router.get("/runs/{run_id}")
def follow(run_id: str, request: Request, start: int = 0) -> StreamingResponse:
    """接收回答或执行的经过；[start] 是已经收到了多少步，断开后从那里接着收。"""

    run = _run(lambda: assistant_service.run(run_id))
    return StreamingResponse(_follow(run, max(0, start), request), media_type="text/event-stream", headers={"cache-control": "no-cache, no-transform", "x-accel-buffering": "no"})


@router.delete("/runs/{run_id}")
def cancel(run_id: str) -> dict[str, bool]:
    """停下来。"""

    _run(lambda: assistant_service.cancel(run_id))
    return {"success": True}


@router.post("/plans/{plan_id}")
def confirm(plan_id: str, body: PlanBody) -> dict[str, Any]:
    """用户确认了，执行选中的，返回 {"run"}。"""

    return _run(lambda: assistant_service.confirm(plan_id, body.steps))


@router.post("/compact")
def compact(body: CompactBody) -> dict[str, Any]:
    """压缩前面的对话，返回 {"data"} 或 {"job"}。"""

    return _run(lambda: assistant_service.compact(body.mode, body.summary, [turn.model_dump() for turn in body.turns], body.model))


@router.post("/mail")
def summarize(body: MailBody) -> dict[str, Any]:
    """总结一封邮件，返回 {"data"} 或 {"job"}。"""

    return _run(lambda: assistant_service.summarize(body.subject, body.text))


@router.get("/jobs/{job_id}")
def result(job_id: str) -> dict[str, Any]:
    """取还没做完的结果。"""

    return _run(lambda: assistant_service.jobs.result(job_id))


# ---------- 文件 ----------


async def _collect(chunks: Any) -> bytes:
    """收下全部内容，太大时马上停。"""

    content = bytearray()
    async for chunk in chunks:
        content += chunk
        if len(content) > MAX_FILE_BYTES:
            raise HTTPException(status_code=413, detail=TOO_BIG)
    return bytes(content)


@router.post("/files")
async def add_file(name: str, request: Request) -> dict[str, Any]:
    """放一个要发给模型的文件，几小时后自动删掉。"""

    content = await _collect(request.stream())
    return await run_in_threadpool(_run, lambda: assistant_service.files.add(name, content).public())


@router.post("/files/drive")
async def add_drive_file(body: DriveFile) -> dict[str, Any]:
    """从网盘里取一个文件，不经过手机。"""

    drive = await run_in_threadpool(_run, lambda: assistant_service.reader.hub.drive(body.service))
    url, name = await run_in_threadpool(_run, lambda: drive.raw_url(full_path(body.path)))
    try:
        async with drive.download(url, "") as response:
            if response.status_code != 200:
                raise HTTPException(status_code=502, detail="网盘没有给出这个文件")
            content = await _collect(response.aiter_bytes())
    except httpx.HTTPError as exc:
        raise HTTPException(status_code=502, detail="从网盘下载时断开了") from exc
    return await run_in_threadpool(_run, lambda: assistant_service.files.add(name, content).public())


# ---------- 记录 ----------


@router.get("/log")
def records() -> dict[str, Any]:
    """发送记录。"""

    return {"items": assistant_service.records()}


@router.get("/log/{record_id}")
def record(record_id: int) -> dict[str, Any]:
    """一次发送的全部内容。"""

    return _run(lambda: assistant_service.record(record_id))


@router.delete("/log")
def clear() -> dict[str, bool]:
    """清空发送记录。"""

    assistant_service.clear()
    return {"success": True}


@router.get("/actions")
def actions() -> dict[str, Any]:
    """AI 助手做过的修改。"""

    return {"items": assistant_service.actions()}
