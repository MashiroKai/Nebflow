#!/bin/bash
# stand-restart-os.sh — POSIX/macOS 平台适配层（stand-restart.sh 的 OS adapter）
#
# 定位（2026-11-28 跨平台复用批，作者裁定「复用 mac 的 stand-restart.sh --hot 作为
#   我们的重启方案」）: 本文件**只**承载「这台 OS 上怎么问进程表 / 怎么发信号 /
#   怎么把子进程放进独立会话 / 怎么读 mtime 与文件大小」这一层原语。
#   重启编排（编译预检 / canary / 杀手 / 进程表验证 / TW 排空 / 起新腿 / abort_guard /
#   通知 / 记账）**全部留在 ops/stand-restart.sh**，两侧共用同一份。
#   本层不含任何判定与分支策略：调用方决定先后与退让，本层如实回答。
#
# 契约（两侧 adapter 必须实现同一组函数；缺一个 = 启动期 fail-closed，见下）:
#   os_name                         平台上的人类可读名（记账用）
#   os_python                       python 解释器命令（python3 / python）
#   os_pid_on_port PORT             该端口第一个 LISTEN 的 pid（winpid 同义面）
#   os_pids_on_port PORT            该端口全部 LISTEN 的 pid
#   os_pid_cmdline PID              pid 的命令行（身份核验用；读不到 = 空串 ≠ 判死）
#   os_alive PID                    进程是否存活（0=活）
#   os_ppid PID                     父 pid
#   os_etime PID                    已运行时长（记账用，人读）
#   os_children PID                 pid 的直接子进程（逐行）
#   os_proc_table                   "pid ppid" 全表（树快照用）
#   os_term PID                     优雅终止尝试（mac: SIGTERM）
#   os_kill PID                     强制终止（mac: SIGKILL）
#   os_pids_with_cwd DIR            工作目录在 DIR（或其后代）的进程（R6 窄域清扫）
#   os_mtime FILE                   文件 mtime（epoch 秒；读不到 = 空）
#   os_size FILE                    文件字节数（读不到 = 0）
#   os_strict_bind_free PORT        SO_REUSEADDR=0 的严格 bind 探测（0=可用）
#   os_launch_detached OUTPID LOG ARGV...   起一个脱离调用者的进程；pid 写 OUTPID
#   os_daemonize_self SELF ARGV...  把编排进程自身脱离调用者（本函数不返回）
#   os_self_is_detached             本进程是否已脱离调用者（0=已脱离）
#   os_in_instance_tree PORT        本进程是否处在监听 PORT 的实例进程树内
#   os_default_repo_dir             仓目录缺省值
#   os_default_home                 数据根缺省值
#   os_default_canary_home          canary 数据根缺省值
#   os_default_tmpdir               临时目录缺省值
#   os_default_sbt                  sbt 命令缺省值
#
# 纪律:
#   - 本文件只定义函数与常量，**不得**有顶层副作用（不 cd、不 echo、不 trap）。
#   - 全部函数在 set -u 下不得触碰未绑定变量；被调方传错参数应返回非 0 而不是崩。
#   - macOS 侧的每个函数体都逐字取自 v4.6 脚本原实现（见 ops/stand-restart.sh
#     历史），行为等价是本批的硬要求。

# ---- 平台身份与解释器 ----
os_name() { echo "darwin/posix"; }

# 本平台的启动器/脱离 helper（调用方据此做 fail-fast；Windows 侧无 fork/setsid 因此为空）
os_required_helpers() { echo "stand-setsid-exec.py stand-daemonize.py"; }

os_python() {
  if command -v python3 >/dev/null 2>&1; then echo python3; else echo python; fi
}

# ---- 端口 → 监听进程（原 pid_on_port 逐字搬移） ----
os_pid_on_port() { lsof -nP -tiTCP:"$1" -sTCP:LISTEN 2>/dev/null | head -1; }
os_pids_on_port() { lsof -nP -tiTCP:"$1" -sTCP:LISTEN 2>/dev/null; }

# ---- 进程表 ----
os_self_pid() { echo "$$"; }
os_pid_cmdline() { ps -p "$1" -o command= 2>/dev/null; }
os_alive() { kill -0 "$1" 2>/dev/null; }
os_ppid() { ps -o ppid= -p "$1" 2>/dev/null | tr -d ' '; }
os_etime() { ps -p "$1" -o etime= 2>/dev/null | xargs echo; }
os_children() { pgrep -P "$1" 2>/dev/null; }
# pid ppid 全表（wait_tree_dead 的树快照输入）。mac 侧用 ps 的 -ax 组合。
os_proc_table() { ps -o ppid=,pid= -ax 2>/dev/null; }

# ---- 信号（mac 侧 = 真信号） ----
os_term() { kill -TERM "$1" 2>/dev/null; }
os_kill() { kill -KILL "$1" 2>/dev/null; }

# ---- R6 窄域清扫: cwd 在 DIR 的进程（mac 有 lsof 的 cwd 面；逐字搬移原实现） ----
os_pids_with_cwd() {
  python3 - "$1" "${2:-$$}" <<'PYEOF'
import subprocess, sys
target = sys.argv[1].rstrip('/')   # lsof 输出的路径不带尾斜杠——等值比或「目录/」前缀比
self_pid = sys.argv[2]
try:
    out = subprocess.run(['lsof', '-Fn', '-d', 'cwd'],
                         capture_output=True, text=True).stdout
except Exception:
    sys.exit(0)
cand = []
pid = None
for line in out.splitlines():
    if line.startswith('p'):
        pid = line[1:]
    elif line.startswith('n') and pid:
        path = line[1:]
        if path == target or path.startswith(target + '/'):
            cand.append(pid)
        pid = None
if not cand:
    sys.exit(0)
# 类型过滤：只留 sbt/scala/java（含 launcher 脚本），不碰编辑器/终端等无关进程
try:
    psout = subprocess.run(['ps', '-ax', '-o', 'pid=,comm='],
                           capture_output=True, text=True).stdout
except Exception:
    sys.exit(0)
comms = {}
for line in psout.splitlines():
    parts = line.split(None, 1)
    if len(parts) == 2:
        comms[parts[0]] = parts[1].lower()
for p in cand:
    if p == self_pid:
        continue
    comm = comms.get(p, '')
    base = comm.rsplit('/', 1)[-1]
    if base.startswith(('sbt', 'scala', 'java')):
        print(p)
PYEOF
}

# ---- 文件事实（BSD stat） ----
os_mtime() { stat -f %m "$1" 2>/dev/null; }
os_size() { stat -f %z "$1" 2>/dev/null; }

# ---- TIME_WAIT 排空探测（严格 bind: SO_REUSEADDR=0） ----
os_strict_bind_free() {
  python3 - "$1" <<'PYEOF'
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
# 脱离启动: fork 后原进程退出、子进程被 launchd 收养（ppid=1）并 setsid 新会话——
# 与 v4.1 A / v4.6 start_new_leg 完全同一手法，只是把 pid 交给调用方（OUTPID）。
# 调用方先 cd 到目标目录、先设置 NEBFLOW_* 环境（与改前一致）。
os_launch_detached() {
  local outpid="$1" log="$2" pid
  shift 2
  nohup "$(os_python)" "$NEBFLOW_BIN_DIR/stand-setsid-exec.py" "$@" > "$log" 2>&1 &
  pid=$!
  disown 2>/dev/null || true
  printf '%s' "$pid" > "$outpid"
}

# 自身脱离: 不返回（exec 到 daemonize helper，helper 再 exec 回本脚本）。
os_daemonize_self() {
  local self="$1"
  shift
  exec "$(os_python)" "$NEBFLOW_BIN_DIR/stand-daemonize.py" "$self" "$@"
}

# 是否已脱离调用方: mac 判据是 ppid==1（launchd 收养），与 v4.5 M2 逐字一致。
os_self_is_detached() { [[ "$(os_ppid $$)" == "1" ]]; }

# 本进程是否处在监听 PORT 的实例进程树内（v4.1 缺陷 A 的判定，逐字一致）。
os_in_instance_tree() {
  local port="$1" port_pid me pp
  port_pid=$(os_pid_on_port "$port" 2>/dev/null)
  [[ -z "$port_pid" ]] && return 1
  me=$$
  while [[ -n "$me" && "$me" != "1" ]]; do
    [[ "$me" == "$port_pid" ]] && return 0
    pp=$(os_ppid "$me" 2>/dev/null)
    [[ -z "$pp" || "$pp" == "$me" ]] && return 1
    me="$pp"
  done
  return 1
}

# ---- 缺省路径 ----
os_default_repo_dir() { echo "$HOME/Claude code/Stand"; }
os_default_home() { echo "${STAND_HOME:-$HOME/.stand}"; }
os_default_canary_home() { echo "$HOME/.nebflow-canary"; }
os_default_tmpdir() { echo "/tmp"; }
# sbt 收口: ~/.stand/bin/sbt 存在就用它（本机设置层垫片），否则 PATH 的 sbt。
os_default_sbt() {
  if [[ -x "$HOME/.stand/bin/sbt" ]]; then echo "$HOME/.stand/bin/sbt"
  else command -v sbt 2>/dev/null || echo sbt; fi
}

# 进程创建时刻（epoch ms）：本平台没有「进程创建时间」的直接原语，用 ps 的 etime 反推
# （秒级精度——够判「新 boot 与旧 boot 不同」，不做时钟对齐用）。
os_proc_start_ms() {
  local pid="$1" et secs
  et=$(ps -p "$pid" -o etime= 2>/dev/null | tr -d ' ') || return 0
  [[ -n "$et" ]] || return 0
  secs=$(printf '%s\n' "$et" | awk -F'[-:]' '{
    if (NF == 4) print $1 * 86400 + $2 * 3600 + $3 * 60 + $4;
    else if (NF == 3) print $1 * 3600 + $2 * 60 + $3;
    else if (NF == 2) print $1 * 60 + $2;
    else print $1 }')
  [[ -n "$secs" ]] || return 0
  echo $(( ($(date +%s) - secs) * 1000 ))
}

# ---- v4.8（jar 形态适配批）: 指纹 / JVM 解析 / 装机形态可起性 ----
# 契约与 Windows adapter 同一组（见 stand-restart-os.win.sh 同名段）：本层只回答「这道
# 原语在本平台长什么样」，判不判、怎么判仍由 stand-restart.sh 独家持有。
# 指纹: 候选身份的唯一判据（同版号不同产物是常态，版本号不作身份）。
os_sha256() { shasum -a 256 "$1" 2>/dev/null | awk '{print $1}'; }
os_default_java() {
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]]; then echo "$JAVA_HOME/bin/java"
  else command -v java 2>/dev/null || echo java; fi
}
# 装机形态（java -jar <candidate> ...）在本平台能不能起：0=能，1=不能并给出原因。
os_jar_launchable() {
  local java="$1" jar="$2"
  [[ -n "$java" ]] || { echo "java 未解析（JAVA_HOME / PATH 都没有）"; return 1; }
  if [[ "$java" == */* ]]; then
    [[ -x "$java" ]] || { echo "java 不可执行: ${java}"; return 1; }
  else
    command -v "$java" >/dev/null 2>&1 || { echo "java 不在 PATH: ${java}"; return 1; }
  fi
  [[ -r "$jar" ]] || { echo "候选 jar 不可读: ${jar}"; return 1; }
  echo ok
}
