# Stand Self-Hosted Windows CI Runner Setup & Control
# Idempotent, token-file-only setup for Windows x64 self-hosted GitHub Actions runner.
# Never stores, prints, or logs registration tokens in plaintext.

[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('install', 'register', 'start', 'status')]
    [string]$Action = 'status',

    [string]$RunnerDir = 'C:\stand-runner\win-1',
    [string]$WorkDir = 'C:\stand-runner\work\win-1',
    [string]$RunnerVersion = '2.338.2',
    [string]$RunnerUrl = $env:RUNNER_URL,
    [string]$RunnerName = $(if ($env:RUNNER_NAME) { $env:RUNNER_NAME } else { "$($env:COMPUTERNAME.ToLowerInvariant())-win-1" }),
    [string]$Labels = 'self-hosted,windows,x64,stand-windows',
    [string]$TokenFile = $(Join-Path $env:USERPROFILE '.stand-runner\secrets\runner_token'),
    [switch]$ForceReconfigure
)

$ErrorActionPreference = 'Stop'

function Test-Prerequisites {
    Write-Host '[check] Host toolchain prerequisites:'
    foreach ($cmd in @('git', 'java', 'node', 'npm', 'cargo', 'rustc')) {
        $found = Get-Command $cmd -ErrorAction SilentlyContinue
        if ($found) {
            Write-Host "  [ok] $cmd -> $($found.Source)"
        } else {
            Write-Warning "  [missing] $cmd not found in PATH"
        }
    }
    $wixCandle = 'C:\Program Files (x86)\WiX Toolset v3.14\bin\candle.exe'
    if (Test-Path $wixCandle) {
        Write-Host "  [ok] WiX 3.14 -> $wixCandle"
    } else {
        Write-Host '  [info] WiX 3.14 not present (only needed if package-windows is unfrozen)'
    }
}

function Install-RunnerBinary {
    New-Item -ItemType Directory -Force -Path $RunnerDir | Out-Null
    New-Item -ItemType Directory -Force -Path $WorkDir | Out-Null

    $runCmd = Join-Path $RunnerDir 'run.cmd'
    if (Test-Path $runCmd) {
        Write-Host "[install] Runner binary already present at $RunnerDir (skipping download)"
        return
    }

    $zipName = "actions-runner-win-x64-$RunnerVersion.zip"
    $zipPath = Join-Path $env:TEMP $zipName
    $urls = @(
        "https://ghfast.top/https://github.com/actions/runner/releases/download/v$RunnerVersion/$zipName",
        "https://gh-proxy.com/https://github.com/actions/runner/releases/download/v$RunnerVersion/$zipName",
        "https://github.com/actions/runner/releases/download/v$RunnerVersion/$zipName"
    )

    $downloaded = $false
    foreach ($u in $urls) {
        try {
            Write-Host "[install] Downloading runner v$RunnerVersion from $u ..."
            Invoke-WebRequest -Uri $u -OutFile $zipPath -UseBasicParsing
            $downloaded = $true
            break
        } catch {
            Write-Warning "[install] Download failed from $u : $($_.Exception.Message)"
        }
    }
    if (-not $downloaded) {
        throw "Failed to download actions-runner v$RunnerVersion from all mirrors."
    }

    Write-Host "[install] Extracting to $RunnerDir ..."
    Expand-Archive -Path $zipPath -DestinationPath $RunnerDir -Force
    Remove-Item -Path $zipPath -Force -ErrorAction SilentlyContinue
    Write-Host '[install] Runner binary ready.'
}

function Register-Runner {
    if (-not $RunnerUrl) {
        throw 'RUNNER_URL is required (pass -RunnerUrl https://github.com/<owner>/<repo> or set $env:RUNNER_URL).'
    }
    if (-not (Test-Path $TokenFile)) {
        throw "Owner-only token file not found: $TokenFile"
    }

    $configMarker = Join-Path $RunnerDir '.runner'
    if ((Test-Path $configMarker) -and (-not $ForceReconfigure)) {
        Write-Host "[register] Runner already configured ($configMarker exists). Pass -ForceReconfigure to re-register."
        return
    }

    $rawToken = (Get-Content -Path $TokenFile -Raw -Encoding UTF8).Trim()
    if ([string]::IsNullOrWhiteSpace($rawToken)) {
        throw "Token file is empty: $TokenFile"
    }

    $configCmd = Join-Path $RunnerDir 'config.cmd'
    if (-not (Test-Path $configCmd)) {
        throw "Runner binary not installed at $RunnerDir. Run with -Action install first."
    }

    Write-Host "[register] Registering runner '$RunnerName' with labels [$Labels] ..."
    $argList = @(
        '--unattended',
        '--url', $RunnerUrl,
        '--token', $rawToken,
        '--name', $RunnerName,
        '--labels', $Labels,
        '--work', $WorkDir,
        '--disableupdate',
        '--replace'
    )
    $rawToken = $null

    & $configCmd @argList
    if ($LASTEXITCODE -ne 0) {
        throw "Runner registration failed with exit code $LASTEXITCODE"
    }
    Write-Host '[register] Registration complete.'
}

function Start-Runner {
    $runCmd = Join-Path $RunnerDir 'run.cmd'
    $configMarker = Join-Path $RunnerDir '.runner'
    if (-not (Test-Path $runCmd)) {
        throw "Runner binary not installed at $RunnerDir. Run -Action install first."
    }
    if (-not (Test-Path $configMarker)) {
        throw "Runner not registered at $RunnerDir. Run -Action register first."
    }
    Write-Host "[start] Starting Windows self-hosted runner '$RunnerName' (workdir: $WorkDir) ..."
    & $runCmd
}

function Show-Status {
    Test-Prerequisites
    $configured = Test-Path (Join-Path $RunnerDir '.runner')
    $installed = Test-Path (Join-Path $RunnerDir 'run.cmd')
    Write-Host "[status] RunnerDir=$RunnerDir Installed=$installed Configured=$configured WorkDir=$WorkDir Labels=$Labels"
    $procs = Get-CimInstance Win32_Process -Filter "Name = 'Runner.Listener.exe' OR Name = 'Runner.Worker.exe'" -ErrorAction SilentlyContinue
    if ($procs) {
        $procs | Select-Object ProcessId, Name, CommandLine | Format-Table -AutoSize
    } else {
        Write-Host '[status] No active Runner.Listener.exe / Runner.Worker.exe process.'
    }
}

switch ($Action) {
    'install' {
        Test-Prerequisites
        Install-RunnerBinary
    }
    'register' {
        Install-RunnerBinary
        Register-Runner
    }
    'start' {
        Start-Runner
    }
    'status' {
        Show-Status
    }
}
