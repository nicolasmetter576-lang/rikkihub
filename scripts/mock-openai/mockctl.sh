#!/bin/bash
set -eu
case "${1:-}" in
  start|stop) ;;
  *) echo "usage: [MOCK_RUN_DIR=dir] [MOCK_OWNER_PID=pid] [MOCK_PORT=18080] $0 start|stop" >&2; exit 2;;
esac
D="$(cd "$(dirname "$0")" && pwd)"
umask 077
exec python3 "$D/mock_openai.py" "$1" "${MOCK_RUN_DIR:-$D}" "${MOCK_PORT:-18080}"
