#!/usr/bin/env bash
# Touch .done in every build directory under JOBS_DIR to trigger SSG reprocessing
# (e.g. after deploying a new SSG version or UI change, to regenerate all pages).
#
#   server:   ./mark-all-done.sh [/jobs]
#   playtest: ./mark-all-done.sh ~/playtest_jobs fileserver-playtest
#             (passing a podman container name live-monitors SSG until all
#              .done files are consumed, and reports the processing rate)
set -uo pipefail

JOBS_DIR="${1:-/jobs}"
CONTAINER="${2:-}"

[ -d "$JOBS_DIR" ] || { echo "ERROR: directory not found: $JOBS_DIR"; exit 1; }

count_done(){ find "$JOBS_DIR" -name .done ! -path "*/archive/*" 2>/dev/null | wc -l; }

# Build dirs: <job>/builds/<id> and <job>/configurations/.../builds/<id>, never under archive/
mapfile -t BUILDS < <(find "$JOBS_DIR" -type d \
  \( -path "*/builds/[0-9]*" -o -path "*/configurations/*/builds/[0-9]*" \) \
  ! -path "*/archive" ! -path "*/archive/*" 2>/dev/null)
[ "${#BUILDS[@]}" -gt 0 ] || { echo "No build directories under $JOBS_DIR"; exit 0; }

echo "Touching .done in ${#BUILDS[@]} builds under $JOBS_DIR ..."
for d in "${BUILDS[@]}"; do touch "$d/.done"; done
DONE=$(count_done)
echo "$DONE .done files present."

if [ -z "$CONTAINER" ]; then
  echo "SSG will process on its next scan. Monitor: journalctl -u ssg -f"
  exit 0
fi

# Playtest mode: follow the container's SSG log and wait until all .done are consumed.
echo "Monitoring '$CONTAINER' until all .done are processed..."
start=$(date +%s)
podman logs -f --tail 0 "$CONTAINER" 2>&1 | grep --line-buffered -E "Processing [0-9]+ builds|Completed batch" &
trap 'kill %1 2>/dev/null' EXIT
until [ "$(count_done)" -eq 0 ]; do sleep 5; done
dur=$(( $(date +%s) - start ))
echo ""
echo "Processed $DONE builds in ${dur}s ($(awk "BEGIN{printf \"%.1f\", $DONE/($dur>0?$dur:1)}") builds/s)"
