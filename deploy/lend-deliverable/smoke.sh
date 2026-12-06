#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

export BASE_URL="${BASE_URL:-http://localhost:18300}"
export AUTH_USER_FILE="${AUTH_USER_FILE:-${HOME}/grok-handover/deploy/lend-deliverable/operator.credentials}"

if [ ! -f "$AUTH_USER_FILE" ]; then
  echo "Missing credentials file: $AUTH_USER_FILE" >&2
  exit 1
fi

npm --prefix "$REPO_ROOT/ui" run test:e2e:p0
