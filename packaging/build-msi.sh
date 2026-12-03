#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# [FROZEN 2026-09-06] Desktop packaging sealed (script-install-release v2, batch 5)
# Zero code changes below this header - file kept byte-identical for the
# certificate-era restore, except the explicitly authorized weixin-sidecar-bundled
# payload-only addition (Spider, 2026-12-03; author authorization based on the
# 2026-12-03 ruling “内置并自动拉起（推荐）”). No unrelated packaging changes.
# See:
#   - ~/.nebflow/memory/aliyun-icp.md  (ICP baseline; replaces the retired
#     desktop-trust-and-icp-filing-plan.md Spec, untracked 2026-09-08)
#   - ~/.nebflow/memory/script-install-release.md  (script-install ruling;
#     replaces the retired script-install-release-v2.md Spec section 2.7)
# CI package jobs (release.yml / auto-release.yml) are disabled via `if: false`.
# Restore = certificates + CI notarytool/signtool integration, then unseal CI.
# G3 audit note: AutoStartService only branches on `.app/Contents` (jpackage
# bundle detection); under the script/jar layout it falls back to the classic
# `java -jar` template - no jpackage launcher hard-coupling, backward
# compatible, no runtime changes needed for the freeze.
# [2026-09-10] JDK baseline 17 -> 21 (declaration only): the requirement text
# below plus a build-machine JDK assertion before jlink (A5 §4.3). Bundle
# layout and packaging flow unchanged.
# [2026-09-11] R5 delete-guard residue fix (guard-only insertion): lib/delguard.sh
# now blacklist-checks every default allow-root ($PWD, /tmp, $TMPDIR) and the
# allow-root itself before any rm -rf; no change to this script's bundle layout,
# staging or packaging flow.
# [2026-09-13] Spec pointers above repointed to their live landing spots: both
# .nebflow/Spec files were untracked on 2026-09-08 (commit 4f285811), so the
# originals recover via `git show 4f285811^:<path>`. Freeze semantics unchanged.
# [2026-09-17] WINSORT (author ruling, batch winsort): the fat-jar PICK line only
# was unsealed, to select by parsed version order instead of name order (the date
# scheme strips leading zeros, so "2026.10.5" sorts before "2026.9.19" as a
# string). Bundle layout / staging / packaging flow stay frozen and unchanged.
# ----------------------------------------------------------------------------
# Build the Windows .msi of Nebflow from the sbt-assembly fat jar via jpackage.
#
# Usage: packaging/build-msi.sh [--jar-dir DIR] [--out DIR] [--stage-only]
#   --jar-dir    directory containing nebflow-assembly-*.jar (default target/scala-3.5.2)
#   --out        output directory for the .msi (default build/dist)
#   --stage-only stop after staging build/jpackage-input (local verification
#                on non-Windows machines — asserts the bundled dependency
#                layout without invoking jpackage/WiX)
#
# Requirements: JDK 21+ (jpackage + jlink), WiX 3.x (candle.exe/light.exe) on
# PATH — WiX is a HARD dependency of jpackage msi/exe targets. WiX 3.14 pairs
# with JDK <= 23 (JDK 24+ wants WiX 4/5); install via:
#   choco install wixtoolset --version=3.14.1.2728 -y
# Unsigned msi triggers SmartScreen "unknown publisher" on first install —
# documented on the website download page; Certum OSS cert is the cheap fix.
#
# Runs on windows runners via git-bash and on developer machines via Git Bash.
set -euo pipefail

# ── 删除守卫（R5）：所有 rm -rf 目标先过 delguard 断言（入参处 + 删除点各一次）──
# 口径与负控入口见 packaging/lib/delguard.sh；DRY_RUN=1 只断言不删。
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)/lib/delguard.sh"

# ── Brand values (L2 rebrand): repo-root brand.conf is the only edit point ──
# Parser parity with project/Branding.scala and runtime nebflow.core.Branding:
# `key = value`, full-line '#' comments, ` # ` starts an inline comment.
BRAND_CONF="$(cd "$(dirname "$0")/.." && pwd)/brand.conf"
brand_value() {
  sed -n "s/^$1[[:space:]]*=[[:space:]]*//p" "$BRAND_CONF" | sed 's/[[:space:]]#.*$//; s/[[:space:]]*$//' | head -1
}
PRODUCT_NAME="$(brand_value productName)"
LOWER_NAME="$(brand_value lowerName)"

JAR_DIR="target/scala-3.5.2"
OUT="build/dist"
STAGE_ONLY=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --jar-dir) JAR_DIR="$2"; shift 2 ;;
    --out)
      [ $# -ge 2 ] || { echo "build-msi.sh: --out requires an argument (e.g. --out build/dist)" >&2; exit 2; }
      OUT="$2"
      # 入参即断言（fail-fast）：非空 / 非 `/` / 非 $HOME / 非用户目录根 / 在允许落点根之下
      delguard_assert_paths "option --out" "$OUT" || { echo "build-msi.sh: --out target rejected by delguard -> abort" >&2; exit 2; }
      shift 2 ;;
    --stage-only) STAGE_ONLY=1; shift ;;
    *) echo "unknown option: $1" >&2; exit 1 ;;
  esac
done

# >>> WINSORT-BEGIN v1 (version-order jar pick) >>>
# Name order != version order: the date scheme deliberately strips leading zeros
# (Windows version fields reject them), so as plain strings "2026.10.5" sorts
# BEFORE "2026.9.19". Rank the candidates by the parsed numeric tuple and take
# the max. Version core = the SAME contract as packaging/app-version.sh:21
#   ([0-9]{4})\.([0-9]{1,2})\.([0-9]{1,2})(-beta\.[0-9]+)?
# The -beta.N tail is the same-day sequence (O-3), i.e. the tuple's 4th field.
# Legacy semver shapes (1.4.1-beta.56) are ranked by the same 4-field tuple, so
# the order is total and deterministic. A name that parses as neither is
# EXCLUDED - deliberately NO silent fall back to name order: the caller's
# existing "jar not found" error path then fires.
_winsort_jar_key() { # <jar path> -> fixed-width numeric key (year,month,day,seq); rc=1 if unparseable
  local _base="${1:-}" _re
  _base="${_base##*/}"
  _re='-assembly-([0-9]{4})\.([0-9]{1,2})\.([0-9]{1,2})(-beta\.([0-9]+))?\.jar$'
  if [[ $_base =~ $_re ]]; then
    printf '%04d%03d%03d%06d' "$((10#${BASH_REMATCH[1]}))" "$((10#${BASH_REMATCH[2]}))" "$((10#${BASH_REMATCH[3]}))" "$((10#${BASH_REMATCH[5]:-0}))"
    return 0
  fi
  _re='-assembly-([0-9]+)\.([0-9]+)\.([0-9]+)(-beta\.([0-9]+))?\.jar$'
  if [[ $_base =~ $_re ]]; then
    printf '%04d%03d%03d%06d' "$((10#${BASH_REMATCH[1]}))" "$((10#${BASH_REMATCH[2]}))" "$((10#${BASH_REMATCH[3]}))" "$((10#${BASH_REMATCH[5]:-0}))"
    return 0
  fi
  return 1
}
_winsort_pick_newest() { # stdin: one candidate path per line -> prints the newest one
  local _cand _key _best='' _best_key=''
  while IFS= read -r _cand; do
    [ -n "$_cand" ] || continue
    _key=$(_winsort_jar_key "$_cand") || continue
    if [ -z "$_best_key" ] || [ "$_key" \> "$_best_key" ]; then
      _best="$_cand"; _best_key="$_key"
    fi
  done
  [ -n "$_best" ] && printf '%s\n' "$_best"
  return 0
}
# <<< WINSORT-END v1 <<<

JAR=$(ls "$JAR_DIR"/${LOWER_NAME}-assembly-*.jar 2>/dev/null | _winsort_pick_newest || true)
if [[ -z "$JAR" ]]; then
  echo "ERROR: no ${LOWER_NAME}-assembly-*.jar in $JAR_DIR — run 'sbt assembly' first." >&2
  exit 1
fi
if [[ $STAGE_ONLY -eq 0 ]]; then
  if ! command -v jpackage >/dev/null 2>&1; then
    echo "ERROR: jpackage not on PATH — install JDK 21+ or set JAVA_HOME." >&2
    exit 1
  fi
  if ! command -v candle >/dev/null 2>&1; then
    echo "ERROR: candle.exe (WiX 3.x) not on PATH — jpackage msi hard-depends on WiX." >&2
    echo "       choco install wixtoolset --version=3.14.1.2728 -y" >&2
    exit 1
  fi
fi

RAW_VERSION=$(cat VERSION)
APP_VERSION=$(packaging/app-version.sh)

STAGE="build/jpackage-input"
RUNTIME="build/runtime"
CACHE="build/cache"
# 删除点二次断言（含 STAGE/RUNTIME 常量）：任一不通过即 exit 2，绝不降级执行
delguard_rm_rf "pre-clean" "$STAGE" "$OUT" "$RUNTIME" || { echo "build-msi.sh: pre-clean rejected by delguard -> abort" >&2; exit 2; }
mkdir -p "$STAGE" "$OUT"
cp "$JAR" "$STAGE/"

extract_zip() { # extract_zip <zip> <dest-dir>
  if command -v unzip >/dev/null 2>&1; then
    unzip -q -o "$1" -d "$2"
  else
    powershell -NoProfile -Command "Expand-Archive -LiteralPath '$1' -DestinationPath '$2' -Force"
  fi
}

# ── Authorized weixin-sidecar-bundled payload (Spider, 2026-12-03) ───────────
# Node.js 22.20.0 Windows x64 official archive; expected SHA-256 is from the
# versioned official SHASUMS256.txt. Sidecar assets are this repo's pinned source
# files with fixed SHA-256 values. Fail closed on any missing/mismatched input.
NODE_VER="22.20.0"
NODE_ARCHIVE="node-v${NODE_VER}-win-x64.zip"
NODE_URL="https://nodejs.org/dist/v${NODE_VER}/${NODE_ARCHIVE}"
NODE_SHA256="bb819d6eb8f5bfda294bbc83a7e4ec6539da67c4233d54b0d655b9248b15e29d"
NODE_EXE_SHA256_PIN="fdddbf4581e046b8102815d56208d6a248950bb554570b81519a8a5dacfee95d"
NODE_ZIP="$CACHE/$NODE_ARCHIVE"
if [ ! -s "$NODE_ZIP" ]; then curl -fSL --retry 3 --retry-delay 2 -o "$NODE_ZIP" "$NODE_URL"; fi
actual=$(sha256sum "$NODE_ZIP" | awk '{print $1}')
[ "$actual" = "$NODE_SHA256" ] || { echo "ERROR: Node archive SHA-256 mismatch: $actual" >&2; exit 1; }
rm -rf "$CACHE/node-unpack"
mkdir -p "$CACHE/node-unpack"
extract_zip "$NODE_ZIP" "$CACHE/node-unpack"
NODE_ROOT="$CACHE/node-unpack/node-v${NODE_VER}-win-x64"
[ -f "$NODE_ROOT/node.exe" ] && [ -f "$NODE_ROOT/LICENSE" ] || { echo "ERROR: Node archive layout/license missing" >&2; exit 1; }
mkdir -p "$STAGE/runtime/node" "$STAGE/tools/weixin-sidecar"
cp "$NODE_ROOT/node.exe" "$STAGE/runtime/node/node.exe"
NODE_EXE_SHA256=$(sha256sum "$STAGE/runtime/node/node.exe" | awk '{print $1}')
[ "$NODE_EXE_SHA256" = "$NODE_EXE_SHA256_PIN" ] || { echo "ERROR: Node executable SHA-256 mismatch: $NODE_EXE_SHA256" >&2; exit 1; }
printf 'version=v%s\narchive-sha256=%s\nnode.exe-sha256=%s\n' \
  "$NODE_VER" "$NODE_SHA256" "$NODE_EXE_SHA256_PIN" > "$STAGE/runtime/node/node-manifest.txt"
cp "$NODE_ROOT/LICENSE" "$STAGE/licenses-NODE-LICENSE"
SIDECAR_FILES="shim.mjs send.mjs msgloop.mjs"
for file in $SIDECAR_FILES; do
  case "$file" in
    shim.mjs) expected=046d14366a5512694ed8c5772fbbfa4b52d98c539dfd5ab2f087a28d0bdbf2ef ;;
    send.mjs) expected=ca3d3d01a722746a356d5265f2b06b7796bd314b03381e84be1e8562a80e78e9 ;;
    msgloop.mjs) expected=6ffe983be7455552efda8c3d4bd04c6873900624d922756570e1a72a03cb95a2 ;;
  esac
  actual=$(sha256sum "tools/weixin-sidecar/$file" | awk '{print $1}')
  [ "$actual" = "$expected" ] || { echo "ERROR: sidecar $file SHA-256 mismatch: $actual" >&2; exit 1; }
  cp "tools/weixin-sidecar/$file" "$STAGE/tools/weixin-sidecar/"
done
cp "$NODE_ROOT/LICENSE" "$STAGE/licenses-WEIXIN-SIDECAR-NODE-LICENSE"
cat > "$STAGE/licenses-WEIXIN-SIDECAR-SOURCE.txt" <<'EOF'
Weixin sidecar source: repository tools/weixin-sidecar/{shim.mjs,send.mjs,msgloop.mjs}
License: Node.js license terms as shipped with the official Node.js 22.20.0 runtime; no third-party npm dependencies are bundled by the sidecar.
Node.js runtime source: https://nodejs.org/dist/v22.20.0/node-v22.20.0-win-x64.zip (official Node.js distribution; SHA-256 pinned in packaging/build-msi.sh).
EOF
echo "  bundled: Node.js $NODE_VER runtime + Weixin sidecar + license texts"

# ── Bundled Windows dependencies (Team #11, beta.53 gate) ──────────────────
# Pinned versions — bump deliberately and keep in step with
# release/install.ps1 (which installs the same lines for jar installs):
#   MinGit 2.55.0.3 — trimmed Git for Windows for embedding (~38MB zip):
#   git core + bash 5.3 engine (package manifest lists bash 5.3.015-1).
#   VERIFIED LAYOUT 2026-08-28: MinGit ships NO bin/bash.exe — the bash
#   binary is installed as usr/bin/sh.exe (same engine, sh argv0). We copy
#   it to usr/bin/bash.exe at stage time so it runs in full bash mode, and
#   invoke it with -l (login) + MSYSTEM=MINGW64 so /etc/profile assembles
#   the MSYS PATH (mingw64/bin holds git.exe) — see core/tools/shell.scala.
#   https://github.com/git-for-windows/git/releases/download/v2.55.0.windows.3/MinGit-2.55.0.3-64-bit.zip
#   ripgrep 14.1.1 (x86_64-pc-windows-msvc) — single rg.exe.
#   https://github.com/BurntSushi/ripgrep/releases/download/14.1.1/ripgrep-14.1.1-x86_64-pc-windows-msvc.zip
# jpackage copies --input wholesale into <install>\app\, so staging
# git/ + rg.exe + msi-install.marker here puts them at
# <install>\app\git\bin\bash.exe, <install>\app\rg.exe and
# <install>\app\msi-install.marker — the paths nebflow.core.InstallLayout
# and the bash/rg lookups probe.
mkdir -p "$CACHE"

MINGIT_TAG="v2.55.0.windows.3"
MINGIT_NAME="MinGit-2.55.0.3-64-bit.zip"
MINGIT_ZIP="$CACHE/$MINGIT_NAME"
if [ ! -s "$MINGIT_ZIP" ]; then
  echo "  downloading MinGit $MINGIT_TAG ..."
  curl -fSL --retry 3 --retry-delay 2 -o "$MINGIT_ZIP" \
    "https://github.com/git-for-windows/git/releases/download/$MINGIT_TAG/$MINGIT_NAME"
fi
rm -rf "$STAGE/git"
extract_zip "$MINGIT_ZIP" "$STAGE/git"
# MinGit ships the bash 5.3 engine only as usr/bin/sh.exe (sh argv0 = POSIX
# mode). Copy it to bash.exe so argv0 selects full bash mode; fail loudly
# BEFORE the msi is built if the pinned layout ever changes — the Scala bash
# lookup probes exactly these paths.
if [ ! -f "$STAGE/git/usr/bin/sh.exe" ]; then
  echo "ERROR: MinGit $MINGIT_TAG is missing usr/bin/sh.exe — layout changed?" \
       "Update packaging/build-msi.sh + nebflow.core.InstallLayout.bundledBash together." >&2
  exit 1
fi
cp "$STAGE/git/usr/bin/sh.exe" "$STAGE/git/usr/bin/bash.exe"

RG_VER="14.1.1"
RG_NAME="ripgrep-$RG_VER-x86_64-pc-windows-msvc.zip"
RG_ZIP="$CACHE/$RG_NAME"
if [ ! -s "$RG_ZIP" ]; then
  echo "  downloading ripgrep $RG_VER ..."
  curl -fSL --retry 3 --retry-delay 2 -o "$RG_ZIP" \
    "https://github.com/BurntSushi/ripgrep/releases/download/$RG_VER/$RG_NAME"
fi
rm -rf "$CACHE/rg-unpack"
extract_zip "$RG_ZIP" "$CACHE/rg-unpack"
RG_EXE=$(find "$CACHE/rg-unpack" -name rg.exe -type f | head -1)
if [ -z "$RG_EXE" ]; then
  echo "ERROR: rg.exe not found inside $RG_NAME — layout changed?" >&2
  exit 1
fi
cp "$RG_EXE" "$STAGE/rg.exe"

# msi form marker: its presence makes RemoteUpdateAction refuse the
# install.ps1 update path (plain-jar form drift).
printf 'installed-by=msi version=%s\n' "$RAW_VERSION" > "$STAGE/msi-install.marker"

echo "  bundled:    git/usr/bin/bash.exe (from sh.exe) + rg.exe + msi-install.marker staged"

if [[ $STAGE_ONLY -eq 1 ]]; then
  echo "OK (--stage-only): staging complete under $STAGE"
  exit 0
fi

echo "  jar:        $JAR"
echo "  VERSION:    $RAW_VERSION (app-version $APP_VERSION)"

# App icon (2026-08-27 desktop-form task): committed under packaging/icons/.
# Regenerate: python3 packaging/gen-icons.py <logo.png> --out packaging/icons
ICON_FILE="packaging/icons/nebflow.ico"
if [ ! -f "$ICON_FILE" ]; then
  echo "ERROR: $ICON_FILE missing — regen via packaging/gen-icons.py" >&2
  exit 1
fi

# ── Build-machine JDK assertion (A5 §4.3) ───────────────────────────────────
# jlink's runtime image IS the build machine's JDK: building the bundle on 17
# would ship a 17 runtime and re-introduce the HttpClient#close (21+) failure
# inside the product. Assert BEFORE jlink/jpackage does any work.
JAVA_BUILD_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
if [ ! -x "$JAVA_BUILD_BIN" ]; then
  JAVA_BUILD_BIN="$(command -v java || true)"
fi
JAVA_MAJOR=$("${JAVA_BUILD_BIN:-java}" -XshowSettings:properties -version 2>&1 \
  | awk -F'= *' '/java\.specification\.version/{print $2; exit}')
if [ -z "${JAVA_MAJOR:-}" ]; then
  echo "ERROR: cannot read java.specification.version from ${JAVA_BUILD_BIN:-java} — JDK 21+ is required to build the runtime image." >&2
  exit 1
fi
if [ "$JAVA_MAJOR" -ge 21 ] 2>/dev/null; then :; else
  echo "ERROR: need JDK 21+ to build the runtime image (got $JAVA_MAJOR) — point JAVA_HOME at a JDK 21+ install." >&2
  exit 1
fi

MODULES=$(grep -v '^#' packaging/jlink-modules.txt | tr -d '[:space:]' | tr -d '\n')
jlink \
  --add-modules "$MODULES" \
  --strip-debug --no-man-pages --no-header-files --compress zip-6 \
  --output "$RUNTIME"

# 发布剔除（seal 批 2026-11-03，作者令「邮件和心跳进程功能，进入封存，发布剔除，本地
# sbt run 可用。」）：发布与本地 `sbt run` 共用同一 mainClass ⇒ 剔除落在**装配层**
# （jpackage `--java-options` 把两条 `-D…=false` 写进启动器）。本地 run 不经本脚本。
jpackage \
  --name "$PRODUCT_NAME" \
  --type msi \
  --input "$STAGE" \
  --main-jar "$(basename "$JAR")" \
  --main-class nebflow.Main \
  --arguments --server \
  --java-options "--add-opens=java.base/java.lang=ALL-UNNAMED" \
  --java-options "-Xmx1g" \
  --java-options "-Dnebflow.mail.process.enabled=false" \
  --java-options "-Dnebflow.heartbeat.enabled=false" \
  --runtime-image "$RUNTIME" \
  --app-version "$APP_VERSION" \
  --win-menu --win-shortcut --win-dir-chooser \
  --icon "$ICON_FILE" \
  --dest "$OUT"

FINAL="$OUT/${PRODUCT_NAME}-${RAW_VERSION}-x64.msi"
mv "$OUT"/${PRODUCT_NAME}-*.msi "$FINAL"
echo "OK: $FINAL"
