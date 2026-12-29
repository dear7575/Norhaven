#!/usr/bin/env bash
# 运行 Gradle；下载组件失败时等一会儿重试，个别测试失败时只把那几组重跑一次，其他错误直接结束。
# 已经下载好的会留着，每次重试只补没下完的。用法：在 android 目录里 gradle.sh 任务…
set -uo pipefail

log="${RUNNER_TEMP:-/tmp}/build.log"
waits=(${GRADLE_RETRY_WAITS:-60 180 300})
download='Received status code (429|5[0-9][0-9])|Could not (GET|HEAD|download) |Server returned HTTP response code: (429|5[0-9][0-9])|(Connect|Read|SocketTimeout)[A-Za-z]*: .*timed out'

for wait in "${waits[@]}" ""; do
  ./gradlew "$@" 2>&1 | tee "$log"
  code=${PIPESTATUS[0]}
  if [ "$code" -eq 0 ]; then exit 0; fi
  if grep -q "There were failing tests" "$log"; then break; fi
  if [ -z "$wait" ] || ! grep -Eq "$download" "$log"; then exit "$code"; fi
  echo "::warning::下载组件失败，${wait} 秒后重试"
  sleep "$wait"
done

# 界面测试偶尔受机器快慢影响。真有问题的重跑还会失败；失败的组太多时不重跑。
mapfile -t failed < <(grep -lE '<(failure|error)[ >]' app/build/test-results/testDebugUnitTest/TEST-*.xml 2>/dev/null)
if [ "${#failed[@]}" -eq 0 ] || [ "${#failed[@]}" -gt 3 ]; then exit "$code"; fi
again=()
for file in "${failed[@]}"; do
  name=$(basename "$file" .xml)
  again+=(--tests "${name#TEST-}")
  grep -B1 -E '<(failure|error)[ >]' "$file" | sed -n 's/.*<testcase name="\([^"]*\)".*/::warning::第一次没有通过，正在重跑：\1/p'
done
rest=()
for task in "$@"; do [ "$task" = testDebugUnitTest ] || rest+=("$task"); done
./gradlew testDebugUnitTest "${again[@]}" 2>&1 | tee "$log"
code=${PIPESTATUS[0]}
if [ "$code" -ne 0 ] || [ "${#rest[@]}" -eq 0 ]; then exit "$code"; fi
./gradlew "${rest[@]}" 2>&1 | tee "$log"
exit "${PIPESTATUS[0]}"
