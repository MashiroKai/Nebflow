# watchdog-win-notice.test.ps1 — 验证 Windows 看门狗 Stage1 成功写出结构化通知、失败不留残余
$ErrorActionPreference = "Stop"

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$WatchdogScript = Join-Path $RepoRoot "src\main\resources\nebflow-watchdog.win.ps1"
if (-not (Test-Path -LiteralPath $WatchdogScript)) {
    throw "Missing watchdog script: $WatchdogScript"
}

$TempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("wd-win-test-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $TempRoot | Out-Null

function Assert-True([bool]$cond, [string]$msg) {
    if (-not $cond) { throw "ASSERTION FAILED: $msg" }
}

try {
    # ---- Case 1: Stage1 成功路径 ----
    $homeOk = Join-Path $TempRoot "home-ok"
    $logsOk = Join-Path $homeOk "logs"
    $jvmOk = Join-Path $logsOk "jvm"
    $guardOk = Join-Path $logsOk "guard"
    New-Item -ItemType Directory -Force -Path $jvmOk, $guardOk | Out-Null

    Set-Content -Path (Join-Path $homeOk ".pid.meta") -Value '{"startedBy":"launcher","mode":"daemon","pid":36400}' -Encoding UTF8
    Set-Content -Path (Join-Path $jvmOk "hs_err_pid36400.log") -Value @(
        "#",
        "# A fatal error has been detected by the Java Runtime Environment:",
        "#",
        "#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x00007ffb12345678, pid=36400, tid=1234",
        "#"
    ) -Encoding UTF8
    Set-Content -Path (Join-Path $guardOk "wd-fails") -Value "2" -Encoding ASCII

    $okLauncher = Join-Path $TempRoot "launcher-ok.cmd"
    Set-Content -Path $okLauncher -Value "@echo off`r`nexit /b 0`r`n" -Encoding ASCII

    & powershell -NoProfile -ExecutionPolicy Bypass -File $WatchdogScript `
        -EngineHome $homeOk -Port 59991 -Launcher $okLauncher -FailThreshold 3 -ProbeTimeoutSec 1
    $rcOk = $LASTEXITCODE
    Assert-True ($rcOk -eq 2) "Expected Stage1 success exit code 2, got $rcOk"

    $noticePath = Join-Path $guardOk "watchdog-restart-notice.json"
    Assert-True (Test-Path -LiteralPath $noticePath) "Expected notice JSON at $noticePath"

    $bytes = [System.IO.File]::ReadAllBytes($noticePath)
    Assert-True (-not ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)) "Notice JSON must not have UTF-8 BOM"

    $parsed = Get-Content -LiteralPath $noticePath -Raw -Encoding UTF8 | ConvertFrom-Json
    Assert-True ($parsed.schemaVersion -eq 1) "schemaVersion should be 1"
    Assert-True ($parsed.stage -eq "Stage1") "stage should be Stage1"
    Assert-True ($parsed.failCount -eq 3) "failCount should be 3, got $($parsed.failCount)"
    Assert-True ($parsed.oldPid -eq 36400) "oldPid should be 36400, got $($parsed.oldPid)"
    Assert-True ($parsed.crashLogPath -like "*hs_err_pid36400.log") "crashLogPath should point to hs_err_pid36400.log, got $($parsed.crashLogPath)"
    Assert-True ($parsed.exitClue -like "*EXCEPTION_ACCESS_VIOLATION*") "exitClue should include EXCEPTION_ACCESS_VIOLATION, got $($parsed.exitClue)"
    Assert-True (-not [string]::IsNullOrWhiteSpace($parsed.triggeredAt)) "triggeredAt should be non-empty"

    # ---- Case 2: Stage1 失败路径 ----
    $homeFail = Join-Path $TempRoot "home-fail"
    $guardFail = Join-Path (Join-Path $homeFail "logs") "guard"
    New-Item -ItemType Directory -Force -Path $guardFail | Out-Null
    Set-Content -Path (Join-Path $guardFail "wd-fails") -Value "2" -Encoding ASCII

    $failLauncher = Join-Path $TempRoot "launcher-fail.cmd"
    Set-Content -Path $failLauncher -Value "@echo off`r`nexit /b 1`r`n" -Encoding ASCII

    & powershell -NoProfile -ExecutionPolicy Bypass -File $WatchdogScript `
        -EngineHome $homeFail -Port 59992 -Launcher $failLauncher -FailThreshold 3 -ProbeTimeoutSec 1
    $rcFail = $LASTEXITCODE
    Assert-True ($rcFail -eq 3) "Expected Stage1 failure exit code 3, got $rcFail"

    $failNoticePath = Join-Path $guardFail "watchdog-restart-notice.json"
    Assert-True (-not (Test-Path -LiteralPath $failNoticePath)) "Failed Stage1 must not leave watchdog-restart-notice.json"
    Assert-True (Test-Path -LiteralPath (Join-Path $guardFail "wd-cooldown-ts")) "Failed Stage1 must write wd-cooldown-ts"

    Write-Host "PASS: watchdog-win-notice.test.ps1 (Stage1 success + failure paths)"
} finally {
    Remove-Item -LiteralPath $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
}
