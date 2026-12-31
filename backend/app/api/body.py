"""读取提交的内容。"""

import json
from typing import Any

from fastapi import HTTPException, Request


async def read_json(request: Request, limit: int) -> dict[str, Any]:
    """读取 JSON 对象，超过 [limit] 字节时不再接收。"""

    content = bytearray()
    async for chunk in request.stream():
        content += chunk
        if len(content) > limit:
            raise HTTPException(status_code=413, detail="提交的内容太大")
    try:
        found = json.loads(content or b"{}")
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="提交的内容格式不正确") from exc
    if not isinstance(found, dict):
        raise HTTPException(status_code=400, detail="提交的内容格式不正确")
    return found
