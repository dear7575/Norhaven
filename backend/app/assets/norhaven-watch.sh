#!/bin/sh
# Norhaven 失联检查：每分钟连一次服务器，连续 3 次连不上时，把提前取来的提醒直接发到手机。
# 安装：curl -fsSL -H "X-Watch-Token: <Token>" https://<你的域名>/api/watch/install | sh -s -- https://<你的域名> <Token>
# 卸载：norhaven-watch uninstall
# 这台机器上只保存检查用的 Token 和加密好的提醒，没有后台密码。
set -u
umask 077

BIN=/usr/local/bin/norhaven-watch
CONF=${NORHAVEN_WATCH_CONF:-/etc/norhaven-watch}
DATA=${NORHAVEN_WATCH_DATA:-/var/lib/norhaven-watch}
UNIT=/etc/systemd/system/norhaven-watch

number() {
  value=$(cat "$DATA/$1" 2>/dev/null)
  case "$value" in '' | *[!0-9]*) echo 0 ;; *) echo "$value" ;; esac
}

# 把文件里的提醒逐条发出去，有一条被接受就算成功。
send() {
  sent=1
  tab=$(printf '\t')
  while IFS="$tab" read -r to auth body; do
    [ -n "$body" ] || continue
    printf 'Authorization: %s\n' "$auth" > "$DATA/auth"
    printf '%s' "$body" | base64 -d > "$DATA/body" || continue
    code=$(curl -sS -m 20 -o /dev/null -w '%{http_code}' -X POST -H "@$DATA/auth" -H 'Content-Encoding: aes128gcm' \
      -H 'Content-Type: application/octet-stream' -H 'TTL: 86400' -H 'Urgency: high' --data-binary "@$DATA/body" "$to" 2>/dev/null)
    case "$code" in 2??) sent=0 ;; esac
  done < "$1"
  rm -f "$DATA/auth" "$DATA/body"
  return "$sent"
}

check() {
  url=$(cat "$CONF/url") || exit 1
  mkdir -p "$DATA"
  misses=$(number misses)
  down=$(number down)
  query=
  [ "$down" -gt 0 ] && query="?down=$(($(date +%s) - down))"
  code=$(curl -sS -m 20 -D "$DATA/head" -o "$DATA/new" -w '%{http_code}' -H "@$CONF/header" "$url/api/watch/pack$query" 2>/dev/null)
  case "$code" in
    200)
      echo 0 > "$DATA/misses"
      rm -f "$DATA/down" "$DATA/refused"
      if grep -qi '^x-watch-test: 1' "$DATA/head"; then
        send "$DATA/new"
      else
        mv "$DATA/new" "$DATA/pack"
      fi
      echo "已连上 Norhaven"
      ;;
    401)
      # 已经在 App 里移除，不再检查。
      refused=$(($(number refused) + 1))
      echo "$refused" > "$DATA/refused"
      echo "Token 已失效"
      [ "$refused" -ge 3 ] && uninstall
      ;;
    *)
      misses=$((misses + 1))
      echo "$misses" > "$DATA/misses"
      echo "没有连上 Norhaven（$code）"
      # 没发出去时下一分钟再试；发出去以后不重复提醒。
      if [ "$misses" -ge 3 ] && [ "$down" -eq 0 ] && [ -s "$DATA/pack" ] && send "$DATA/pack"; then
        echo $(($(date +%s) - (misses - 1) * 60)) > "$DATA/down"
      fi
      ;;
  esac
  rm -f "$DATA/new" "$DATA/head"
}

install() {
  [ "$(id -u)" = 0 ] || { echo "请用 root 运行，或在 sh 前面加 sudo"; exit 1; }
  for tool in curl base64; do
    command -v "$tool" > /dev/null || { echo "需要先安装 $tool"; exit 1; }
  done
  mkdir -p "$CONF" "$DATA"
  printf '%s\n' "${1%/}" > "$CONF/url"
  printf 'X-Watch-Token: %s\n' "$2" > "$CONF/header"
  curl -fsSL -m 30 -H "@$CONF/header" "${1%/}/api/watch/install" -o "$BIN" || { echo "没有取到脚本，请检查地址"; exit 1; }
  chmod 755 "$BIN"
  if [ -d /run/systemd/system ]; then
    printf '[Unit]\nDescription=Norhaven 失联检查\n\n[Service]\nType=oneshot\nExecStart=%s check\n' "$BIN" > "$UNIT.service"
    printf '[Unit]\nDescription=每分钟检查一次 Norhaven\n\n[Timer]\nOnBootSec=1min\nOnUnitActiveSec=1min\nAccuracySec=5s\n\n[Install]\nWantedBy=timers.target\n' > "$UNIT.timer"
    chmod 644 "$UNIT.service" "$UNIT.timer"
    systemctl daemon-reload && systemctl enable --now norhaven-watch.timer > /dev/null 2>&1 || { echo "没有启动定时检查"; exit 1; }
  elif command -v crontab > /dev/null; then
    { crontab -l 2>/dev/null | grep -v "$BIN"; echo "* * * * * $BIN check > /dev/null 2>&1"; } | crontab -
  else
    echo "需要 systemd 或 cron 才能定时检查"
    exit 1
  fi
  "$BIN" check
}

uninstall() {
  if [ -f "$UNIT.timer" ]; then
    systemctl disable --now norhaven-watch.timer > /dev/null 2>&1
    rm -f "$UNIT.timer" "$UNIT.service"
    systemctl daemon-reload
  elif command -v crontab > /dev/null; then
    crontab -l 2>/dev/null | grep -v "$BIN" | crontab -
  fi
  rm -rf "$CONF" "$DATA" "$BIN"
  echo "已卸载"
  exit 0
}

case "${1:-}" in
  http://* | https://*)
    [ -n "${2:-}" ] || { echo "缺少 Token"; exit 1; }
    install "$1" "$2"
    ;;
  check) check ;;
  uninstall) uninstall ;;
  *) echo "用法：norhaven-watch check | uninstall" ;;
esac
