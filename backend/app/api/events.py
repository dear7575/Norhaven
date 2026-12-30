import asyncio
import logging

from fastapi import APIRouter, Request
from fastapi.responses import StreamingResponse

from app.services.sse import sse_hub

router = APIRouter(tags=["events"])
logger = logging.getLogger(__name__)

# 定期发送心跳：防止代理因长时间无数据断开连接（Nginx 默认 60 秒），也让手机能及时发现连接已失效。
HEARTBEAT_SECONDS = 50


@router.get("/api/events")
async def stream_events(request: Request) -> StreamingResponse:
    """建立 SSE 连接，有新通知时告诉 App。"""

    logger.info("API 建立 SSE 事件流")
    queue = sse_hub.add(getattr(request.state, "device", ""))

    async def event_generator():
        """持续从队列读取 SSE 消息，连接结束时自动注销客户端。"""

        try:
            while True:
                try:
                    message = await asyncio.wait_for(queue.get(), HEARTBEAT_SECONDS)
                except TimeoutError:
                    yield ": ping\n\n"
                    continue
                if message is None:
                    break
                yield message
        finally:
            sse_hub.remove(queue)

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "cache-control": "no-cache, no-transform",
            "x-accel-buffering": "no",
        },
    )
