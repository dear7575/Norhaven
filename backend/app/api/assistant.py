from collections.abc import Callable
from typing import Any

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from app.services.assistant import assistant_service
from app.services.outside import ServiceError


router = APIRouter(prefix="/api/assistant", tags=["assistant"])


class ChangeBody(BaseModel):
    """没有带的不改。"""

    on: bool | None = None
    sees: list[str] | None = Field(default=None, max_length=20)
    limit: int | None = None


class ModelBody(BaseModel):
    """接口和模型；不带 key 表示用原来的密钥。"""

    style: str
    url: str = Field(max_length=500)
    key: str | None = Field(default=None, max_length=16_000)
    model: str = Field(default="", max_length=200)


class Turn(BaseModel):
    """前面的一问一答。"""

    question: str = Field(max_length=20_000)
    answer: str = Field(max_length=100_000)


class AskBody(BaseModel):
    """一个问题；history 是手机上这次对话前面的内容。"""

    question: str = Field(max_length=20_000)
    history: list[Turn] = Field(default=[], max_length=50)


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


@router.get("")
def describe() -> dict[str, Any]:
    """AI 助手的设置。"""

    return assistant_service.describe()


@router.patch("")
def change(body: ChangeBody) -> dict[str, Any]:
    """打开或关闭、修改能看到什么。"""

    return _run(lambda: assistant_service.change(body.on, body.sees, body.limit))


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
    """问一句试试。"""

    return _run(lambda: assistant_service.test(body.style, body.url, body.key, body.model))


@router.post("/ask")
def ask(body: AskBody) -> dict[str, Any]:
    """提问，返回 {"data"} 或 {"job"}。"""

    return _run(lambda: assistant_service.ask(body.question, [turn.model_dump() for turn in body.history]))


@router.post("/mail")
def summarize(body: MailBody) -> dict[str, Any]:
    """总结一封邮件，返回 {"data"} 或 {"job"}。"""

    return _run(lambda: assistant_service.summarize(body.subject, body.text))


@router.get("/jobs/{job_id}")
def result(job_id: str) -> dict[str, Any]:
    """取还没答完的结果。"""

    return _run(lambda: assistant_service.jobs.result(job_id))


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
