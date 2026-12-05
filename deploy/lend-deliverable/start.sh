#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
ENV_FILE="${LEND_ENV_FILE:-${HOME}/grok-handover/deploy/lend-deliverable/.env}"
GUARD_SCRIPT="${HOME}/grok-handover/tools/mac_guard.sh"

if [ -x "$GUARD_SCRIPT" ]; then
  "$GUARD_SCRIPT"
fi

if [ ! -f "$ENV_FILE" ]; then
  echo "Missing LEND env file at $ENV_FILE (create from $SCRIPT_DIR/.env.example)" >&2
  exit 1
fi

docker compose -p lend-dev --env-file "$ENV_FILE" -f "$SCRIPT_DIR/compose.yml" up -d --build --wait
docker compose -p lend-dev --env-file "$ENV_FILE" -f "$SCRIPT_DIR/compose.yml" ps
