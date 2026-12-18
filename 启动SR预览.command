#!/bin/zsh
# 启动 SR 预览静态服务器：自动挑选空闲端口，并直接打开路口引导 demo
cd "$(dirname "$0")" || exit 1

# 从 8790 开始找第一个没被占用的端口（避开 8765/8788/8789 等常用端口）
PORT=8790
while lsof -iTCP:$PORT -sTCP:LISTEN >/dev/null 2>&1; do
  PORT=$((PORT + 1))
done
if [ $PORT -gt 8890 ]; then
  echo "8790-8890 端口都被占用，无法启动预览"
  exit 1
fi

nohup python3 -m http.server $PORT --bind 127.0.0.1 >/tmp/amapnavi-sr-preview.log 2>&1 &

URL="http://127.0.0.1:$PORT/preview/intersection_demo.html"
READY=0
for i in {1..15}; do
  if curl -fs --max-time 1 -o /dev/null "$URL"; then
    READY=1
    break
  fi
  sleep 0.2
done

if [ $READY -eq 1 ]; then
  echo "SR 预览已启动：$URL"
else
  echo "服务启动超时，请查看日志：/tmp/amapnavi-sr-preview.log"
fi
open "$URL"
