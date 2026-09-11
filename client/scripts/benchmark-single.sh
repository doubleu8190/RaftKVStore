#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
exec "$SCRIPT_DIR/benchmark.sh" \
  --mode blocking \
  --host "${HOST:-127.0.0.1}" \
  --port "${PORT:-6666}" \
  "$@"
