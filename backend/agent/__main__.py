import logging
import os
import socket
import sys
from pathlib import Path


if __package__ in {None, ""}:
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from agent.engine import SOCKET, Engine
from agent.runner import Runner, Server
from app import __version__


def main(arguments: list[str]) -> int:
    """启动小程序；带 replace 时只负责把它换成新的。"""

    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stdout)
    # 每次请求都会记一行，里面有完整地址，不需要。
    logging.getLogger("httpx").setLevel(logging.WARNING)
    url, token = os.environ.get("NORHAVEN_URL", ""), os.environ.get("NORHAVEN_TOKEN", "")
    if not url or not token:
        print("缺少 NORHAVEN_URL 或 NORHAVEN_TOKEN")
        return 1
    allow = {part.strip() for part in os.environ.get("NORHAVEN_ALLOW", "").split(",")} & {"restart", "update"}
    engine = Engine(os.environ.get("NORHAVEN_DOCKER_SOCK") or SOCKET)
    # 没有另外指定时，主机名就是容器编号。
    runner = Runner(engine, Server(url, token), allow, __version__, own=socket.gethostname())
    if len(arguments) == 3 and arguments[0] == "replace":
        runner.replace(arguments[1], arguments[2])
        return 0
    runner.start()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
