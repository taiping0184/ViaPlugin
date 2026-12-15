#!/usr/bin/env bash
# ViaPlugin offline quick tiers: test, verifyBytecode, agentTest, compatibilityTest, benchmark.
# integrationTest and e2eTest are NOT run here; they are reported as NOT RUN / SKIPPED.
# Exit code from Gradle is propagated. Never writes eula.txt and never starts Paper.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/common.sh
source "$SCRIPT_DIR/lib/common.sh"

setup_env

echo "=== ViaPlugin offline tests (quick tiers) ==="
echo "JDK 25: $JAVA_HOME"
rc=0
run_gradle --offline test verifyBytecode agentTest compatibilityTest benchmark --console=plain || rc=$?

echo ""
echo "--- tier summaries ---"
if [ "$rc" -eq 0 ]; then
  echo "test/verifyBytecode/agentTest: PASS (gradle exit 0)"
else
  echo "test/verifyBytecode/agentTest: FAIL (gradle exit $rc)"
fi
compat_status="$(summary_status "$ROOT/build/test-results/compatibility/summary.json")"
bench_status="$(summary_status "$ROOT/build/test-results/benchmark/summary.json")"
echo "compatibilityTest: $(status_text "$compat_status") (static only; runtime UNTESTED when PASS)"
echo "benchmark: $(status_text "$bench_status") (micro-benchmark only; not gameplay MSPT)"
echo "integrationTest: NOT RUN (requires EULA consent; use scripts/test-server.sh or scripts/full-test.sh)"
echo "e2eTest: NOT RUN (no bot runtime / EULA consent; run e2eTest to record SKIPPED summary)"
if [ "$rc" -ne 0 ]; then
  echo "[FAIL] offline test tier failed with exit code $rc"
  exit "$rc"
fi
echo "[ OK ] offline quick tiers completed (skipped tiers are NOT passes)."
exit 0
