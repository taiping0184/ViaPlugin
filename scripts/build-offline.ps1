# ViaPlugin offline build: `gradlew --offline build` with the sandbox JDK/TEMP/GRADLE_USER_HOME,
# then verify build/libs/ViaPlugin.jar. Does not start Paper and never writes eula.txt.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\common.ps1')
$root = Get-ViaProjectRoot $PSScriptRoot
$jdk = Initialize-ViaEnvironment -Root $root

Write-Host '=== ViaPlugin offline build ==='
Write-Host "Project root: $root"
Write-Host "JDK 25      : $jdk"
$rc = Invoke-ViaGradle -Root $root -GradleArgs @('--offline', 'build', '--console=plain')
if ($rc -ne 0) {
    Write-Host "[FAIL] gradlew --offline build exited with code $rc"
    exit $rc
}
$artifact = Join-Path $root 'build\libs\ViaPlugin.jar'
if (-not (Test-Path -LiteralPath $artifact -PathType Leaf)) {
    Write-Host "[FAIL] build succeeded but $artifact is missing"
    exit 1
}
$item = Get-Item -LiteralPath $artifact
if ($item.Length -le 0) {
    Write-Host "[FAIL] $artifact is empty"
    exit 1
}
$hash = (Get-FileHash -LiteralPath $artifact -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host ("[ OK ] Offline build succeeded: build\libs\ViaPlugin.jar ({0:N0} bytes, sha256 {1})" -f $item.Length, $hash)
exit 0
