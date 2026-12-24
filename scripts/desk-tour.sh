#!/usr/bin/env bash
# Join six of the desk's screenshots into docs/images/desk-tour.gif.
# Take the screenshots first with scripts/screenshots.mjs. Needs ffmpeg.
set -euo pipefail
cd "$(dirname "$0")/.."

shots=(02-desk 04-case-proofs 07-case-question 05-case-steps 09-causes 10-rule-changes-ahead)
seconds=2.6
list=$(mktemp)
trap 'rm -f "$list"' EXIT
for shot in "${shots[@]}"; do
  printf "file '%s'\nduration %s\n" "$PWD/docs/screens/$shot.png" "$seconds" >> "$list"
done
# The last picture is named twice: the joiner drops the final duration otherwise.
printf "file '%s'\n" "$PWD/docs/screens/${shots[${#shots[@]}-1]}.png" >> "$list"

mkdir -p docs/images
ffmpeg -y -loglevel error -f concat -safe 0 -i "$list" \
  -vf "fps=5,scale=1120:-1:flags=lanczos,split[a][b];[a]palettegen=max_colors=128:stats_mode=diff[p];[b][p]paletteuse=dither=none:diff_mode=rectangle" \
  -loop 0 docs/images/desk-tour.gif
echo "docs/images/desk-tour.gif: ${#shots[@]} screens, $seconds seconds each"
