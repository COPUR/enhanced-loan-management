#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${LEND_ENV_FILE:-${HOME}/grok-handover/deploy/lend-deliverable/.env}"

if [ -f "$ENV_FILE" ]; then
  docker compose -p lend-dev --env-file "$ENV_FILE" -f "$SCRIPT_DIR/compose.yml" down --remove-orphans
else
  docker compose -p lend-dev -f "$SCRIPT_DIR/compose.yml" down --remove-orphans
fi
