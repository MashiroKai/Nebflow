# Stand CI Self-Hosted Docker Runner (Plan A · M1)

## 1. Architecture
- **Host**: `DESKTOP-SPE3UDA` (Ultra 9 285K, 24 logical cores / 63 GB RAM) → WSL2 `StandBuild-Ubuntu2404` (24 cores / 31 GB RAM, Docker 29.10.1 with `docker.m.daocloud.io` mirror).
- **Zero-download runtime**:
  - Temurin 23 (default `JAVA_HOME`) + Temurin 21, both registered in `RUNNER_TOOL_CACHE=/opt/hostedtoolcache`.
  - Node `20.20.2` (via TUNA mirror) in `RUNNER_TOOL_CACHE` + `registry.npmmirror.com`.
  - Python 3 + `PyYAML==6.0.2`.
  - `sbt-launch` `1.10.10` (Aliyun Maven) + pre-warmed Coursier/sbt caches (`update` + `Test/update`).
  - `openspec` `2.0.0` (SHA-256 verified) at `/usr/local/bin/openspec`.
  - Playwright `1.62.0` (`chromium` + `webkit` + OS deps) at `/opt/pw-browsers`.
  - `ripgrep`, `lsof`, `git`, `curl`, `unzip`, `docker-ce-cli`.
  - `musl-tools` + Rust `stable` (`clippy`, `x86_64-unknown-linux-musl` target, TUNA crates.io sparse mirror) for zero-download `cli-rs` & `build-cli-rs` Linux musl builds.
  - GitHub Actions Runner `2.338.2` (`--disableupdate`) + 7 pre-baked actions in `/opt/actions-cache/_actions`.
  - `git insteadOf` rewriting `https://github.com/MashiroKai/Nebflow(.git)` → `ssh://git@ssh.github.com:443/MashiroKai/Nebflow` (deploy key mounted at `/run/secrets/github_deploy_key`, never baked into image).
- **DooD (`docker.sock`)**:
  - Mounts `/var/run/docker.sock:/var/run/docker.sock` (no DinD).
  - Each runner's `_work` is bind-mounted at the identical host & container path (`/var/lib/stand-runner/work/runner-N`) so `check-jdk-baseline.sh --jar ...` volume mounts work seamlessly.
  - `docker-test` detects `/.dockerenv` and probes sibling container IP on port `6138` instead of binding host port `6138`.

## 2. Usage
```bash
# Build image (from repo root inside WSL)
./ops/ci-runner/runner-ctl.sh build

# Local-only verification (no GitHub registration)
./ops/ci-runner/runner-ctl.sh local-run "sbt test"

# Start 4-instance runner fleet (1 job/instance, 6 CPU / 10 GB / 2048 pids cap each)
export RUNNER_URL="https://github.com/<owner>/<repo>"
# Place secrets (chmod 600) in /var/lib/stand-runner/secrets/{runner_token,github_deploy_key}
./ops/ci-runner/runner-ctl.sh up
./ops/ci-runner/runner-ctl.sh status
```

## 3. Windows Host Auto-Heal Plan (Read-Only Audit)
Existing Windows Scheduled Tasks on `DESKTOP-SPE3UDA`:
- `NebflowAutoStart` (`LogonTrigger`): `C:\Users\admin\AppData\Local\stand\stand.cmd start --no-browser --home "C:\Users\admin\.stand" --port 6138`
- `NebflowGuard` / `NebflowGuardTimer` (`LogonTrigger` + 2-min `TimeTrigger`): `nebflow-watchdog.win.ps1`
- `StandEngine` (`LogonTrigger`): `D:\stand-tmp\start-engine.cmd`

None of the existing tasks manage WSL or Docker. Minimal incremental integration (not applied in M1):
1. Add an independent Scheduled Task `StandCiRunners` (`AtLogOn` + optional 5-min guard) running `wsl.exe -d StandBuild-Ubuntu2404 --cd ~ -- bash -lc "service docker status >/dev/null 2>&1 || service docker start; cd /var/lib/stand-runner && docker compose -f docker-compose.yml up -d"`.
2. Keep `NebflowAutoStart` / `NebflowGuard*` / `StandEngine` untouched so engine availability is never coupled to CI runners.

## 4. Windows Self-Hosted Runner (`stand-windows`)
For Windows legs (`compile`, `smoke-test`, `build-cli-rs`, `startup-smoke`, `package-windows`), `ops/ci-runner/windows-runner-setup.ps1` provides idempotent setup and registration on `DESKTOP-SPE3UDA`:

- **Isolated paths**: installs to `C:\stand-runner\win-1` with workspace `C:\stand-runner\work\win-1` (never touches `D:\stand\stand` or `D:\stand-data`).
- **Owner-only token file**: reads the GitHub runner registration token strictly from `$env:USERPROFILE\.stand-runner\secrets\runner_token` (never writes or logs plaintext tokens).
- **Labels**: `self-hosted,windows,x64,stand-windows`.
- **GitHub Repository Variables**:
  - `CI_LINUX_RUNNER` = `stand-linux` (fallback: `ubuntu-latest`)
  - `CI_WINDOWS_RUNNER` = `stand-windows` (fallback: `windows-latest`)

```powershell
# 1. Create owner-only token file (do not commit or echo token)
New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\.stand-runner\secrets" | Out-Null
# Write token to "$env:USERPROFILE\.stand-runner\secrets\runner_token", then lock ACL:
icacls "$env:USERPROFILE\.stand-runner\secrets\runner_token" /inheritance:r /grant:r "$($env:USERNAME):(R,W)"

# 2. Check prerequisites & install runner binary
pwsh -File ops/ci-runner/windows-runner-setup.ps1 -Action install

# 3. Register with labels self-hosted,windows,x64,stand-windows
pwsh -File ops/ci-runner/windows-runner-setup.ps1 -Action register -RunnerUrl "https://github.com/<owner>/<repo>"

# 4. Start runner
pwsh -File ops/ci-runner/windows-runner-setup.ps1 -Action start
```
