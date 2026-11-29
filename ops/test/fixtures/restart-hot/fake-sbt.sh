#!/bin/bash
# restart-hot 夹具 sbt — 只回答编排真正会问的两件事：
#   1) 编译预检:  "<sbt> -batch compile"   → FAKE_SBT_MODE=bad-compile 时非 0（坏候选）
#   2) 起实例:    "<sbt> run --port N"     → exec 夹具实例（新腿 / canary 同一实现）
# 其余参数一律忽略。不编译、不联网、不读凭据。
set -u

ROOT="${FIXTURE_ROOT:?FIXTURE_ROOT is required}"
MODE="${FAKE_SBT_MODE:-ok}"

for arg in "$@"; do
  if [[ "$arg" == "compile" ]]; then
    if [[ "$MODE" == "bad-compile" ]]; then
      printf '%s\n' "[fake-sbt] compile FAILED (injected)"
      exit 1
    fi
    printf '%s\n' "[fake-sbt] compile ok"
    exit 0
  fi
done

PORT=""
PREV=""
for arg in "$@"; do
  if [[ "$PREV" == "--port" ]]; then PORT="$arg"; fi
  case "$arg" in
    *"--port "*) PORT="${arg##*--port }"; PORT="${PORT%% *}" ;;
  esac
  PREV="$arg"
done
[[ -n "$PORT" ]] || { printf '%s\n' "[fake-sbt] no --port" >&2; exit 2; }

# 每次被编排起一次就记一条尝试（无论最终有没有真的起成实例）：用例据此断言
# 「起腿只被尝试一次、不重放」，而不是数实例个数。
if [[ -n "$PORT" ]]; then
  printf '{"event":"leg-attempt","role":"%s","port":%s,"t":%s}\n' \
    "$( [[ -n "${FIXTURE_CANARY_PORT:-}" && "$PORT" == "$FIXTURE_CANARY_PORT" ]] && echo canary || echo leg )" \
    "$PORT" "$(date +%s.%N 2>/dev/null || date +%s)" >> "$ROOT/timeline.jsonl"
fi

# broken-leg: 只在**最终端口**上秒退（canary 端口照常应答，用例因此不必等 300s）
if [[ "$MODE" == "broken-leg" && "$PORT" != "${FIXTURE_CANARY_PORT:-}" ]]; then
  printf '%s\n' "[fake-sbt] leg exits without binding (injected)"
  exit 1
fi

# role 由端口判定（夹具只把它写进时间线用于对账，不参与编排判定）
if [[ -n "${FIXTURE_CANARY_PORT:-}" && "$PORT" == "$FIXTURE_CANARY_PORT" ]]; then
  export FIXTURE_ROLE="canary"
else
  export FIXTURE_ROLE="${FIXTURE_ROLE:-leg}"
fi
export FIXTURE_ROOT="$ROOT"
exec "$(command -v python3 || command -v python)" "$ROOT/instance.py" --port "$PORT"
