#!/usr/bin/env pwsh
# Offline regeneration of the vpm-3 mapping pack (src/main/resources/mappings) from cached Paper
# resources using the real ViaMapping generator (MappingGenerator / ViaMapping.jar).
# Requirements: JDK 25 and cached bootstraps under .cache/paper-bootstrap-<version>.
# No network access is performed with -Offline; the legacy tools/mapping/GenerateMappings.java is
# kept only as a vpm-2 reference implementation and is NOT used by the current pipeline.
param(
    [string]$ProjectRoot = "",
    [string]$From = "1.21.8,1.21.9,1.21.10,1.21.11",
    [string]$To = "26.1.2",
    [string]$Output = "src/main/resources/mappings",
    [switch]$Offline
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($ProjectRoot)) {
    $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
}
$ProjectRoot = (Resolve-Path $ProjectRoot).Path

$java = Join-Path (Split-Path -Parent $ProjectRoot) "tools\jdk-25.0.5+8\bin\java.exe"
if (-not (Test-Path $java)) {
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($null -eq $cmd) {
        throw "JDK 25 not found: expected $java or java on PATH"
    }
    $java = $cmd.Source
}
$env:JAVA_HOME = Split-Path -Parent (Split-Path -Parent $java)
$env:TEMP = Join-Path $ProjectRoot ".cache\tmp"
$env:TMP = $env:TEMP
$env:GRADLE_USER_HOME = Join-Path $ProjectRoot ".cache\gradle-home"
New-Item -ItemType Directory -Force -Path $env:TEMP | Out-Null

$jar = Join-Path $ProjectRoot "build\libs\ViaMapping.jar"
if (-not (Test-Path -LiteralPath $jar)) {
    Push-Location $ProjectRoot
    try {
        & (Join-Path $ProjectRoot "gradlew.bat") --offline --no-daemon viaMappingJar
        if ($LASTEXITCODE -ne 0) { throw "gradlew viaMappingJar failed with exit code $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
}

$argsList = @(
    "-Xmx2G", "-jar", $jar, "generate",
    "--from", $From, "--to", $To,
    "--workspace", $ProjectRoot,
    "--output", (Join-Path $ProjectRoot $Output),
    "--report-dir", (Join-Path $ProjectRoot "build\viamapping\analysis\$To"),
    "--manifest-output", (Join-Path $ProjectRoot "build\viamapping\installer-manifest-$To.json")
)
if ($Offline) { $argsList += "--offline" }

Write-Host "Project root: $ProjectRoot"
Write-Host "Java:         $java"
Write-Host "Generator:    $jar (MappingGenerator via ViaMapping CLI)"
& $java @argsList
if ($LASTEXITCODE -ne 0) {
    throw "ViaMapping generate failed with exit code $LASTEXITCODE"
}
