# Shared helpers for ViaPlugin PowerShell scripts (dot-source this file).
# Sets process-local environment only; never writes eula.txt or global machine settings.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Get-ViaProjectRoot {
    param([Parameter(Mandatory = $true)][string]$ScriptDir)
    return (Resolve-Path -LiteralPath (Join-Path $ScriptDir '..')).Path
}

function Get-ViaJavaVersionText {
    param([Parameter(Mandatory = $true)][string]$JavaExe)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $JavaExe -version 2>&1 | ForEach-Object { $_.ToString() } | Out-String
    } catch {
        $out = ''
    } finally {
        $ErrorActionPreference = $prev
    }
    return $out
}

function Find-ViaJdk25 {
    param([Parameter(Mandatory = $true)][string]$Root)

    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) {
        $candidates.Add($env:JAVA_HOME)
    }
    $candidates.Add((Join-Path (Split-Path $Root -Parent) 'tools\jdk-25.0.5+8'))
    $candidates.Add((Join-Path $Root '.cache\jdk25'))
    $programBases = @($env:ProgramFiles, ${env:ProgramFiles(x86)})
    foreach ($base in $programBases) {
        if (-not $base) { continue }
        foreach ($pattern in @('Eclipse Adoptium\jdk-25*', 'Java\jdk-25*', 'Microsoft\jdk-25*', 'Zulu\zulu-25*', 'BellSoft\LibericaJDK-25*')) {
            $found = @(Get-ChildItem -Path (Join-Path $base $pattern) -Directory -ErrorAction SilentlyContinue)
            foreach ($f in $found) {
                $candidates.Add($f.FullName)
            }
        }
    }

    foreach ($candidate in $candidates) {
        if (-not $candidate) { continue }
        $javaExe = Join-Path $candidate 'bin\java.exe'
        if (-not (Test-Path -LiteralPath $javaExe -PathType Leaf)) { continue }
        $versionText = Get-ViaJavaVersionText $javaExe
        if ($versionText -match 'version "25(\.|")') {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    return $null
}

function Initialize-ViaEnvironment {
    param([Parameter(Mandatory = $true)][string]$Root)
    $jdk = Find-ViaJdk25 -Root $Root
    if (-not $jdk) {
        Write-Host '[FAIL] JDK 25 not found. Checked JAVA_HOME, ..\tools\jdk-25.0.5+8, .cache\jdk25 and Program Files.'
        exit 1
    }
    $tmp = Join-Path $Root '.cache\tmp'
    $gradleHome = Join-Path $Root '.cache\gradle-home'
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    New-Item -ItemType Directory -Force -Path $gradleHome | Out-Null
    $env:JAVA_HOME = $jdk
    $env:TEMP = $tmp
    $env:TMP = $tmp
    $env:GRADLE_USER_HOME = $gradleHome
    $env:PATH = (Join-Path $jdk 'bin') + ';' + $env:PATH
    return $jdk
}

function Invoke-ViaGradle {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string[]]$GradleArgs
    )
    $gradlew = Join-Path $Root 'gradlew.bat'
    if (-not (Test-Path -LiteralPath $gradlew -PathType Leaf)) {
        Write-Host "[FAIL] Gradle wrapper not found at $gradlew"
        return 1
    }
    Push-Location -LiteralPath $Root
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $code = 1
    try {
        # Pipe through Write-Host so Gradle output is shown to the user but is NOT captured as the
        # function's return value; only the numeric exit code is returned.
        & $gradlew @GradleArgs 2>&1 | ForEach-Object { Write-Host $_ }
        if ($null -ne $LASTEXITCODE) { $code = [int]$LASTEXITCODE }
    } finally {
        $ErrorActionPreference = $prev
        Pop-Location
    }
    return [int]$code
}

# Read-only: an existing eula.txt in $ServerDir declares eula=true. Never writes.
function Test-ViaEulaAccepted {
    param([Parameter(Mandatory = $true)][string]$ServerDir)
    $file = Join-Path $ServerDir 'eula.txt'
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { return $false }
    $lines = @(Get-Content -LiteralPath $file -ErrorAction SilentlyContinue)
    foreach ($line in $lines) {
        if ([string]$line -match '^\s*eula\s*=\s*true\s*$') { return $true }
    }
    return $false
}

function Get-ViaServerDirs {
    param([Parameter(Mandatory = $true)][string]$Root)
    return @(
        (Join-Path $Root 'test-fixtures\servers\paper-26.1.2-b'),
        (Join-Path $Root 'test-fixtures\servers\paper-26.1.2-c'),
        (Join-Path $Root 'test-fixtures\servers\paper-1.21.11-a')
    )
}

function Test-ViaEulaFileConsent {
    param([Parameter(Mandatory = $true)][string]$Root)
    foreach ($dir in (Get-ViaServerDirs -Root $Root)) {
        if (Test-ViaEulaAccepted -ServerDir $dir) { return $true }
    }
    return $false
}

function Get-ViaSummaryStatus {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return 'MISSING' }
    try {
        $json = Get-Content -LiteralPath $Path -Raw | ConvertFrom-Json
        return [string]$json.status
    } catch {
        return 'UNREADABLE'
    }
}

function Get-ViaStatusText {
    param([string]$Status)
    if ($Status -eq 'SKIPPED') { return 'SKIPPED (NOT A PASS)' }
    return $Status
}
