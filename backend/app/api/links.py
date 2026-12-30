from typing import Any

from fastapi import APIRouter
from pydantic import BaseModel, Field

from app.services.links import link_service


router = APIRouter(prefix="/api/links", tags=["links"])


class LinksBody(BaseModel):
    """一个节点的关联：on 为选中的，off 为取消的。"""

    node: str = Field(min_length=1, max_length=120)
    on: list[str] = Field(default=[], max_length=500)
    off: list[str] = Field(default=[], max_length=500)


class HomeBody(BaseModel):
    """反向代理装在哪台服务器；node 为空表示不说明。"""

    service: str = Field(min_length=1, max_length=40)
    node: str = Field(default="", max_length=120)


@router.get("")
def get_links() -> dict[str, Any]:
    """读取节点、可以关联的内容和现在的关联。"""

    return link_service.everything()


@router.put("")
def save_links(body: LinksBody) -> dict[str, Any]:
    """修改一个节点的关联。"""

    return link_service.save(body.node, body.on, body.off)


@router.put("/home")
def save_home(body: HomeBody) -> dict[str, Any]:
    """说明反向代理装在哪台服务器。"""

    return link_service.set_home(body.service, body.node)
