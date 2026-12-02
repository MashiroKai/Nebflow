# stand CLI - PowerShell launcher (Authoritative bundled template)
try {
    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8
    $OutputEncoding = [System.Text.Encoding]::UTF8
} catch {}

# >>> WINSORT-BEGIN v1 (version-order jar pick) >>>
function Get-NebflowJarVersionKey {
    param([string]$Name)
    $m = [regex]::Match($Name, '-assembly-(\d{4})\.(\d{1,2})\.(\d{1,2})(?:\.(\d+))?(?:-beta\.(\d+))?\.jar$')
    if (-not $m.Success) {
        $m = [regex]::Match($Name, '-assembly-(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-beta\.(\d+))?\.jar$')
    }
    if (-not $m.Success) { return $null }
    $seq = 0
    if ($m.Groups[4].Success) { $seq = [int]$m.Groups[4].Value }
    elseif ($m.Groups[5].Success) { $seq = [int]$m.Groups[5].Value }
    return [pscustomobject]@{
        Year  = [int]$m.Groups[1].Value
        Month = [int]$m.Groups[2].Value
        Day   = [int]$m.Groups[3].Value
        Seq   = $seq
    }
}
function Get-NebflowNewestJar {
    param([object[]]$Candidates)
    $ranked = @()
    foreach ($c in @($Candidates)) {
        if ($null -eq $c) { continue }
        $k = Get-NebflowJarVersionKey $c.Name
        if ($null -eq $k) { continue }
        $ranked += [pscustomobject]@{ Jar = $c; Year = $k.Year; Month = $k.Month; Day = $k.Day; Seq = $k.Seq }
    }
    if (@($ranked).Count -eq 0) { return $null }
    return ($ranked | Sort-Object Year, Month, Day, Seq | Select-Object -Last 1).Jar
}
# <<< WINSORT-END v1 <<<

$jar = $null
if ($env:STAND_JAR -and (Test-Path $env:STAND_JAR)) {
    $jar = Get-Item $env:STAND_JAR
}
if (-not $jar) {
    $curPtr = Join-Path $PSScriptRoot "current-version"
    if (Test-Path $curPtr) {
        $sv = (Get-Content $curPtr -TotalCount 1 -ErrorAction SilentlyContinue)
        if ($sv) {
            $sv = $sv.Trim()
            $cand = Join-Path $PSScriptRoot "versions\$sv\stand-assembly-$sv.jar"
            if (Test-Path $cand) { $jar = Get-Item $cand }
            else {
                $flat = Join-Path $PSScriptRoot "stand-assembly-$sv.jar"
                if (Test-Path $flat) { $jar = Get-Item $flat }
            }
        }
    }
}
if (-not $jar) {
    $jarCandidates = @(Get-ChildItem "$PSScriptRoot\stand-assembly-*.jar" -ErrorAction SilentlyContinue) + @(Get-ChildItem "$PSScriptRoot\nebflow-assembly-*.jar" -ErrorAction SilentlyContinue)
    $jar = Get-NebflowNewestJar $jarCandidates
}
if (-not $jar) {
    Write-Host "ERROR: stand JAR not found in $PSScriptRoot" -ForegroundColor Red
    exit 1
}

$javaExe = "$env:LOCALAPPDATA\.stand\jdk-21\bin\java.exe"
if (-not (Test-Path $javaExe)) {
    $pinned = Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium\jdk-21*-hotspot\bin\java.exe", "$env:ProgramFiles\Temurin\jdk-21*\bin\java.exe", "$env:ProgramFiles\Java\jdk-21*\bin\java.exe" -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($pinned) { $javaExe = $pinned.FullName } else { $javaExe = "java" }
}
$javaMajor = 0
try {
    $verOut = & $javaExe -version 2>&1 | Out-String
    $verMatch = [regex]::Match($verOut, '"(\d+)')
    if ($verMatch.Success) {
        $javaMajor = [int]$verMatch.Groups[1].Value
        if ($javaMajor -eq 1) {
            $verMatch2 = [regex]::Match($verOut, '"1\.(\d+)')
            if ($verMatch2.Success) { $javaMajor = [int]$verMatch2.Groups[1].Value }
        }
    }
} catch {}
if ($javaMajor -lt 21) {
    Write-Host "ERROR: Java 21+ is required, but the launcher java is: $javaExe" -ForegroundColor Red
    Write-Host "  Install:  winget install --id EclipseAdoptium.Temurin.21.JDK -e" -ForegroundColor Red
    Write-Host "  Download: https://adoptium.net/temurin/releases/?version=21" -ForegroundColor Red
    Write-Host "  Then re-run: stand <command>" -ForegroundColor Red
    exit 11
}
& $javaExe "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" --add-opens java.base/java.lang=ALL-UNNAMED -jar $jar.FullName @args
exit $LASTEXITCODE
