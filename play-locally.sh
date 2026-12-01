#!/usr/bin/env bash
# Build and run the local playtest instance (nginx + SSG) in podman.
#   ./play-locally.sh [playtest-jobs-dir]      (default: ./playtest_jobs)
# Override the toolchain with GRAALVM_HOME / CONTACT_EMAIL if needed.
set -euo pipefail
cd "$(dirname "$0")"

DIR=$(readlink -f "${1:-./playtest_jobs}")
NAME=fileserver-playtest
PORT=8090
VERSION=$(git describe --always --dirty 2>/dev/null || echo unknown)
CONTACT="${CONTACT_EMAIL:-karm@ibm.com}"
MANDREL="${GRAALVM_HOME:-$HOME/JDKs/mandrel-java25-25.0.4.1-Final}"

mkdir -p "$DIR"
podman rm -f "$NAME" >/dev/null 2>&1 || true

echo "==> Building SSG binary + docs"
make build-ssg build-docs GRAALVM_HOME="$MANDREL" JAVA_HOME="$MANDREL" CONTACT_EMAIL="$CONTACT"

echo "==> Rendering playtest templates (version $VERSION)"
( cd ansible && ansible-playbook render-playtest.yml \
    -e "deploy_version=$VERSION deploy_contact_email=$CONTACT" </dev/null >/dev/null )

echo "==> Building image"
# Dockerfile copies webui/index.html; swap in the rendered playtest copy just for
# the build, and always restore it (+ remove staging files) on exit.
cp webui/index.html /tmp/index.html.bak
trap 'mv -f /tmp/index.html.bak webui/index.html 2>/dev/null; rm -f webui/index.html.playtest ansible/files/nginx.conf' EXIT
mv webui/index.html.playtest webui/index.html
podman build -q -f Dockerfile.play_locally -t "$NAME:latest" . >/dev/null

echo "==> Starting container"
podman run -d --name "$NAME" -p "$PORT:80" \
  -e SSG_WATCH_CRON='0/5 * * * * ?' -v "$DIR:/jobs:Z" "$NAME:latest" >/dev/null

echo "Running: http://localhost:$PORT   (jobs: $DIR)"
echo "Logs:    podman logs -f $NAME"
echo "Reprocess all: ./mark-all-done.sh $DIR $NAME"
echo "Stop:    podman rm -f $NAME"
