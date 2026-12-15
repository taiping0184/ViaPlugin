#!/usr/bin/env bash
# ViaPlugin Level 4 server integration run. Checks EULA consent and invokes `integrationTest`.
# NEVER writes eula.txt. Without consent the runner writes a SKIPPED summary and starts no server.
# Usage: scripts/test-server.sh [--eula-consent]
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/common.sh
source "$SCRIPT_DIR/lib/common.sh"

EULA_FLAG=0
for arg in "$@"; do
  case "$arg" in
    --eula-consent) EULA_FLAG=1 ;;
    *) echo "Unknown argument: $arg (supported: --eula-consent)" >&2; exit 2 ;;
  esac
done

setup_env

file_consent=0
if eula_file_consent; then file_consent=1; fi
env_consent=0
if [ "${VIAPLUGIN_EULA_CONSENT:-}" = "true" ]; then env_consent=1; fi
consent=0
if [ "$EULA_FLAG" -eq 1 ] || [ "$file_consent" -eq 1 ] || [ "$env_consent" -eq 1 ]; then
  consent=1
fi
if [ "$EULA_FLAG" -eq 1 ]; then
  # Process-local consent signal for the forked integrationTest JVM. Does not write eula.txt.
  export VIAPLUGIN_EULA_CONSENT=true
fi

echo "=== ViaPlugin integrationTest (real Paper server) ==="
echo "JDK 25: $JAVA_HOME"
echo "EULA consent detected: $consent (flag=$EULA_FLAG, eula.txt with eula=true in target server dirs=$file_consent, env=$env_consent)"
if [ "$consent" -eq 0 ]; then
  echo "SKIPPED (NOT A PASS): EULA consent not granted  -  no server will be started and integration behaviour remains UNVERIFIED."
fi
echo "The harness never creates or modifies eula.txt; a consent flag alone does not satisfy Paper."

rc=0
run_gradle --offline integrationTest --console=plain || rc=$?
status="$(summary_status "$ROOT/build/test-results/integration/summary.json")"
echo "integrationTest summary status: $(status_text "$status")"
if [ "$rc" -eq 0 ] && [ "$consent" -eq 0 ]; then
  echo "SKIPPED (NOT A PASS): EULA consent not granted  -  integration behaviour remains UNVERIFIED."
fi
exit "$rc"
