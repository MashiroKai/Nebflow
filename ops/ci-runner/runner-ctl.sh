#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
IMAGE_TAG="${STAND_RUNNER_IMAGE:-stand-ci-runner:20261210}"
COMPOSE_FILE="${SCRIPT_DIR}/docker-compose.yml"
SECRETS_DIR="${RUNNER_SECRETS_DIR:-/var/lib/stand-runner/secrets}"

usage() {
  cat <<'EOF'
Usage: runner-ctl.sh <command> [args]

Commands:
  build                 Build the CI runner Docker image from repo root
  up                    Ensure work dirs & dockerd, then start 4-instance runner fleet
  down                  Stop runner fleet
  status                Show runner container status & resource usage
  logs [service]        Tail logs (default: all runners)
  local-run <cmd...>    Run a command locally inside the CI image (RUNNER_LOCAL_ONLY=1)
EOF
}

ensure_dirs() {
  mkdir -p "${SECRETS_DIR}"
  for i in 1 2 3 4; do
    mkdir -p "/var/lib/stand-runner/work/runner-${i}"
  done
}

cmd="${1:-}"
shift || true

case "$cmd" in
  build)
    docker build -f "${SCRIPT_DIR}/Dockerfile" -t "${IMAGE_TAG}" "${REPO_ROOT}"
    ;;
  up)
    ensure_dirs
    docker compose -f "${COMPOSE_FILE}" up -d "$@"
    ;;
  down)
    docker compose -f "${COMPOSE_FILE}" down "$@"
    ;;
  status)
    docker compose -f "${COMPOSE_FILE}" ps
    ;;
  logs)
    docker compose -f "${COMPOSE_FILE}" logs -f --tail=100 "$@"
    ;;
  local-run)
    docker run --rm \
      -e RUNNER_LOCAL_ONLY=1 \
      -e COURSIER_REPOSITORIES="ivy2Local|https://maven.aliyun.com/repository/public|https://repo1.maven.org/maven2" \
      -v /var/run/docker.sock:/var/run/docker.sock \
      -v "${REPO_ROOT}:/workspace" \
      -w /workspace \
      "${IMAGE_TAG}" \
      bash -lc "$*"
    ;;
  -h|--help|"")
    usage
    ;;
  *)
    echo "Unknown command: $cmd" >&2
    usage
    exit 2
    ;;
esac
