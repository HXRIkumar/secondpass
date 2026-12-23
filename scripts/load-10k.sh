#!/usr/bin/env bash
# Load test: 10,000 rejected invoices for five tenants, built by breaking the official
# passing examples. Measures validation, event appends, outbox drain and the whole
# pipeline with a stand-in model (latency, per-minute limit, spend cap).
# Writes results/load-10k.json. Takes about ten minutes on a laptop.
#
# Usage: scripts/load-10k.sh [--n 10000] [--tenants 5]
# Needs SECONDPASS_HOME pointing at a checkout with vendor/ (the official rule files).

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
: "${SECONDPASS_HOME:?set SECONDPASS_HOME to the folder that holds vendor/}"

mvn -q -DskipTests package
exec java --enable-native-access=ALL-UNNAMED -Xmx4g -cp target/secondpass-0.1.0.jar \
  dev.secondpass.experiments.LoadMain --data var/load --out results/load-10k.json "$@"
