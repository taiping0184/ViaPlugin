# ViaPlugin offline quick tiers: test, verifyBytecode, agentTest, compatibilityTest, benchmark.
# integrationTest and e2eTest are NOT run here; they are reported as NOT RUN / SKIPPED.
# Exit code from Gradle is propagated. Never writes eula.txt and never starts Paper.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\common.ps1')
$root = Get-ViaProjectRoot $PSScriptRoot
$jdk = Initialize-ViaEnvironment -Root $root

Write-Host '=== ViaPlugin offline tests (quick tiers) ==='
Write-Host "JDK 25: $jdk"
$tasks = @('--offline', 'test', 'verifyBytecode', 'agentTest', 'compatibilityTest', 'benchmark', '--console=plain')
$rc = Invoke-ViaGradle -Root $root -GradleArgs $tasks

Write-Host ''
Write-Host '--- tier summaries ---'
$testStatus = if ($rc -eq 0) { 'PASS' } else { 'FAIL' }
Write-Host ("test/verifyBytecode/agentTest: {0} (gradle exit {1})" -f $testStatus, $rc)
$compatStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\compatibility\summary.json')
$benchStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\benchmark\summary.json')
Write-Host ("compatibilityTest: {0} (static only; runtime UNTESTED when PASS)" -f (Get-ViaStatusText $compatStatus))
Write-Host ("benchmark: {0} (micro-benchmark only; not gameplay MSPT)" -f (Get-ViaStatusText $benchStatus))
Write-Host 'integrationTest: NOT RUN (requires EULA consent; use scripts\test-server.ps1 or scripts\full-test.ps1)'
Write-Host 'e2eTest: NOT RUN (no bot runtime / EULA consent; run e2eTest to record SKIPPED summary)'
if ($rc -ne 0) {
    Write-Host "[FAIL] offline test tier failed with exit code $rc"
    exit $rc
}
Write-Host '[ OK ] offline quick tiers completed (skipped tiers are NOT passes).'
exit 0
