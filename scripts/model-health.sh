#!/usr/bin/env bash
# Makes the model-health baseline and runs the drills against it.
#
#   scripts/model-health.sh <jar> [work folder]
#
# The baseline and the two healthy runs ask the model afresh (about 150 paid case runs with the
# default model, a few cents). The fault drills reuse stored answers and damage them on the way
# in, so they cost little. Results go to results/model-health/.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="${1:?usage: scripts/model-health.sh <jar> [work folder]}"
WORK="${2:-$ROOT/var/model-health}"
export SECONDPASS_HOME="${SECONDPASS_HOME:-$ROOT}"
export SECONDPASS_JAR="$JAR"
CANARY=(java -jar "$JAR" canary --cases "$ROOT/exam/cases/dev" --tenants "$ROOT/exam/tenants" --ids "$ROOT/exam/canary-dev.txt")

rm -rf "$WORK"; mkdir -p "$WORK/drills"
"${CANARY[@]}" --out "$WORK/baseline" --write "$WORK/baseline.json" --runs 3 || exit 1

drill() {  # name, fault ("" for a healthy model), replay
  local name="$1" fault="$2" replay="$3"
  SECONDPASS_LLM_FAULT="$fault" "${CANARY[@]}" --out "$WORK/drills/$name" --baseline "$WORK/baseline.json" --replay "$replay"
  echo "$name: exit $?"
}
drill healthy-1 "" no
drill healthy-2 "" no
drill careless "careless" yes
drill careless-30 "careless:30" yes
drill forging "forging" yes
drill forging-30 "forging:30" yes
drill down "down" yes

mkdir -p "$ROOT/results/model-health"
python3 "$ROOT/exam/tools/drills.py" --work "$WORK" --out "$ROOT/results/model-health/drills.json"
