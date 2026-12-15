#!/usr/bin/env bash
# ViaPlugin online dependency setup: runs `gradlew build test` online to cache Gradle/Maven
# dependencies. Does NOT start Paper, does NOT accept the Minecraft EULA, does NOT edit eula.txt.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/common.sh
source "$SCRIPT_DIR/lib/common.sh"

setup_env

echo "=== ViaPlugin online setup ==="
echo "Project root    : $ROOT"
echo "JDK 25          : $JAVA_HOME"
echo "TEMP/TMP        : $TEMP"
echo "GRADLE_USER_HOME: $GRADLE_USER_HOME"
echo ""
echo "--- java -version ---"
"$JAVA_HOME/bin/java.exe" -version 2>&1 || true
echo "--- gradlew --version ---"
if ! run_gradle --version --console=plain; then
  echo "[FAIL] gradlew --version failed"
  exit 1
fi
echo ""
echo "Running online 'gradlew build test' (downloads only Gradle/Maven dependencies)."
echo "No Paper server is started and eula.txt is never written."
rc=0
run_gradle build test --console=plain || rc=$?
if [ "$rc" -ne 0 ]; then
  echo "[FAIL] online build/test exited with code $rc"
  exit "$rc"
fi
echo "[ OK ] Online build + tests succeeded; dependencies cached under $GRADLE_USER_HOME"
exit 0
