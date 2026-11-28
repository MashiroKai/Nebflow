#!/bin/bash
# stand-restart-os.win.sh — Windows（Git-Bash / MSYS-Cygwin 运行时）平台适配层
#
# 与 stand-restart-os.sh 实现**同一组函数**（契约见该文件头部），只换实现：
# 重启编排、护栏与全部判定仍由 ops/stand-restart.sh 独家持有，本层不含任何策略。
#
# 与 POSIX 侧的实测差异（2026-11-28 本机实测，逐条见报告 §平台差异表）:
#   1) 无 lsof ⇒ 端口→pid 走 netstat -ano 的 LISTENING 行（pid 为 winpid）。
#   2) MSYS 的 ps 不支持 -o，`kill` 只对自己名下的 pid 生效（实测：活的 java.exe
#      winpid 返回 ESRCH）⇒ 进程表/信号全部交给 stand-restart-winproc.py（Toolhelp +
#      OpenProcess/TerminateProcess）。
#   3) 无 fork/setsid ⇒ 脱离启动用 CreateProcess(DETACHED_PROCESS|CREATE_NEW_PROCESS_
#      GROUP)；"已脱离"判据不是 ppid==1（Windows 无收养语义）而是启动器注入的
#      NEBFLOW_RESTART_DETACHED=1 标记。
#   4) 读不到别的进程的 cwd（无 lsof -d cwd 的等价面）⇒ R6 窄域清扫改为**命令行**
#      含仓目录 + 进程类型 sbt/scala/java 的身份式匹配；读不到命令行的进程一律不碰
#      （身份不明就不发信号，与脚本既有的「不仅凭进程名操作」同一条纪律）。
#   5) 无 SIGTERM ⇒ 优雅停机只能是「尝试」：CTRL_BREAK 送到目标控制台组（目标无控制台
#      时送不到），退路 taskkill 不带 /F（WM_CLOSE，控制台程序通常忽略）。是否真停由
#      调用方的进程表验证决定，验证不过就升级 KILL —— 与 POSIX 的 TERM→KILL 同一梯次。
#   6) stat 是 GNU stat（-c），不是 BSD stat（-f）。

os_name() { echo "windows/msys"; }

# 本平台没有 fork/setsid 帮手：脱离启动由 winproc 的 CreateProcess 完成，故清单为空。
os_required_helpers() { echo ""; }

os_python() {
  if command -v python3 >/dev/null 2>&1; then echo python3; else echo python; fi
}

# Windows 原语 helper（Toolhelp / OpenProcess / TerminateProcess / CreateProcess）。
os_win_helper() { echo "$NEBFLOW_BIN_DIR/stand-restart-winproc.py"; }

os_winproc() { "$(os_python)" "$(os_win_helper)" "$@"; }

# ---- 本进程在 winpid 空间的 pid（进程表、端口监听者、信号全用这一个空间） ----
os_self_pid() {
  local win
  win=$(ps -W 2>/dev/null | awk -v me="$$" '$1 == me { print $4; exit }')
  [[ -n "$win" ]] || win=$$
  echo "$win"
}

# ---- 端口 → 监听进程（netstat -ano 的 LISTENING 行；winpid） ----
os_pids_on_port() {
  netstat -ano 2>/dev/null | awk -v port=":$1" '
    $1 == "TCP" && $4 == "LISTENING" {
      split($2, a, ":"); if (a[length(a)] == substr(port, 2)) print $5
    }' | sort -u
}
os_pid_on_port() { os_pids_on_port "$1" | head -1; }

# ---- 进程表（winpid 空间） ----
os_alive() { os_winproc alive "$1" >/dev/null 2>&1; }
os_ppid() { os_winproc ppid "$1" 2>/dev/null; }
os_etime() { local v; v=$(os_winproc etime "$1" 2>/dev/null); echo "${v}s"; }
# 进程创建时刻（epoch ms）：本平台唯一的「这一刻这个 boot」判据（与 pid 合成身份）。
os_proc_start_ms() { os_winproc createdms "$1" 2>/dev/null; }
os_children() {
  local table
  table=$(os_winproc list 2>/dev/null) || return 0
  printf '%s\n' "$table" | awk -v parent="$1" '$2 == parent { print $1 }'
}
os_proc_table() {
  # 契约列序与 POSIX 侧一致: "PPID PID"（调用方的 awk 按 $1=ppid $2=pid 读）
  os_winproc list 2>/dev/null | awk -F'\t' '{ print $2, $1 }'
}
# 命令行（身份核验用）。读不到 = 空串：调用方据此判「身份不明」，绝不当成「已死」。
os_pid_cmdline() {
  local hit
  hit=$(os_winproc cmdlall 2>/dev/null) || return 0
  printf '%s\n' "$hit" | awk -F'\t' -v want="$1" '$1 == want { print substr($0, length($1) + 2); exit }'
}

# ---- 信号（尝试语义，见头注 5） ----
os_term() { os_winproc term "$1" >/dev/null 2>&1; }
os_kill() { os_winproc kill "$1" >/dev/null 2>&1; }

# ---- R6 窄域清扫: 命令行含 DIR 且类型为 sbt/scala/java（见头注 4） ----
os_pids_with_cwd() {
  local dir="$1" self="${2:-}" rows
  rows=$(os_winproc cmdlall 2>/dev/null) || return 0
  [[ -n "$rows" ]] || return 0
  local norm="${dir%/}"
  local alt=""
  if command -v cygpath >/dev/null 2>&1; then
    alt=$(cygpath -w "$norm" 2>/dev/null | tr '\\' '/')
  fi
  printf '%s\n' "$rows" | awk -F'\t' -v dir="$norm" -v alt="$alt" -v self="$self" '
    {
      pid = $1
      line = tolower(substr($0, length($1) + 2))
      if (self != "" && pid == self) next
      hit = index(line, tolower(dir)) > 0 || (alt != "" && index(line, tolower(alt)) > 0)
      if (!hit) next
      name = line
      if (name ~ /(^|[\\\/ ])(sbt|scala|java|javaw)(\.bat|\.exe|\.cmd)?([ ]|$)/) print pid
    }'
}

# ---- 文件事实（GNU stat） ----
os_mtime() { stat -c %Y "$1" 2>/dev/null; }
os_size() { stat -c %s "$1" 2>/dev/null || echo 0; }

# ---- TIME_WAIT / 严格 bind 探测（python socket，与 mac 侧同一判据） ----
os_strict_bind_free() {
  "$(os_python)" - "$1" <<'PYEOF'
import socket, sys
port = int(sys.argv[1])
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 0)
try:
    s.bind(("0.0.0.0", port))
except OSError:
    sys.exit(1)
finally:
    s.close()
sys.exit(0)
PYEOF
}

# ---- 启动器 ----
# argv 里以 / 开头且确实存在的路径要换成 Windows 形（CreateProcess 不认 /d/... 这种
# Cygwin 盘符形式）；其余原样透传（"-batch"、'run --port N' 这类不是路径）。
os_win_argv() {
  local out=() a w
  for a in "$@"; do
    if [[ "$a" == /* && -e "$a" ]] && command -v cygpath >/dev/null 2>&1; then
      w=$(cygpath -w "$a" 2>/dev/null) || w="$a"
      out+=("$w")
    else
      out+=("$a")
    fi
  done
  printf '%s\0' "${out[@]}"
}

os_launch_detached() {
  local outpid="$1" log="$2" first bash_win
  shift 2
  first="$1"
  shift
  local -a argv
  case "$first" in
    *.exe|*.EXE|*.cmd|*.CMD|*.bat|*.BAT|*.com|*.COM)
      argv=("$first") ;;                       # 原生可执行/批处理: CreateProcess 直接认
    *)
      # 脚本形态（sbt 的 bash 启动器、夹具脚本等）: 交给 bash 执行——CreateProcess 不认
      # 无扩展名的脚本，直接 spawn 会静默失败在 PATH 解析上。bash 执行脚本是同进程，
      # 因此启动器回报的 pid 就是被起进程本身。
      bash_win=$(cygpath -w "$BASH" 2>/dev/null || echo "$BASH")
      argv=("$bash_win" "$first") ;;
  esac
  argv+=("$@")
  local -a winargv
  mapfile -d '' -t winargv < <(os_win_argv "${argv[@]}")
  os_winproc launch --outpid "$outpid" --log "$log" -- "${winargv[@]}"
}

# 自身脱离: 用 bash 的 Windows 形路径 + 脚本的 Cygwin 形路径重启一份自己，父进程退出。
# 本函数**不返回**（与 mac 侧 exec 语义对齐：调用方的编排在子进程里继续）。
os_daemonize_self() {
  local self="$1" bash_win outpid log
  shift
  outpid="$NF_HOME/logs/restart-daemon-$$.pid"
  log="$NF_HOME/logs/restart-daemon-launch.log"
  mkdir -p "$NF_HOME/logs" 2>/dev/null
  bash_win=$(cygpath -w "$BASH" 2>/dev/null || echo "$BASH")
  os_winproc daemonize --outpid "$outpid" --log "$log" -- "$bash_win" "$self" "$@" || {
    echo "✗ 无法 daemonize（winproc daemonize 失败；日志 ${log}）" >&2; exit 1; }
  exit 0
}

# 已脱离判据: Windows 无 ppid==1 收养语义，用启动器注入的标记（见头注 3）。
os_self_is_detached() { [[ "${NEBFLOW_RESTART_DETACHED:-0}" == "1" ]]; }

# 本进程是否处在监听 PORT 的实例进程树内（winpid 空间逐级上行）。
os_in_instance_tree() {
  local port="$1" target me pp hops=0
  target=$(os_pid_on_port "$port" 2>/dev/null)
  [[ -z "$target" ]] && return 1
  me=$(os_self_pid)
  while [[ -n "$me" && "$me" != "0" && $hops -lt 64 ]]; do
    [[ "$me" == "$target" ]] && return 0
    pp=$(os_ppid "$me" 2>/dev/null)
    [[ -z "$pp" || "$pp" == "$me" ]] && return 1
    me="$pp"; hops=$((hops + 1))
  done
  return 1
}

# ---- 缺省路径（Windows 面） ----
# 仓目录: 本脚本部署在 <repo>/ops/bin/ 时由自身位置反推最稳（不再硬编码 macOS 家目录）。
os_default_repo_dir() {
  local dir="$NEBFLOW_BIN_DIR" parent
  parent="$(basename "$(dirname "$dir")")"
  if [[ "$(basename "$dir")" == "ops" ]]; then          # 仓内直跑: <repo>/ops/
    ( cd "$(dirname "$dir")" && pwd )
  elif [[ "$parent" == "ops" ]]; then                   # 部署位: <repo>/ops/bin/
    ( cd "$(dirname "$(dirname "$dir")")" && pwd )
  else                                                  # 已部署到数据根: ~/.stand/bin/
    pwd
  fi
}
os_default_home() { echo "${STAND_HOME:-${USERPROFILE:-$HOME}/.stand}"; }
os_default_canary_home() { echo "${STAND_HOME:-${USERPROFILE:-$HOME}/.stand}-canary"; }
os_default_tmpdir() { echo "${TMPDIR:-/tmp}"; }
os_default_sbt() { command -v sbt 2>/dev/null || echo sbt; }

# ---- v4.8（jar 形态适配批）: 指纹 / JVM 解析 / 装机形态可起性 ----
# 与 POSIX adapter 同一组契约。Windows 面多两条实测事实:
#   1) 装机的 JVM 一定是 **.exe**（stand.cmd 用 %JAVA_HOME%\bin\java.exe 或 where java 的
#      结果）；CreateProcess 不认无扩展名的裸名，所以这里的可起性判定必须落到文件存在，
#      不能只信 PATH 解析——否则 os_launch_detached 会在 PATH 解析上静默失败。
#   2) SHA-256 走 python hashlib（本机没有 shasum；certutil 输出格式随语言变化，不可解析）。
os_sha256() {
  "$(os_python)" - "$1" <<'PYEOF'
import hashlib, sys
h = hashlib.sha256()
with open(sys.argv[1], 'rb') as fh:
    for chunk in iter(lambda: fh.read(1 << 20), b''):
        h.update(chunk)
sys.stdout.write(h.hexdigest() + '\n')
PYEOF
}

os_default_java() {
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java.exe" ]]; then echo "$JAVA_HOME/bin/java.exe"
  else command -v java 2>/dev/null || echo java; fi
}

# 0=能起（并输出 ok）；1=不能起（原因在 stdout）。见头注 1：必须落到真实文件。
os_jar_launchable() {
  local java="$1" jar="$2" win
  [[ -n "$java" ]] || { echo "java 未解析（JAVA_HOME / PATH 都没有）"; return 1; }
  win="$java"
  if command -v cygpath >/dev/null 2>&1; then
    win=$(cygpath -w "$java" 2>/dev/null || echo "$java")
  fi
  [[ -f "$win" ]] || { echo "java 不是可执行文件（CreateProcess 不认裸名）: ${java}"; return 1; }
  [[ "$win" == *.exe || "$win" == *.EXE ]] || { echo "java 不是 .exe: ${win}"; return 1; }
  win="$jar"
  if command -v cygpath >/dev/null 2>&1; then
    win=$(cygpath -w "$jar" 2>/dev/null || echo "$jar")
  fi
  [[ -f "$win" ]] || { echo "候选 jar 不存在: ${jar}"; return 1; }
  echo ok
}
