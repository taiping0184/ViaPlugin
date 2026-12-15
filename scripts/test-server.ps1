# ViaPlugin Level 4 server integration run. Checks EULA consent and invokes `integrationTest`.
# NEVER writes eula.txt. Without consent the runner writes a SKIPPED summary and starts no server.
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
    # Process-local consent signal for the forked integrationTest JVM. Does not write eula.txt.
    $env:VIAPLUGIN_EULA_CONSENT = 'true'
}

Write-Host '=== ViaPlugin integrationTest (real Paper server) ==='
Write-Host "JDK 25: $jdk"
Write-Host ("EULA consent detected: {0} (flag={1}, eula.txt with eula=true in target server dirs={2}, env={3})" -f $consent, [bool]$EulaConsent, $fileConsent, $envConsent)
if (-not $consent) {
    Write-Host 'SKIPPED (NOT A PASS): EULA consent not granted  -  no server will be started and integration behaviour remains UNVERIFIED.'
}
Write-Host 'The harness never creates or modifies eula.txt; a consent flag alone does not satisfy Paper.'

$rc = Invoke-ViaGradle -Root $root -GradleArgs @('--offline', 'integrationTest', '--console=plain')
$status = Get-ViaSummaryStatus (Join-Path $root 'build\test-results\integration\summary.json')
Write-Host ("integrationTest summary status: {0}" -f (Get-ViaStatusText $status))
if ($rc -eq 0 -and -not $consent) {
    Write-Host 'SKIPPED (NOT A PASS): EULA consent not granted  -  integration behaviour remains UNVERIFIED.'
}
exit $rc
