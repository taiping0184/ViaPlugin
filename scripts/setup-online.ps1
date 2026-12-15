# ViaPlugin online dependency setup: runs `gradlew build test` online to cache Gradle/Maven
# dependencies. Does NOT start Paper, does NOT accept the Minecraft EULA, does NOT edit eula.txt.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\common.ps1')
$root = Get-ViaProjectRoot $PSScriptRoot
$jdk = Initialize-ViaEnvironment -Root $root

Write-Host '=== ViaPlugin online setup ==='
Write-Host "Project root    : $root"
Write-Host "JDK 25          : $jdk"
Write-Host "JAVA_HOME       : $env:JAVA_HOME"
Write-Host "TEMP/TMP        : $env:TEMP"
Write-Host "GRADLE_USER_HOME: $env:GRADLE_USER_HOME"
Write-Host ''
Write-Host '--- java -version ---'
$prev = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try { & (Join-Path $jdk 'bin\java.exe') -version } finally { $ErrorActionPreference = $prev }
Write-Host '--- gradlew --version ---'
$rc = Invoke-ViaGradle -Root $root -GradleArgs @('--version', '--console=plain')
if ($rc -ne 0) {
    Write-Host "[FAIL] gradlew --version exited with code $rc"
    exit $rc
}
Write-Host ''
Write-Host 'Running online `gradlew build test` (downloads only Gradle/Maven dependencies).'
Write-Host 'No Paper server is started and eula.txt is never written.'
$rc = Invoke-ViaGradle -Root $root -GradleArgs @('build', 'test', '--console=plain')
if ($rc -ne 0) {
    Write-Host "[FAIL] online build/test exited with code $rc"
    exit $rc
}
Write-Host "[ OK ] Online build + tests succeeded; dependencies cached under $env:GRADLE_USER_HOME"
exit 0
