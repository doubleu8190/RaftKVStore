#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
exec "$SCRIPT_DIR/benchmark.sh" \
  --mode async \
  --endpoints "${ENDPOINTS:-127.0.0.1:8888;127.0.0.1:6666;127.0.0.1:7777}" \
  --concurrency "${CONCURRENCY:-8}" \
  --read-ratio 0 \
  "$@"
