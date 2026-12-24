#!/usr/bin/env bash
# Run one arm of the exam from a clean, committed tree, so the result can be
# traced to the code that produced it.
#
# Usage: scripts/exam.sh <split> <arm> [extra options for exam/tools/run.py]
#   scripts/exam.sh dev kernel
#   scripts/exam.sh dev full --jobs 4
#
# Refuses to run when tracked files differ from the last commit. Builds the jar
# from that commit, copies it aside so a later build cannot swap it mid-run, and
# records the commit and the jar's sha256 in the run's meta.json and results.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
export SECONDPASS_HOME="${SECONDPASS_HOME:-$ROOT}"

[ $# -ge 2 ] || { echo "usage: scripts/exam.sh <split> <arm> [run.py options]" >&2; exit 2; }
SPLIT="$1"; ARM="$2"; shift 2

if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
  echo "Tracked files differ from the last commit. Commit first, so the result names the code it came from." >&2
  exit 1
fi
COMMIT="$(git rev-parse HEAD)"
SHORT="$(git rev-parse --short HEAD)"

BUILDS="${SECONDPASS_BUILDS:-$ROOT/var/builds}"
JAR="$BUILDS/secondpass-$SHORT.jar"
if [ ! -f "$JAR" ]; then
  mvn -q -DskipTests package
  mkdir -p "$BUILDS"
  cp target/secondpass-0.1.0.jar "$JAR"
fi

exec python3 exam/tools/run.py --split "$SPLIT" --name "$SPLIT-$ARM-$SHORT" --system-commit "$COMMIT" \
  --cmd "env SECONDPASS_ARM=$ARM java -jar $JAR" "$@"
