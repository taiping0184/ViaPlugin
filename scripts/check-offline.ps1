# ViaPlugin offline readiness check. Read-only. Exits nonzero if a required item is missing.
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'lib\common.ps1')
$root = Get-ViaProjectRoot $PSScriptRoot
$failures = New-Object System.Collections.Generic.List[string]

function Report-Check {
    param(
        [string]$Name,
        [bool]$Ok,
        [string]$Detail,
        [bool]$Required = $true
    )
    if ($Ok) {
        Write-Host ("[ OK ] {0}: {1}" -f $Name, $Detail)
    } elseif ($Required) {
        Write-Host ("[FAIL] {0}: {1}" -f $Name, $Detail)
        $script:failures.Add($Name)
    } else {
        Write-Host ("[INFO] {0}: {1}" -f $Name, $Detail)
    }
}

Write-Host '=== ViaPlugin offline readiness check ==='
Write-Host "Project root: $root"
Write-Host ''

# --- JDK 25 ---
$jdk = Find-ViaJdk25 -Root $root
if ($jdk) {
    $javaExe = Join-Path $jdk 'bin\java.exe'
    $verLine = ((Get-ViaJavaVersionText $javaExe) -split "`r?`n" | Where-Object { $_ -match 'version "' } | Select-Object -First 1)
    Report-Check 'JDK 25' $true "$jdk ($verLine)"
} else {
    Report-Check 'JDK 25' $false 'not found (JAVA_HOME, ..\tools\jdk-25.0.5+8, .cache\jdk25, Program Files)'
}

# --- Gradle wrapper ---
$wrapperFiles = @(
    (Join-Path $root 'gradlew.bat'),
    (Join-Path $root 'gradlew'),
    (Join-Path $root 'gradle\wrapper\gradle-wrapper.jar'),
    (Join-Path $root 'gradle\wrapper\gradle-wrapper.properties')
)
$missingWrapper = @($wrapperFiles | Where-Object { -not (Test-Path -LiteralPath $_ -PathType Leaf) })
Report-Check 'Gradle wrapper' ($missingWrapper.Count -eq 0) $(if ($missingWrapper.Count -eq 0) { 'gradlew.bat, gradlew, gradle-wrapper.jar, gradle-wrapper.properties present' } else { 'missing: ' + (($missingWrapper | ForEach-Object { Split-Path $_ -Leaf }) -join ', ') })

# --- Gradle distribution cache ---
$gradleHome = Join-Path $root '.cache\gradle-home'
$distDirs = @(Get-ChildItem -Path (Join-Path $gradleHome 'wrapper\dists\gradle-*-bin\*\gradle-*') -Directory -ErrorAction SilentlyContinue)
if ($distDirs.Count -gt 0) {
    Report-Check 'Gradle distribution cache' $true ("$($distDirs[0].FullName)")
} else {
    Report-Check 'Gradle distribution cache' $false "no extracted distribution under $gradleHome\wrapper\dists; run setup-online while online"
}
$extractedDirs = @(Get-ChildItem -Path (Join-Path $root '.cache\gradle-dist\gradle-*') -Directory -ErrorAction SilentlyContinue)
if ($extractedDirs.Count -gt 0) {
    Write-Host ("[INFO] Extracted Gradle directory present: {0} (informational; gradlew uses wrapper/dists)" -f $extractedDirs[0].FullName)
}

# --- Dependency caches ---
$modules = Join-Path $gradleHome 'caches\modules-2\files-2.1'
$requiredModules = @(
    @{ Group = 'org.ow2.asm'; Artifact = 'asm'; Kind = 'jar' },
    @{ Group = 'org.ow2.asm'; Artifact = 'asm-analysis'; Kind = 'jar' },
    @{ Group = 'org.ow2.asm'; Artifact = 'asm-commons'; Kind = 'jar' },
    @{ Group = 'org.ow2.asm'; Artifact = 'asm-tree'; Kind = 'jar' },
    @{ Group = 'org.ow2.asm'; Artifact = 'asm-util'; Kind = 'jar' },
    @{ Group = 'com.google.code.gson'; Artifact = 'gson'; Kind = 'jar' },
    @{ Group = 'org.yaml'; Artifact = 'snakeyaml'; Kind = 'jar' },
    @{ Group = 'org.junit.jupiter'; Artifact = 'junit-jupiter'; Kind = 'metadata' },
    @{ Group = 'org.junit.jupiter'; Artifact = 'junit-jupiter-engine'; Kind = 'jar' },
    @{ Group = 'org.junit.platform'; Artifact = 'junit-platform-launcher'; Kind = 'jar' },
    @{ Group = 'com.gradleup.shadow'; Artifact = 'shadow-gradle-plugin'; Kind = 'jar' }
)
$missingModules = New-Object System.Collections.Generic.List[string]
foreach ($mod in $requiredModules) {
    $artifactDir = Join-Path $modules ("{0}\{1}" -f $mod.Group, $mod.Artifact)
    $files = @()
    if (Test-Path -LiteralPath $artifactDir -PathType Container) {
        $filter = if ($mod.Kind -eq 'jar') { '*.jar' } else { '*' }
        $files = @(Get-ChildItem -Path $artifactDir -Recurse -File -Filter $filter -ErrorAction SilentlyContinue)
    }
    if ($files.Count -eq 0) {
        $missingModules.Add(("{0}:{1}" -f $mod.Group, $mod.Artifact))
    }
}
if ($missingModules.Count -eq 0) {
    Report-Check 'Dependency caches' $true "$($requiredModules.Count) required Maven modules cached in modules-2"
} else {
    Report-Check 'Dependency caches' $false ("missing: " + ($missingModules -join ', ') + " (run setup-online while online)")
}

# --- Optional: server jars and bootstraps ---
$serverJars = @(
    'paper-bootstrap-26.1.2\paper.jar',
    'paper-bootstrap-1.21.11\paper.jar',
    'paper-bootstrap-1.21.8\paper.jar'
)
foreach ($rel in $serverJars) {
    $p = Join-Path $root ".cache\$rel"
    if (Test-Path -LiteralPath $p -PathType Leaf) {
        Write-Host ("[INFO] Server bootstrap present: .cache\{0} ({1:N0} bytes)" -f $rel, (Get-Item -LiteralPath $p).Length)
    } else {
        Write-Host ("[INFO] Server bootstrap absent (optional; integration groups using it will be SKIPPED): .cache\{0}" -f $rel)
    }
}
$originalPaper = Join-Path $root '.cache\server\paper-26.1.2-74.jar'
if (Test-Path -LiteralPath $originalPaper -PathType Leaf) {
    Write-Host ("[INFO] Original Paper 26.1.2 paperclip jar present: .cache\server\paper-26.1.2-74.jar")
}

# --- Optional: fixture / third-party plugin jars / build artifact ---
$builtJars = @()
$builtDir = Join-Path $root 'test-fixtures\plugins-built'
if (Test-Path -LiteralPath $builtDir -PathType Container) {
    $builtJars = @(Get-ChildItem -Path $builtDir -File -Filter '*.jar' -ErrorAction SilentlyContinue)
}
Write-Host ("[INFO] Test plugin jars in test-fixtures\plugins-built: {0} (optional; required for real integration runs)" -f $builtJars.Count)

$thirdPartyDir = Join-Path $root 'test-fixtures\plugins-thirdparty'
$thirdPartyJars = @()
if (Test-Path -LiteralPath $thirdPartyDir -PathType Container) {
    $thirdPartyJars = @(Get-ChildItem -Path $thirdPartyDir -File -Filter '*.jar' -ErrorAction SilentlyContinue)
}
Write-Host ("[INFO] Third-party plugin jars in test-fixtures\plugins-thirdparty: {0} (optional; compatibilityTest reports SKIPPED when empty)" -f $thirdPartyJars.Count)

$artifact = Join-Path $root 'build\libs\ViaPlugin.jar'
if (Test-Path -LiteralPath $artifact -PathType Leaf) {
    Write-Host ("[INFO] Build artifact present: build\libs\ViaPlugin.jar ({0:N0} bytes)" -f (Get-Item -LiteralPath $artifact).Length)
} else {
    Write-Host '[INFO] Build artifact absent: build\libs\ViaPlugin.jar (run build-offline)'
}

Write-Host ''
if ($failures.Count -eq 0) {
    Write-Host '[ OK ] Offline environment is ready for build/test (required items present).'
    exit 0
}
Write-Host ("[FAIL] Offline environment is NOT ready; missing required items: {0}" -f ($failures -join ', '))
exit 1
