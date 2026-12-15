#!/usr/bin/env bash
# ViaPlugin full offline test sweep: quick tiers always; integrationTest/e2eTest are invoked and
# write honest summaries (SKIPPED without EULA consent / bot runtime). NEVER writes eula.txt.
# Usage: scripts/full-test.sh [--eula-consent]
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
  export VIAPLUGIN_EULA_CONSENT=true
fi

echo "=== ViaPlugin fullTest ==="
echo "JDK 25: $JAVA_HOME"
echo ""

echo "--- Step 1/2: offline quick tiers (test, verifyBytecode, agentTest, compatibilityTest, benchmark) ---"
offline_rc=0
run_gradle --offline test verifyBytecode agentTest compatibilityTest benchmark --console=plain || offline_rc=$?

echo ""
echo "--- Step 2/2: server tiers (integrationTest, e2eTest) ---"
server_rc=0
run_gradle --offline integrationTest e2eTest --console=plain || server_rc=$?

compat_status="$(summary_status "$ROOT/build/test-results/compatibility/summary.json")"
bench_status="$(summary_status "$ROOT/build/test-results/benchmark/summary.json")"
integration_status="$(summary_status "$ROOT/build/test-results/integration/summary.json")"
e2e_status="$(summary_status "$ROOT/build/test-results/e2e/summary.json")"

echo ""
echo "=== fullTest summary (SKIPPED is not a pass) ==="
if [ "$offline_rc" -eq 0 ]; then
  echo "offline quick tiers              : PASS (gradle exit 0)"
else
  echo "offline quick tiers              : FAIL (gradle exit $offline_rc)"
fi
echo "compatibilityTest (static only)  : $(status_text "$compat_status")"
echo "benchmark (micro-benchmark only) : $(status_text "$bench_status")"
echo "integrationTest (real Paper)     : $(status_text "$integration_status") (eulaConsent=$consent)"
echo "e2eTest (bot)                    : $(status_text "$e2e_status")"

overall=0
if [ "$offline_rc" -ne 0 ]; then
  overall="$offline_rc"
elif [ "$server_rc" -ne 0 ]; then
  overall="$server_rc"
fi
if [ "$overall" -ne 0 ]; then
  echo "[FAIL] fullTest finished with failures (exit $overall)."
  exit "$overall"
fi
if [ "$consent" -eq 0 ]; then
  echo "fullTest completed: offline tiers ran; integrationTest was SKIPPED (NOT A PASS) because EULA consent was not granted."
else
  echo "fullTest completed: see per-tier summaries; any SKIPPED tier is not a pass."
fi
exit 0
