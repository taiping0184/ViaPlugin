#!/usr/bin/env bash
# ViaPlugin offline build: `gradlew --offline build` with the sandbox JDK/TEMP/GRADLE_USER_HOME,
# then verify build/libs/ViaPlugin.jar. Does not start Paper and never writes eula.txt.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/common.sh
source "$SCRIPT_DIR/lib/common.sh"

setup_env

echo "=== ViaPlugin offline build ==="
echo "Project root: $ROOT"
echo "JDK 25      : $JAVA_HOME"
rc=0
run_gradle --offline build --console=plain || rc=$?
if [ "$rc" -ne 0 ]; then
  echo "[FAIL] gradlew --offline build exited with code $rc"
  exit "$rc"
fi
artifact="$ROOT/build/libs/ViaPlugin.jar"
if [ ! -f "$artifact" ]; then
  echo "[FAIL] build succeeded but $artifact is missing"
  exit 1
fi
size="$(wc -c < "$artifact" | tr -d ' ')"
if [ "$size" -le 0 ]; then
  echo "[FAIL] $artifact is empty"
  exit 1
fi
hash="$(sha256sum "$artifact" | awk '{print $1}')"
echo "[ OK ] Offline build succeeded: build/libs/ViaPlugin.jar ($size bytes, sha256 $hash)"
exit 0
