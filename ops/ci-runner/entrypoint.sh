#!/usr/bin/env bash
set -euo pipefail

# 1. Align docker.sock group so non-root 'runner' can run DooD commands
if [ -S /var/run/docker.sock ]; then
  SOCK_GID="$(stat -c '%g' /var/run/docker.sock)"
  if [ "$SOCK_GID" != "0" ]; then
    if ! getent group "$SOCK_GID" >/dev/null 2>&1; then
      groupadd -g "$SOCK_GID" dockerhost || true
    fi
    SOCK_GRP="$(getent group "$SOCK_GID" | cut -d: -f1)"
    usermod -aG "$SOCK_GRP" runner || true
  else
    usermod -aG root runner || true
  fi
fi

RUNNER_NAME="${RUNNER_NAME:-$(hostname)}"
RUNNER_LABELS="${RUNNER_LABELS:-stand-linux,linux,x64}"
RUNNER_WORKDIR="${RUNNER_WORKDIR:-/opt/actions-runner/_work}"

mkdir -p "$RUNNER_WORKDIR" /home/runner/.ssh
chown -R runner:runner "$RUNNER_WORKDIR" /home/runner/.ssh

# 2. Seed pre-baked _actions into runner workdir if missing
if [ -d /opt/actions-cache/_actions ] && [ ! -d "${RUNNER_WORKDIR}/_actions/actions/checkout" ]; then
  mkdir -p "${RUNNER_WORKDIR}/_actions"
  cp -a --update=none /opt/actions-cache/_actions/. "${RUNNER_WORKDIR}/_actions/"
  chown -R runner:runner "${RUNNER_WORKDIR}/_actions"
fi

# 3. Inject mounted SSH deploy key (never baked into image)
if [ -f /run/secrets/github_deploy_key ]; then
  install -m 0600 -o runner -g runner /run/secrets/github_deploy_key /home/runner/.ssh/id_ed25519
  cat > /home/runner/.ssh/config <<'EOF'
Host ssh.github.com
  HostName ssh.github.com
  Port 443
  User git
  IdentityFile ~/.ssh/id_ed25519
  IdentitiesOnly yes
  StrictHostKeyChecking accept-new
EOF
  chown runner:runner /home/runner/.ssh/config
  chmod 0600 /home/runner/.ssh/config
fi

# 4. Local-only mode (for offline / local verification without GitHub registration)
if [ "${RUNNER_LOCAL_ONLY:-0}" = "1" ]; then
  if [ "$#" -eq 0 ]; then
    set -- bash
  fi
  exec runuser -u runner -- env \
    HOME=/home/runner \
    JAVA_HOME="$JAVA_HOME" \
    RUNNER_TOOL_CACHE="$RUNNER_TOOL_CACHE" \
    PLAYWRIGHT_BROWSERS_PATH="$PLAYWRIGHT_BROWSERS_PATH" \
    PLAYWRIGHT_DOWNLOAD_HOST="$PLAYWRIGHT_DOWNLOAD_HOST" \
    PATH="$PATH" \
    "$@"
fi

# 5. GitHub Actions Runner registration & start
RUNNER_URL="${RUNNER_URL:-}"
RUNNER_TOKEN="${RUNNER_TOKEN:-}"
if [ -z "$RUNNER_TOKEN" ] && [ -n "${RUNNER_TOKEN_FILE:-}" ] && [ -f "${RUNNER_TOKEN_FILE}" ]; then
  RUNNER_TOKEN="$(tr -d '\r\n' < "$RUNNER_TOKEN_FILE")"
fi

if [ -z "$RUNNER_URL" ] || [ -z "$RUNNER_TOKEN" ]; then
  echo "ERROR: RUNNER_URL and RUNNER_TOKEN (or RUNNER_TOKEN_FILE) must be set unless RUNNER_LOCAL_ONLY=1" >&2
  exit 2
fi

cd /opt/actions-runner

if [ ! -f .runner ]; then
  runuser -u runner -- /opt/actions-runner/config.sh \
    --unattended \
    --replace \
    --disableupdate \
    --url "$RUNNER_URL" \
    --token "$RUNNER_TOKEN" \
    --name "$RUNNER_NAME" \
    --labels "$RUNNER_LABELS" \
    --work "$RUNNER_WORKDIR"
fi

exec runuser -u runner -- /opt/actions-runner/run.sh
