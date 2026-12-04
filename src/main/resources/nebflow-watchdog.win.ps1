# nebflow-watchdog.win.ps1 — Windows Tier-2 守护巡检（宿主保护第一期 · 方案稿 4.2 / P1-4）
# =====================================================================
# 职责链（语义照抄 ops/bin/nebflow-watchdog.sh v3，进程原语换 Windows）：
#   HTTP 健康连续 N 次失败 → 【五态鉴别：DEAF / NOJUDGE / DEAD / FOREIGN / UNKNOWN】
#     → DEAD（确证真死：无引擎进程；或本实例进程死透/端口失守且日志陈旧）
#       ⇒ Stage1 拉起（经品牌 launcher `stand start` —— launcher winsort 选最新包，
#          登记去版本化；限速每小时 S1PerHour 次）
#     → 失聪 / 判据不可用 / 外人占口 / 楔死进程 ⇒ 一律「不动作 + WARN」（宁漏勿杀）
#   → 拉起失败 ⇒ 冷却 CooldownSec（默认 6h，镜像 v3 Stage2 外部修复冷却——
#     拉不起说明需要外部修理，循环硬闯只会烧资源）
#
# 「开机后引擎没起来」与「崩溃后死了」是同一判定路径：无引擎进程 = DEAD ⇒ 拉起
# （发现窗 = 调度节拍 × FailThreshold，默认 120s × 3 ≈ 6 分钟）。
#
# 边界（刻意，宁漏勿杀）：
#   - 本脚本**从不杀进程**。第一期 Windows 形态的 Stage1 只有「拉起」腿；「楔死进程
#     （本实例进程活着但端口失守且日志陈旧）」不杀不拉（拉第二个实例会和楔死进程
#     打架），只 WARN 等人工/apply——这是 v3「绝不误杀」取舍在 start-only 守护上的
#     直接镜像（v3 的 Stage1 是 restart.sh 杀树重启；Windows 无 SIGTERM，第一期不引杀）。
#   - 维护暂停旗标 <Home>\logs\watchdog-paused 只读不删（与 v3 同纪律：创建与删除
#     是 `stand stop` / `stand start` 的职责，本脚本只看它）；TTL 过期视为残留，恢复巡检。
#   - 防重叠锁 <Home>\logs\guard\lock（目录锁，45 分钟视为陈旧接管——与 v3 LOCK_STALE 同值）。
#   - 本脚本不读配置、不写配置、不碰登记任务；一切输入经参数进来（登记面在产品内）。
#
# 参数（产品登记面 GuardPlan 渲染；全部有缺省 = v3 常量，隔离演练只调节拍/阈值）：
#   -Home <dataRoot>            数据根（隔离实例 = 隔离根；决定日志/状态文件落点）
#   -Port <int>                 引擎端口
#   -Launcher <path>            品牌 launcher（stand.cmd）绝对路径——拉起永远经它选最新包
#   -FailThreshold 3            连续失败阈值（发现窗 = 调度节拍 × 此值）
#   -ProbeTimeoutSec 10         单次健康探针超时
#   -S1PerHour 2                每小时最多拉起次数（v3 S1_PER_HOUR）
#   -CooldownSec 21600          拉起失败后的冷却（v3 S2_COOLDOWN=6h）
#   -PauseTtlSec 7200           暂停旗标 TTL（v3 PAUSE_TTL_SECS=2h）
#   -DeafLogFreshSecs 600       日志新鲜窗（v3 DEAF_LOG_FRESH_SECS）
#   -LockStaleSec 2700          锁陈旧阈值（v3 LOCK_STALE=45min）
#
# 退出码：0 = 巡检完成（含「健康」「暂停」「失聪/外人/判据不可用不动作」）；
#         2 = 已执行拉起（成功）；3 = 拉起失败（已落冷却）；4 = 参数/环境不可用。
param(
    [Parameter(Mandatory = $true)][string]$EngineHome,
    [Parameter(Mandatory = $true)][int]$Port,
    [string]$Launcher = "",
    [int]$FailThreshold = 3,
    [int]$ProbeTimeoutSec = 10,
    [int]$S1PerHour = 2,
    [int]$CooldownSec = 21600,
    [int]$PauseTtlSec = 7200,
    [int]$DeafLogFreshSecs = 600,
    [int]$LockStaleSec = 2700
)

$ErrorActionPreference = "SilentlyContinue"

$LogDir = Join-Path $EngineHome "logs"
$WLog = Join-Path $LogDir "watchdog.log"
$GuardDir = Join-Path $LogDir "guard"
$LockDir = Join-Path $GuardDir "lock"
$PauseFlag = Join-Path $LogDir "watchdog-paused"
$FailsFile = Join-Path $GuardDir "wd-fails"
$S1Log = Join-Path $GuardDir "wd-stage1-history"
$CooldownFile = Join-Path $GuardDir "wd-cooldown-ts"
$NoticeFile = Join-Path $GuardDir "watchdog-restart-notice.json"
$HealthUrl = "http://127.0.0.1:$Port/api/health"

function Write-Wd([string]$line) {
    $stamp = (Get-Date).ToString("yyyy-MM-dd HH:mm:ss")
    Add-Content -Path $WLog -Value "[$stamp] $line" -Encoding UTF8
}

function File-AgeSec([string]$path) {
    # 文件 mtime 年龄（秒）；不可读返回 $null（判据不可用，禁据此判 DEAD）
    try {
        $item = Get-Item -LiteralPath $path -ErrorAction Stop
        return [int]((Get-Date) - $item.LastWriteTime).TotalSeconds
    } catch { return $null }
}

# ---- 防重叠锁（与 v3 同形：目录锁，陈旧接管） ----
New-Item -ItemType Directory -Force -Path $GuardDir | Out-Null
if (Test-Path -LiteralPath $LockDir) {
    $lockAge = File-AgeSec $LockDir
    if ($null -ne $lockAge -and $lockAge -lt $LockStaleSec) { exit 0 }
    Write-Wd "锁陈旧 ${lockAge}s，接管"
    Remove-Item -LiteralPath $LockDir -Recurse -Force
}
New-Item -ItemType Directory -Force -Path $LockDir | Out-Null

# ---- 维护暂停（旗标 TTL：过期旗视为残留，按非暂停路径继续；只读不删，与 v3 同纪律） ----
$pauseAge = File-AgeSec $PauseFlag
if ($null -ne $pauseAge) {
    if ($pauseAge -le $PauseTtlSec) {
        Write-Wd "暂停中（watchdog-paused 存在，age=${pauseAge}s）——健康不管，不动作"
        Set-Content -Path $FailsFile -Value "0" -Encoding ASCII
        Remove-Item -LiteralPath $LockDir -Recurse -Force
        exit 0
    }
    Write-Wd "暂停旗已过期（age=${pauseAge}s > TTL=${PauseTtlSec}s）——恢复巡检"
}

# ---- 健康探针（与 v3 同口径：200-399/401/403 = 在服） ----
$code = 0
try {
    $resp = Invoke-WebRequest -Uri $HealthUrl -UseBasicParsing -TimeoutSec $ProbeTimeoutSec
    $code = [int]$resp.StatusCode
} catch {
    # 非 2xx 抛异常；401/403 也算「在服」（端口有应答=有监听者；归属由五态鉴别管）
    if ($_.Exception.Response -ne $null) { $code = [int]$_.Exception.Response.StatusCode }
    else { $code = 0 }
}

if (($code -ge 200 -and $code -le 399) -or $code -eq 401 -or $code -eq 403) {
    $fails = 0
    if (Test-Path -LiteralPath $FailsFile) { $fails = [int](Get-Content $FailsFile -TotalCount 1) }
    if ($fails -gt 0) { Write-Wd "健康恢复 HTTP=$code（此前连续失败 $fails 次已复位）" }
    Set-Content -Path $FailsFile -Value "0" -Encoding ASCII
    Remove-Item -LiteralPath $LockDir -Recurse -Force
    exit 0
}

$fails = 0
if (Test-Path -LiteralPath $FailsFile) { $fails = [int](Get-Content $FailsFile -TotalCount 1) }
$fails += 1
Set-Content -Path $FailsFile -Value "$fails" -Encoding ASCII
Write-Wd "健康检查失败 #$fails HTTP=$code"

function Cleanup-Lock { Remove-Item -LiteralPath $LockDir -Recurse -Force }

if ($fails -lt $FailThreshold) { Cleanup-Lock; exit 0 }

# ---- 五态鉴别（照抄 v3 判据，Windows 原语） ----
# 监听者：Get-NetTCPConnection 优先，回退 netstat -ano 解析。
$listenerPid = $null
try {
    $conn = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction Stop |
        Select-Object -First 1
    if ($conn -ne $null) { $listenerPid = [int]$conn.OwningProcess }
} catch {
    $rows = netstat -ano | Select-String ":$Port\s.*LISTENING"
    foreach ($r in $rows) {
        $cols = ($r.Line -split "\s+") | Where-Object { $_ -ne "" }
        if ($cols.Count -ge 5) { $listenerPid = [int]$cols[-1]; break }
    }
}

$listenerCmd = $null
if ($null -ne $listenerPid) {
    try {
        $p = Get-CimInstance Win32_Process -Filter "ProcessId=$listenerPid" -ErrorAction Stop
        if ($p -ne $null) { $listenerCmd = $p.CommandLine }
    } catch { $listenerCmd = $null }
}

# 「像本实例」判据：命令行带本数据根路径（隔离实例钉自己的根，天然区分多实例）。
$homeMarker = $EngineHome
function Cmd-IsOurs([string]$cmd) {
    if ([string]::IsNullOrEmpty($cmd)) { return $false }
    return ($cmd.IndexOf($homeMarker, [System.StringComparison]::OrdinalIgnoreCase) -ge 0)
}

# 引擎进程面（无监听时用）：本数据根进程表里有没有活着的引擎
# （java/nebflow.Main --home <Home>）。探查方式 = Win32_Process 命令行含根路径 + java。
$engineAlive = $false
try {
    $procs = Get-CimInstance Win32_Process -Filter "Name like 'java%'" -ErrorAction Stop
    foreach ($pr in $procs) {
        if ($null -ne $pr.CommandLine -and (Cmd-IsOurs $pr.CommandLine)) { $engineAlive = $true; break }
    }
} catch { $engineAlive = $false }

# 日志新鲜度：多候选取最近 mtime（v3 ③ 同款；候选 = stand.log / nebflow.log）
$logBestAge = $null
foreach ($cand in @((Join-Path $LogDir "stand.log"), (Join-Path $LogDir "nebflow.log"))) {
    $age = File-AgeSec $cand
    if ($null -ne $age -and ($null -eq $logBestAge -or $age -lt $logBestAge)) { $logBestAge = $age }
}

$state = "UNKNOWN"; $detail = ""
if ($null -eq $listenerPid) {
    if (-not $engineAlive) {
        $state = "DEAD"; $detail = "无监听者且无本实例引擎进程（含开机后引擎没起来的形态）"
    } else {
        # 本实例进程活着但端口失守——楔死形态；第一期不杀不拉（宁漏勿杀，见头注）
        if ($null -eq $logBestAge) {
            $state = "NOJUDGE"; $detail = "进程活、端口失守、日志候选全不可读（禁判 DEAD）"
        } elseif ($logBestAge -le $DeafLogFreshSecs) {
            $state = "DEAF"; $detail = "进程活（本实例）、端口失守、日志新（可能在启动中/短暂抖动）"
        } else {
            $state = "WEDGED"; $detail = "进程活（本实例）、端口失守、日志陈旧——第一期不杀不拉，WARN 等人工/apply"
        }
    }
} else {
    if ([string]::IsNullOrEmpty($listenerCmd)) {
        $state = "NOJUDGE"; $detail = "监听者 pid=$listenerPid 命令行不可读（Windows 外姓 pid 形态），禁判 DEAD"
        Write-Wd "WARN 判据不可用（$detail）⇒ 本轮不动作、绝不杀"
        Cleanup-Lock; exit 0
    }
    if (-not (Cmd-IsOurs $listenerCmd)) {
        $state = "FOREIGN"; $detail = "监听者 pid=$listenerPid 非本实例（cmdline 无本数据根）"
        Write-Wd "WARN 端口 :$Port 被外姓进程占用（$detail；cmd=$($listenerCmd.Substring(0, [Math]::Min(120, $listenerCmd.Length)))）⇒ 不动作、绝不杀"
        Cleanup-Lock; exit 0
    }
    # 本实例进程 + HTTP 失败 + 有监听 = HTTP 层失聪候选；日志新鲜度裁决
    if ($null -eq $logBestAge) {
        $state = "NOJUDGE"; $detail = "本实例监听中但日志候选全不可读（禁判 DEAD）"
    } elseif ($logBestAge -le $DeafLogFreshSecs) {
        $state = "DEAF"; $detail = "本实例监听中、日志新（age=${logBestAge}s ≤ ${DeafLogFreshSecs}s）——活着但 HTTP 不可达"
    } else {
        # 有监听、日志陈旧、HTTP 失败：HTTP 层挂死的楔死形态——同上，不杀不拉
        $state = "WEDGED"; $detail = "本实例监听中、日志陈旧（age=${logBestAge}s）、HTTP 失败——第一期不杀不拉"
    }
}

Write-Wd "鉴别判据：日志候选=stand.log/nebflow.log 取最新，新鲜窗=${DeafLogFreshSecs}s ⇒ 本轮结论=$state（$detail）"

if ($state -ne "DEAD") {
    if ($state -eq "DEAF") { Write-Wd "WARN 判「失聪」⇒ 跳过拉起（绝不杀；fail 计数保留 #$fails、限速照旧）" }
    elseif ($state -eq "WEDGED") { Write-Wd "WARN 判「楔死」⇒ 第一期不杀不拉，等人工/apply（fail 计数保留 #$fails）" }
    else { Write-Wd "WARN 判「$state」⇒ 不动作、绝不杀（等人工/下一轮）" }
    Cleanup-Lock; exit 0
}

Write-Wd "鉴别结果=DEAD（真死：$detail）⇒ 进入 Stage1（拉起）"

# ---- Stage1：限速 + 冷却闸 + 经 launcher 拉起 ----
$now = [int][double]::Parse((Get-Date -UFormat %s))
$recent = 0
if (Test-Path -LiteralPath $S1Log) {
    $recent = (Get-Content $S1Log | Where-Object { [double]::Parse($_) -gt ($now - 3600) }).Count
}
if ($recent -ge $S1PerHour) {
    Write-Wd "Stage1 限速（近 1h 已 $recent 次 ≥ $S1PerHour）——本轮不拉起"
    Cleanup-Lock; exit 0
}
if (Test-Path -LiteralPath $CooldownFile) {
    $lastFail = 0
    try { $lastFail = [int](Get-Content $CooldownFile -TotalCount 1) } catch { $lastFail = 0 }
    if ($now - $lastFail -lt $CooldownSec) {
        Write-Wd "冷却中（上次拉起失败后 ${CooldownSec}s 内）——不拉起，等外部修理"
        Cleanup-Lock; exit 0
    }
}

if ([string]::IsNullOrEmpty($Launcher) -or -not (Test-Path -LiteralPath $Launcher)) {
    Write-Wd "ERROR 拉起入口不可用（Launcher 未给或不存在：'$Launcher'）——落冷却并等人工"
    Set-Content -Path $CooldownFile -Value "$now" -Encoding ASCII
    Cleanup-Lock; exit 3
}

function Read-OldPid([string]$homeDir) {
    $metaPath = Join-Path $homeDir ".pid.meta"
    if (Test-Path -LiteralPath $metaPath) {
        try {
            $meta = Get-Content -LiteralPath $metaPath -Raw -Encoding UTF8 | ConvertFrom-Json
            if ($null -ne $meta.pid -and [int64]$meta.pid -gt 0) { return [int64]$meta.pid }
        } catch {}
    }
    $pidPath = Join-Path $homeDir ".pid"
    if (Test-Path -LiteralPath $pidPath) {
        try {
            $raw = (Get-Content -LiteralPath $pidPath -TotalCount 1).Trim()
            if ($raw -match '^\d+$') { return [int64]$raw }
        } catch {}
    }
    return $null
}

function Find-CrashLog([string]$homeDir, $oldPid) {
    $jvmDir = Join-Path (Join-Path $homeDir "logs") "jvm"
    $candidates = @()
    if ($null -ne $oldPid) {
        $candidates += (Join-Path $jvmDir "hs_err_pid$oldPid.log")
        foreach ($tmpDir in @($env:TEMP, $env:TMP)) {
            if (-not [string]::IsNullOrEmpty($tmpDir)) {
                $candidates += (Join-Path $tmpDir "hs_err_pid$oldPid.log")
            }
        }
    }
    foreach ($c in $candidates) {
        if (Test-Path -LiteralPath $c) { return $c }
    }
    $cutoff = (Get-Date).AddMinutes(-30)
    $searchDirs = @($jvmDir)
    if (-not [string]::IsNullOrEmpty($env:TEMP)) { $searchDirs += $env:TEMP }
    foreach ($dir in $searchDirs) {
        if (Test-Path -LiteralPath $dir) {
            try {
                $latest = Get-ChildItem -LiteralPath $dir -Filter "hs_err_pid*.log" -File -ErrorAction SilentlyContinue |
                    Where-Object { $_.LastWriteTime -ge $cutoff } |
                    Sort-Object LastWriteTime -Descending |
                    Select-Object -First 1
                if ($null -ne $latest) { return $latest.FullName }
            } catch {}
        }
    }
    return $null
}

function Read-ExitClue([string]$homeDir, [string]$crashPath) {
    if (-not [string]::IsNullOrEmpty($crashPath) -and (Test-Path -LiteralPath $crashPath)) {
        try {
            $lines = Get-Content -LiteralPath $crashPath -TotalCount 40 -Encoding UTF8
            $picked = @()
            foreach ($l in $lines) {
                if ($l -match '^#\s*(A fatal error|EXCEPTION_|SIG[A-Z]+|Out of Memory|Problematic frame:)') {
                    $picked += ($l -replace '^#\s*', '').Trim()
                    if ($picked.Count -ge 2) { break }
                }
            }
            if ($picked.Count -gt 0) { return ($picked -join "; ") }
        } catch {}
        return "见崩溃日志 $crashPath"
    }
    $daemonOut = Join-Path (Join-Path $homeDir "logs") "daemon.out"
    if (Test-Path -LiteralPath $daemonOut) {
        try {
            $tail = Get-Content -LiteralPath $daemonOut -Tail 20 -Encoding UTF8 | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
            $errLine = $tail | Where-Object { $_ -match 'OutOfMemory|FATAL|Exception|Error' } | Select-Object -Last 1
            if ($null -ne $errLine) { return ("daemon.out: " + $errLine.Trim()) }
            $lastLine = $tail | Select-Object -Last 1
            if ($null -ne $lastLine) { return ("daemon.out: " + $lastLine.Trim()) }
        } catch {}
    }
    return "进程与监听端口均已消失（无 hs_err_pid 崩溃日志）"
}

function Resolve-NewPid([string]$homeDir, [int]$listenPort, $oldPid) {
    try {
        $conn = Get-NetTCPConnection -LocalPort $listenPort -State Listen -ErrorAction Stop | Select-Object -First 1
        if ($null -ne $conn -and [int64]$conn.OwningProcess -gt 0) { return [int64]$conn.OwningProcess }
    } catch {}
    $p = Read-OldPid $homeDir
    if ($null -ne $p -and $p -ne $oldPid) { return $p }
    return $null
}

$oldPid = Read-OldPid $EngineHome
$crashLogPath = Find-CrashLog $EngineHome $oldPid
$exitClue = Read-ExitClue $EngineHome $crashLogPath
$triggeredAt = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ssK")
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
$noticeObj = [ordered]@{
    schemaVersion = 1
    triggeredAt   = $triggeredAt
    stage         = "Stage1"
    failCount     = $fails
    oldPid        = $oldPid
    newPid        = $null
    exitClue      = $exitClue
    crashLogPath  = $crashLogPath
    engineHome    = $EngineHome
    port          = $Port
}
try {
    $noticeJson = $noticeObj | ConvertTo-Json -Compress
    [System.IO.File]::WriteAllText($NoticeFile, $noticeJson, $utf8NoBom)
} catch {}

Write-Wd "=== Stage1: 经 launcher 拉起（winsort 永远最新包）：$Launcher start --no-browser --home $EngineHome --port $Port ==="
$rc = 1
try {
    $out = & cmd /c "`"$Launcher`" start --no-browser --home `"$EngineHome`" --port $Port" 2>&1
    $rc = $LASTEXITCODE
} catch { $rc = 1 }
Add-Content -Path $S1Log -Value "$now" -Encoding ASCII

if ($rc -eq 0) {
    $newPid = Resolve-NewPid $EngineHome $Port $oldPid
    if (Test-Path -LiteralPath $NoticeFile) {
        try {
            $noticeObj["newPid"] = $newPid
            $updatedJson = $noticeObj | ConvertTo-Json -Compress
            [System.IO.File]::WriteAllText($NoticeFile, $updatedJson, $utf8NoBom)
        } catch {}
    }
    Write-Wd "Stage1 拉起完成（launcher rc=0，stand start 已等就绪；oldPid=$oldPid newPid=$newPid）"
    Set-Content -Path $FailsFile -Value "0" -Encoding ASCII
    Cleanup-Lock; exit 2
} else {
    if (Test-Path -LiteralPath $NoticeFile) {
        Remove-Item -LiteralPath $NoticeFile -Force -ErrorAction SilentlyContinue
    }
    Write-Wd "Stage1 拉起失败（launcher rc=$rc）——落冷却 ${CooldownSec}s，等外部修理"
    Set-Content -Path $CooldownFile -Value "$now" -Encoding ASCII
    Cleanup-Lock; exit 3
}
