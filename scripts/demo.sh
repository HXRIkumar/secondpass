#!/usr/bin/env bash
# Start the correction desk on the synthetic companies of the development exam.
# One command from a fresh clone: downloads the official rule files if they are
# missing, builds the jar if it is missing, loads the rejected invoices and
# serves the desk.
#
# Usage: scripts/demo.sh [--model] [--port 8800]
#
#   (default)  no model: only what the companies' own records prove is changed,
#              everything else becomes a question. Costs nothing.
#   --model    the full agent. Needs the key in .env; spending stops at the cap
#              in SECONDPASS_SPEND_CAP.
#
# Every start begins from an empty desk (var/demo is rebuilt), so approvals made
# in an earlier run are gone. The companies and invoices are synthetic; the
# rules they are checked against are the official ones.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
export SECONDPASS_HOME="${SECONDPASS_HOME:-$ROOT}"

ARM=kernel
PORT=8800
while [ $# -gt 0 ]; do
  case "$1" in
    --model) ARM=full ;;
    --port) PORT="$2"; shift ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

[ -d "$SECONDPASS_HOME/vendor" ] || VENDOR_DIR="$SECONDPASS_HOME/vendor" scripts/fetch-rules.sh
JAR=target/secondpass-0.1.0.jar
[ -f "$JAR" ] || mvn -q -DskipTests package

rm -rf var/demo
exec java -jar "$JAR" serve --data var/demo --port "$PORT" --arm "$ARM" \
  --tenants exam/tenants --cases exam/cases/dev
