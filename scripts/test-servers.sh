#!/usr/bin/env bash
# Throwaway Memos servers for the contract tests, using OFFICIAL Memos release builds for this computer.
# Never point the tests at a real server: they create and delete memos, users and Spaces.
#
#   scripts/test-servers.sh start      download (once), start, seed; writes .test-servers/env
#   source .test-servers/env           export the variables the tests read
#   ./gradlew :sync-core:test :app:testReleaseUnitTest --rerun
#   scripts/test-servers.sh stop
#
# Servers (127.0.0.1):
#   15300 "server"        Memos $CURRENT, seeded: users tester (admin) and sam, Spaces "family" and "lab", sample memos
#   15301 phone stand-in  Memos $CURRENT, empty
#   15302 rebuild source  Memos $CURRENT, empty
#   15303 rebuild target  Memos $PREVIOUS (older), empty
#   15304 self-test       Memos $CURRENT, one user
#   15305 connect target  Memos $CURRENT, user "owner" with two memos (connecting a phone used on its own)
#   15399 release mirror  the official builds re-packed under the phone's file names, for the download/upgrade tests
set -euo pipefail

CURRENT="${MEMOS_CURRENT:-0.31.0}"
PREVIOUS="${MEMOS_PREVIOUS:-0.30.0}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DIR="$ROOT/.test-servers"
RELEASES="https://github.com/usememos/memos/releases/download"

case "$(uname -m)" in
  x86_64|amd64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) echo "Unsupported machine: $(uname -m)" >&2; exit 1 ;;
esac

fetch() { # version -> $DIR/bin/<version>/memos (checksum-verified)
  local v="$1" d="$DIR/bin/$1" asset="memos_$1_linux_${ARCH}.tar.gz"
  [ -x "$d/memos" ] && return
  mkdir -p "$d/dl"
  curl -fsSL -o "$d/dl/checksums.txt" "$RELEASES/v$v/checksums.txt"
  curl -fsSL -o "$d/dl/$asset" "$RELEASES/v$v/$asset"
  (cd "$d/dl" && grep " $asset\$" checksums.txt | sha256sum -c --quiet -)
  tar -xzf "$d/dl/$asset" -C "$d" memos
  chmod +x "$d/memos"
}

serve() { # name version port
  local name="$1" v="$2" port="$3" data="$DIR/data/$1" extra=()
  rm -rf "$data"; mkdir -p "$data"
  # Request limits only get in the way of tests; 0.30 and older do not have the option.
  "$DIR/bin/$v/memos" --help 2>&1 | grep -q -- "--rate-limit" && extra=(--rate-limit=false)
  nohup "$DIR/bin/$v/memos" --data "$data" --addr 127.0.0.1 --port "$port" "${extra[@]}" > "$DIR/$name.log" 2>&1 &
  echo $! > "$DIR/$name.pid"
  for _ in $(seq 1 120); do curl -fs "http://127.0.0.1:$port/api/v1/instance/profile" > /dev/null && return; sleep 0.5; done
  echo "$name did not start; see $DIR/$name.log" >&2; exit 1
}

mirror() { # official builds for this computer, under the phone's asset names, plus a tampered release
  local m="$DIR/mirror"
  rm -rf "$m"
  for v in "$CURRENT" "$PREVIOUS"; do
    mkdir -p "$m/v$v" "$DIR/pack/$v"
    cp "$DIR/bin/$v/memos" "$DIR/pack/$v/memos"
    tar -czf "$m/v$v/memos_${v}_linux_arm64.tar.gz" -C "$DIR/pack/$v" memos
    (cd "$m/v$v" && sha256sum "memos_${v}_linux_arm64.tar.gz" > checksums.txt)
  done
  mkdir -p "$m/v0.29.0-rc.9"
  cp "$m/v$CURRENT/memos_${CURRENT}_linux_arm64.tar.gz" "$m/v0.29.0-rc.9/memos_0.29.0-rc.9_linux_arm64.tar.gz"
  echo "0000000000000000000000000000000000000000000000000000000000000000  memos_0.29.0-rc.9_linux_arm64.tar.gz" > "$m/v0.29.0-rc.9/checksums.txt"
  nohup python3 -m http.server 15399 --bind 127.0.0.1 --directory "$m" > "$DIR/mirror.log" 2>&1 &
  echo $! > "$DIR/mirror.pid"
}

stop() {
  for f in "$DIR"/*.pid; do
    if [ -e "$f" ]; then kill "$(cat "$f")" 2>/dev/null || true; rm -f "$f"; fi
  done
}

case "${1:-}" in
  start)
    stop
    mkdir -p "$DIR"
    fetch "$CURRENT"; fetch "$PREVIOUS"
    serve server "$CURRENT" 15300
    serve phone "$CURRENT" 15301
    serve rebuild-from "$CURRENT" 15302
    serve rebuild-to "$PREVIOUS" 15303
    serve selftest "$CURRENT" 15304
    serve connect "$CURRENT" 15305
    mirror
    python3 -I "$ROOT/scripts/seed_test_server.py" "$DIR/env" "$CURRENT" "$PREVIOUS"
    echo "Test servers running. Run: source $DIR/env"
    ;;
  stop) stop; echo "Stopped." ;;
  *) echo "Usage: $0 start|stop" >&2; exit 2 ;;
esac
