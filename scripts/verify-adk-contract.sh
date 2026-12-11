#!/usr/bin/env bash
# 编译前用你本地 Gradle 缓存里的真实 jar 锁死 ADK / genai 契约。
# 用法： ./scripts/verify-adk-contract.sh [ADK_VERSION] [GENAI_VERSION]
set -u
ADK_VER="${1:-1.6.0}"
GENAI_VER="${2:-1.0.0}"
CACHE="${HOME}/.gradle/caches/modules-2/files-2.1"

find_jar() {
  local group="$1" artifact="$2" ver="$3"
  find "$CACHE/$group/$artifact/$ver" -name '*.jar' ! -name '*sources*' ! -name '*javadoc*' 2>/dev/null | head -n 1
}

ADK_JAR="$(find_jar com.google.adk google-adk "$ADK_VER")"
GENAI_JAR="$(find_jar com.google.genai google-genai "$GENAI_VER")"

if [[ -z "$ADK_JAR" ]]; then
  echo "[!] 没找到 google-adk:$ADK_VER 的 jar。先跑一次 :memory-adk:compileKotlin 让 Gradle 下载，或手动指定路径。"
else
  echo "=== ADK jar: $ADK_JAR ==="
  for c in \
    com.google.adk.memory.BaseMemoryService \
    com.google.adk.memory.SearchMemoryResponse \
    com.google.adk.memory.SearchMemoryResponse\$Builder \
    com.google.adk.memory.MemoryEntry \
    com.google.adk.memory.MemoryEntry\$Builder \
    com.google.adk.sessions.Session \
    com.google.adk.events.Event ; do
    echo "--- $c ---"
    javap -p -classpath "$ADK_JAR" "$c" 2>&1 | grep -E "interface|class|addSessionToMemory|searchMemory|memories|content|author|timestamp|events|appName|userId|id\(|builder|build\(" || true
  done
fi

if [[ -z "$GENAI_JAR" ]]; then
  echo "[!] 没找到 google-genai:$GENAI_VER 的 jar（适配层用 compileOnly，编译时会拉）。"
else
  echo "=== genai jar: $GENAI_JAR ==="
  for c in com.google.genai.types.Content com.google.genai.types.Part ; do
    echo "--- $c ---"
    javap -p -classpath "$GENAI_JAR" "$c" 2>&1 | grep -E "class|fromParts|fromText|text\(|parts\(|builder" || true
  done
fi

echo
echo "重点核对："
echo " 1. BaseMemoryService 是否 interface、是否只有 addSessionToMemory/searchMemory 两个抽象方法"
echo " 2. 返回类型是否 io.reactivex.rxjava3.core.Completable / Single<SearchMemoryResponse>"
echo " 3. MemoryEntry.Builder 的 timestamp(String) / timestamp(Instant) 是否都在"
echo " 4. Session.events() 的泛型、Event.timestamp() 的量级（跑一条真实 Event 打印）"
echo " 5. 若 1.x 新增了 abstract 方法，在 AdkHybridMemoryService 补实现即可"
