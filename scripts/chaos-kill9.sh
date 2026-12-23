#!/usr/bin/env bash
# Crash test for the sending path: a mock access point and several sender processes,
# killed with kill -9 at random until the outbox is empty, once with idempotency keys
# and once without. Writes results/chaos-kill9.json; exits non-zero if the run with
# keys delivered any invoice other than exactly once.
#
# Usage: scripts/chaos-kill9.sh [--n 300] [--workers 4] [--threads 2] [--seed 42] [--timeout-s 600]
# Needs SECONDPASS_HOME pointing at a checkout with vendor/ (the official rule files).

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
: "${SECONDPASS_HOME:?set SECONDPASS_HOME to the folder that holds vendor/}"

mvn -q -DskipTests package
exec java --enable-native-access=ALL-UNNAMED -cp target/secondpass-0.1.0.jar \
  dev.secondpass.experiments.ChaosMain --data var/chaos --out results/chaos-kill9.json "$@"
