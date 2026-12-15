# ViaPlugin full offline test sweep: quick tiers always; integrationTest/e2eTest are invoked and
# write honest summaries (SKIPPED without EULA consent / bot runtime). NEVER writes eula.txt.
param(
    [switch]$EulaConsent
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\common.ps1')
$root = Get-ViaProjectRoot $PSScriptRoot
$jdk = Initialize-ViaEnvironment -Root $root

$fileConsent = Test-ViaEulaFileConsent -Root $root
$envConsent = ($env:VIAPLUGIN_EULA_CONSENT -eq 'true')
$consent = [bool]$EulaConsent -or $fileConsent -or $envConsent
if ($EulaConsent) {
    $env:VIAPLUGIN_EULA_CONSENT = 'true'
}

Write-Host '=== ViaPlugin fullTest ==='
Write-Host "JDK 25: $jdk"
Write-Host ''

Write-Host '--- Step 1/2: offline quick tiers (test, verifyBytecode, agentTest, compatibilityTest, benchmark) ---'
$offlineRc = Invoke-ViaGradle -Root $root -GradleArgs @('--offline', 'test', 'verifyBytecode', 'agentTest', 'compatibilityTest', 'benchmark', '--console=plain')

Write-Host ''
Write-Host '--- Step 2/2: server tiers (integrationTest, e2eTest) ---'
$serverRc = Invoke-ViaGradle -Root $root -GradleArgs @('--offline', 'integrationTest', 'e2eTest', '--console=plain')

$compatStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\compatibility\summary.json')
$benchStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\benchmark\summary.json')
$integrationStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\integration\summary.json')
$e2eStatus = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\e2e\summary.json')

Write-Host ''
Write-Host '=== fullTest summary (SKIPPED is not a pass) ==='
Write-Host ("offline quick tiers              : {0} (gradle exit {1})" -f $(if ($offlineRc -eq 0) { 'PASS' } else { 'FAIL' }), $offlineRc)
Write-Host ("compatibilityTest (static only)  : {0}" -f (Get-ViaStatusText $compatStatus))
Write-Host ("benchmark (micro-benchmark only) : {0}" -f (Get-ViaStatusText $benchStatus))
Write-Host ("integrationTest (real Paper)     : {0} (eulaConsent={1})" -f (Get-ViaStatusText $integrationStatus), $consent)
Write-Host ("e2eTest (bot)                    : {0}" -f (Get-ViaStatusText $e2eStatus))

$overall = 0
if ($offlineRc -ne 0) { $overall = $offlineRc } elseif ($serverRc -ne 0) { $overall = $serverRc }
if ($overall -ne 0) {
    Write-Host "[FAIL] fullTest finished with failures (exit $overall)."
    exit $overall
}
if (-not $consent) {
    Write-Host 'fullTest completed: offline tiers ran; integrationTest was SKIPPED (NOT A PASS) because EULA consent was not granted.'
} else {
    Write-Host 'fullTest completed: see per-tier summaries; any SKIPPED tier is not a pass.'
}
exit 0
