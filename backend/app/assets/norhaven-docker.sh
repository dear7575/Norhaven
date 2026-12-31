#!/bin/sh
# Norhaven 容器管理：在这台机器上装一个小程序，由它主动连接 Norhaven，不开端口。
# 安装：curl -fsSL -H "X-Docker-Token: <Token>" https://<你的域名>/api/docker/install | sudo sh -s -- https://<你的域名> <Token> [restart,update]
# 卸载：sudo docker rm -f norhaven-agent
# 小程序能访问 Docker，权限等同这台机器的 root；没有写在第三项里的操作，它自己会拒绝。
set -eu

NAME=norhaven-agent
IMAGE=${NORHAVEN_IMAGE:-ghcr.io/dear7575/norhaven:3}
SOCK=${NORHAVEN_DOCKER_SOCK:-/var/run/docker.sock}

fail() {
  echo "$1"
  exit 1
}

case "${1:-}" in http://* | https://*) ;; *) fail "缺少 Norhaven 的地址" ;; esac
[ -n "${2:-}" ] || fail "缺少 Token"
URL=${1%/}
TOKEN=$2
ALLOW=${3:-}
case "$ALLOW" in *[!a-z,]*) fail "允许的操作写错了" ;; esac

[ "$(id -u)" = 0 ] || fail "请用 root 运行，或在 sh 前面加 sudo"
command -v docker > /dev/null || fail "这台机器没有安装 Docker"
docker info > /dev/null 2>&1 || fail "Docker 没有在运行"
[ -S "$SOCK" ] || fail "没有找到 $SOCK"
case "$(uname -m)" in x86_64 | amd64) ;; *) fail "暂时只支持 x86 的机器，这台是 $(uname -m)" ;; esac

echo "正在下载镜像"
docker pull -q "$IMAGE" > /dev/null || fail "没有下载到镜像，请检查这台机器的网络"
docker rm -f "$NAME" > /dev/null 2>&1 || true

# Token 从环境变量传，不出现在进程列表里。
export NORHAVEN_URL="$URL" NORHAVEN_TOKEN="$TOKEN" NORHAVEN_ALLOW="$ALLOW" NORHAVEN_DOCKER_SOCK=/var/run/docker.sock
docker run -d --name "$NAME" --restart unless-stopped --no-healthcheck \
  --read-only --cap-drop ALL --security-opt no-new-privileges --security-opt label=disable --memory 192m \
  --log-opt max-size=5m --log-opt max-file=2 \
  --add-host host.docker.internal:host-gateway \
  -v "$SOCK":/var/run/docker.sock \
  -e NORHAVEN_URL -e NORHAVEN_TOKEN -e NORHAVEN_ALLOW -e NORHAVEN_DOCKER_SOCK -e PYTHONDONTWRITEBYTECODE=1 \
  "$IMAGE" python -m agent > /dev/null || fail "没有启动，请看上面的提示"

# 反复重启时也会短暂显示为正在运行，所以看它有没有退出过。
sleep 5
if [ "$(docker inspect -f '{{.State.Running}} {{.State.Restarting}} {{.RestartCount}}' "$NAME")" = "true false 0" ]; then
  echo "装好了，回到 App 里查看"
else
  docker logs --tail 5 "$NAME"
  fail "启动后又退出了。如果上面写着 No module named agent，请先把 Norhaven 更新到最新版"
fi
