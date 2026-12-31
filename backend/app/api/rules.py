from collections.abc import Callable
from typing import Any

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field

from app.services.rules import rule_service


router = APIRouter(prefix="/api/rules", tags=["rules"])


class RuleBody(BaseModel):
    """一条规则；条件和要做的事由 RuleService 检查。"""

    name: str = Field(default="", max_length=100)
    when: dict[str, Any]
    also: list[dict[str, Any]] = Field(default=[], max_length=20)
    then: list[dict[str, Any]] = Field(default=[], max_length=20)
    mode: str = "ask"
    fail: str = "stop"
    limit: int = 1


class SwitchBody(BaseModel):
    """打开或停用。"""

    on: bool


class QuietBody(BaseModel):
    """夜里不响：这段时间里只有离线才响。"""

    model_config = {"populate_by_name": True}

    on: bool
    start: str = Field(alias="from")
    to: str


def _run(action: Callable[[], Any]) -> Any:
    try:
        return action()
    except LookupError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@router.get("")
def list_rules() -> dict[str, Any]:
    """规则、最近的运行和夜里不响。"""

    return rule_service.describe()


@router.get("/choices")
def list_choices() -> dict[str, Any]:
    """新建规则时可以选的内容。"""

    return rule_service.choices()


@router.post("")
def add_rule(body: RuleBody) -> dict[str, Any]:
    """新建规则。"""

    return _run(lambda: rule_service.save(None, body.model_dump()))


@router.post("/try")
def try_rule(body: RuleBody) -> dict[str, Any]:
    """试运行：只说会不会触发、会做什么。"""

    return _run(lambda: rule_service.attempt(body.model_dump()))


@router.put("/quiet")
def save_quiet(body: QuietBody) -> dict[str, Any]:
    """修改夜里不响。"""

    return _run(lambda: rule_service.save_quiet(body.on, body.start, body.to))


@router.get("/runs/{run_id}")
def read_run(run_id: str) -> dict[str, Any]:
    """读取一次运行。"""

    return _run(lambda: rule_service.public_run(rule_service.run(run_id)))


@router.post("/runs/{run_id}/{answer}")
def answer_run(run_id: str, answer: str) -> dict[str, Any]:
    """go 为执行，skip 为不用，seen 为已经去脚本里确认。"""

    if answer == "seen":
        return _run(lambda: rule_service.seen(run_id))
    if answer not in {"go", "skip"}:
        raise HTTPException(status_code=404, detail="没有这个操作")
    return _run(lambda: rule_service.answer(run_id, answer == "go"))


@router.put("/{rule_id}")
def save_rule(rule_id: str, body: RuleBody) -> dict[str, Any]:
    """修改规则。"""

    return _run(lambda: rule_service.save(rule_id, body.model_dump()))


@router.patch("/{rule_id}")
def switch_rule(rule_id: str, body: SwitchBody) -> dict[str, Any]:
    """打开或停用规则。"""

    _run(lambda: rule_service.turn(rule_id, body.on))
    return rule_service.describe()


@router.delete("/{rule_id}")
def delete_rule(rule_id: str) -> dict[str, Any]:
    """删除规则。"""

    rule_service.delete(rule_id)
    return {"success": True}
