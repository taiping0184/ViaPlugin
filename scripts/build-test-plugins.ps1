<#
.SYNOPSIS
Builds ViaPlugin's realistic test plugin fixtures against the cached real Paper server jars.

.DESCRIPTION
For every fixture under test-plugins/<name>/:
  1. compiles src/main/java with the workspace JDK 25 javac against the cached real Paper
     server jar + Paper API jar for the source version (--release 25 for 26.1.2,
     --release 21 for 1.21.8 / 1.21.11);
  2. copies src/main/resources (plugin.yml);
  3. packs a dev-named jar;
  4. for legacy plugins, reobfuscates mojang -> spigot with tools/fixtures/ReobfTool.java
     and the cached Paper reobf.tiny for that version;
  5. writes the final jar to test-fixtures/plugins-built/<name>.jar;
  6. verifies bytecode major version, plugin.yml metadata, and expected/forbidden constant
     pool references with javap (static check only - no Paper/Minecraft server is launched);
  7. writes test-fixtures/plugins-built/manifest.json, deploy-{A,B,C}.txt and a summary.

Minecraft EULA: this script NEVER launches a Minecraft/Paper server and never writes
eula.txt. It only compiles/transforms jars and runs javap/jar/java tooling.

.PARAMETER JdkHome
JDK 25 home. Defaults to $env:VIAPLUGIN_JDK, then the workspace
tools\jdk-25.0.5+8, then $env:JAVA_HOME.

.PARAMETER SkipDepsDownload
Fail instead of downloading missing ASM 9.9.1 jars into .cache/deps.

.PARAMETER SkipVerification
Skip the javap assertions (not recommended; manifest still records expected refs).

.EXAMPLE
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-test-plugins.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome = '',
    [switch]$SkipDepsDownload,
    [switch]$SkipVerification
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

$Root = Split-Path -Parent $PSScriptRoot
if (-not $Root) { throw 'Unable to resolve repository root from script location.' }

$JarDate = '2026-01-01T00:00:00Z'
$AsmVersion = '9.9.1'
$AsmArtifacts = @('asm', 'asm-commons', 'asm-tree', 'asm-util', 'asm-analysis')
# SHA-256 of the official Maven Central artifacts org.ow2.asm:<artifact>:9.9.1.
$AsmSha256 = @{
    'asm'          = '6f3828a215c920059a5efa2fb55c233d6c54ec5cadca99ce1b1bdd10077c7ddd'
    'asm-commons'  = 'c2319e014ce7199f2b7f7d56d6bb991863168c3f4b6cd6c9f542a4937ef7ef88'
    'asm-tree'     = '0f3555096b720b820bbacab0b515589bee0200bee099bda14c561738ae837ba1'
    'asm-util'     = 'c5ebbbeaf68126af094b42fa4800f59bc4413abd02d95b9aefad722cd257e207'
    'asm-analysis' = '6260bffc8ec008dd1b713702c7994e2c94d188a3da5bef9e87278a16df6a7522'
}
$ApiLibraryGroups = @(
    'io\papermc\paper\paper-api',
    'net\kyori\adventure-api',
    'net\kyori\adventure-key',
    'net\kyori\examination-api',
    'net\kyori\examination-string',
    'net\kyori\option',
    'org\jspecify\jspecify'
)

function Get-RelPath {
    param([string]$Path)
    $full = [System.IO.Path]::GetFullPath($Path)
    $rootFull = [System.IO.Path]::GetFullPath($Root)
    if ($full.StartsWith($rootFull, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $full.Substring($rootFull.Length).TrimStart('\', '/').Replace('\', '/')
    }
    return $full.Replace('\', '/')
}

function Get-FileSha256 {
    param([string]$Path)
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Invoke-Proc {
    param(
        [string]$Exe,
        [string[]]$ArgList
    )
    # Native tools may write warnings to stderr; do not let Windows PowerShell turn
    # redirected stderr into a terminating error. The exit code is the source of truth.
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = @(& $Exe @ArgList 2>&1 | ForEach-Object { $_.ToString() })
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
    if ($exitCode -ne 0) {
        Write-Host ($output -join "`n")
        throw "Command failed with exit code ${exitCode}: $Exe $($ArgList -join ' ')"
    }
    return $output
}

function Get-ZipEntryText {
    param([string]$JarPath, [string]$EntryName)
    $zip = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        $entry = $zip.GetEntry($EntryName)
        if ($null -eq $entry) { return $null }
        $stream = $entry.Open()
        $reader = $null
        try {
            $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
            return $reader.ReadToEnd()
        } finally {
            if ($null -ne $reader) { $reader.Dispose() }
            $stream.Dispose()
        }
    } finally {
        $zip.Dispose()
    }
}

function Get-JavapCompact {
    param([string]$JarPath, [string]$ClassName)
    # Compact away all whitespace so javap's 100-column line wrapping cannot split tokens.
    $lines = @(Invoke-Proc $Javap @('-v', '-p', '-classpath', $JarPath, $ClassName))
    return (($lines -join '') -replace '\s+', '')
}

function Assert-Contains {
    param([string]$Text, [string]$Needle, [string]$Context)
    if ($Text.IndexOf($Needle, [System.StringComparison]::Ordinal) -lt 0) {
        throw "Verification failed for ${Context}: expected to find '$Needle'"
    }
}

function Assert-NotContains {
    param([string]$Text, [string]$Needle, [string]$Context)
    if ($Text.IndexOf($Needle, [System.StringComparison]::Ordinal) -ge 0) {
        throw "Verification failed for ${Context}: did not expect to find '$Needle'"
    }
}

function Resolve-Jdk {
    param([string]$Requested)
    $candidates = @()
    if ($Requested) { $candidates += $Requested }
    if ($env:VIAPLUGIN_JDK) { $candidates += $env:VIAPLUGIN_JDK }
    $candidates += (Join-Path (Split-Path -Parent $Root) 'tools\jdk-25.0.5+8')
    $candidates += (Join-Path $Root '.cache\jdk25')
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($candidate in $candidates) {
        $javacCandidate = Join-Path $candidate 'bin\javac.exe'
        if (Test-Path -LiteralPath $javacCandidate) {
            return ([System.IO.Path]::GetFullPath($candidate))
        }
    }
    throw 'JDK 25 not found. Pass -JdkHome <jdk-25 home> or set VIAPLUGIN_JDK.'
}

function Ensure-AsmDeps {
    $depsDir = Join-Path $Root '.cache\deps'
    $paths = @()
    foreach ($artifact in $AsmArtifacts) {
        $jarPath = Join-Path $depsDir "$artifact-$AsmVersion.jar"
        if (-not (Test-Path -LiteralPath $jarPath)) {
            if ($SkipDepsDownload) {
                throw "Missing ASM dependency $jarPath (remove -SkipDepsDownload to fetch it from Maven Central)."
            }
            New-Item -ItemType Directory -Force -Path $depsDir | Out-Null
            $url = "https://repo.maven.apache.org/maven2/org/ow2/asm/$artifact/$AsmVersion/$artifact-$AsmVersion.jar"
            Write-Host "Downloading $url"
            Invoke-Proc 'curl.exe' @('-4', '-L', '--fail', '--silent', '--show-error', '-o', $jarPath, $url) | Out-Null
        }
        $actual = Get-FileSha256 $jarPath
        if ($actual -ne $AsmSha256[$artifact]) {
            throw "SHA-256 mismatch for $jarPath : expected $($AsmSha256[$artifact]) but got $actual"
        }
        $paths += $jarPath
    }
    return $paths
}

function Resolve-ApiJars {
    param([string]$Version)
    $libs = Join-Path $Root ".cache\paper-bootstrap-$Version\libraries"
    if (-not (Test-Path -LiteralPath $libs)) {
        throw "Missing cached Paper libraries for $Version at $libs"
    }
    $jars = @()
    foreach ($group in $ApiLibraryGroups) {
        $pattern = Join-Path $libs "$group\*\*.jar"
        $found = @(Get-ChildItem -Path $pattern -File -ErrorAction SilentlyContinue | Sort-Object FullName)
        if ($found.Count -eq 0) {
            throw "Missing Paper API/library jar for $Version matching $pattern"
        }
        $jars += $found[0].FullName
    }
    return $jars
}

function Resolve-MappingFile {
    param([string]$Version, [string]$ServerJarPath)
    $mapping = Join-Path $Root ".cache\paper-bootstrap-$Version\META-INF\mappings\reobf.tiny"
    if (Test-Path -LiteralPath $mapping) { return $mapping }
    # Fallback: extract META-INF/mappings/reobf.tiny from the cached server jar if the
    # loose bootstrap copy is absent. Extracted copy goes to TEMP, not into .cache.
    $tmpRoot = Join-Path $env:TEMP 'viaplugin-fixtures'
    New-Item -ItemType Directory -Force -Path $tmpRoot | Out-Null
    $outFile = Join-Path $tmpRoot "reobf-$Version.tiny"
    if (-not (Test-Path -LiteralPath $outFile)) {
        $work = Join-Path $tmpRoot "extract-$Version"
        if (Test-Path -LiteralPath $work) { Remove-Item -Recurse -Force -LiteralPath $work }
        New-Item -ItemType Directory -Force -Path $work | Out-Null
        Push-Location -LiteralPath $work
        try {
            Invoke-Proc $Jar @('xf', $ServerJarPath, 'META-INF/mappings/reobf.tiny') | Out-Null
        } finally {
            Pop-Location
        }
        $extracted = Join-Path $work 'META-INF\mappings\reobf.tiny'
        if (-not (Test-Path -LiteralPath $extracted)) {
            throw "reobf.tiny not found inside $ServerJarPath"
        }
        Move-Item -Force -LiteralPath $extracted -Destination $outFile
    }
    return $outFile
}

# ---------------------------------------------------------------------------
# Tooling / inputs
# ---------------------------------------------------------------------------
$JdkHome = Resolve-Jdk -Requested $JdkHome
$Javac = Join-Path $JdkHome 'bin\javac.exe'
$Java = Join-Path $JdkHome 'bin\java.exe'
$Jar = Join-Path $JdkHome 'bin\jar.exe'
$Javap = Join-Path $JdkHome 'bin\javap.exe'
foreach ($tool in @($Javac, $Java, $Jar, $Javap)) {
    if (-not (Test-Path -LiteralPath $tool)) { throw "Missing JDK tool: $tool" }
}
$JdkJavacVersion = (@(Invoke-Proc $Javac @('-version')) | Select-Object -First 1)
$JdkJavaVersion = (@(Invoke-Proc $Java @('-version')) | Select-Object -First 1)

$AsmJars = @(Ensure-AsmDeps)
$AsmClasspath = $AsmJars -join ';'
$ReobfToolPath = Join-Path $Root 'tools\fixtures\ReobfTool.java'
if (-not (Test-Path -LiteralPath $ReobfToolPath)) { throw "Missing $ReobfToolPath" }

$ServerJars = @{}
$MappingPaths = @{}
$ApiJarsByVersion = @{}
$Classpaths = @{}
$ServerVersions = @('1.21.8', '1.21.9', '1.21.10', '1.21.11', '26.1.2')
foreach ($version in $ServerVersions) {
    $serverJar = Join-Path $Root ".cache\paper-bootstrap-$version\versions\$version\paper-$version.jar"
    if (-not (Test-Path -LiteralPath $serverJar)) { throw "Missing cached Paper $version server jar: $serverJar" }
    $ServerJars[$version] = $serverJar
    if ($version -ne '26.1.2') {
        # 26.1.2 is the target runtime (Mojang names); only legacy jars are reobfuscated.
        $MappingPaths[$version] = Resolve-MappingFile -Version $version -ServerJarPath $serverJar
    }
    $apiJars = @(Resolve-ApiJars -Version $version)
    $ApiJarsByVersion[$version] = $apiJars
    $Classpaths[$version] = (@($serverJar) + $apiJars) -join ';'
}

# ---------------------------------------------------------------------------
# Fixture definitions
# ---------------------------------------------------------------------------
$DeployA = @(
    'legacy-1.21.11-nms.jar',
    'legacy-reflection.jar',
    'incompatible-missing.jar',
    'legacy-api.jar'
)
$DeployB = @(
    'modern-baseline.jar',
    'legacy-1.21.11-nms.jar',
    'legacy-1.21.10-nms.jar',
    'legacy-1.21.9-nms.jar',
    'legacy-1.21.8-nms.jar',
    'legacy-reflection.jar',
    'incompatible-missing.jar',
    'legacy-api.jar'
)
$DeployC = @(
    'modern-baseline.jar',
    'legacy-1.21.11-nms.jar',
    'legacy-1.21.10-nms.jar',
    'legacy-1.21.9-nms.jar',
    'legacy-1.21.8-nms.jar',
    'legacy-reflection.jar',
    'incompatible-missing.jar',
    'legacy-api.jar'
)

$Fixtures = @(
    @{
        Name = 'modern-baseline'
        PluginName = 'ViaProbeModernBaseline'
        ServerVersion = '26.1.2'
        Release = '25'
        Reobfuscate = $false
        MainClass = 'viaprobe.modern.ModernBaselinePlugin'
        ApiVersion = '26.1'
        ClassFileMajor = 69
        Marker = '[VIAPLUGIN-PROBE] modern-baseline=ok'
        NativeBehavior = 'Paper 26.1.2: loads and logs ok marker (control plugin, Java 25 classfiles).'
        ViaPluginBehavior = 'COMPATIBLE/UNCHANGED: must not be modified or copied to transformed output; jar bytes/SHA-256 stay identical.'
        ExpectedRefs = @(
            'org/bukkit/plugin/java/JavaPlugin',
            'org/bukkit/Bukkit.getBukkitVersion:()Ljava/lang/String;'
        )
        ForbiddenRefs = @(
            'net/minecraft/',
            'net.minecraft.',
            'org/bukkit/craftbukkit',
            'v1_21_R',
            'NBTTagCompound',
            'MinecraftServer',
            'InventoryClickType'
        )
    },
    @{
        Name = 'legacy-1.21.11-nms'
        PluginName = 'ViaProbeLegacy12111'
        ServerVersion = '1.21.11'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.legacy12111.Legacy12111NmsPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-1.21.11-nms=ok'
        NativeBehavior = 'Paper 1.21.11: loads through the server runtime plugin remapper and logs ok marker; unremapped 26.1.2 fails linkage (NoClassDefFoundError v1_21_R7/CraftServer or NBTTagCompound) and logs =fail.'
        ViaPluginBehavior = 'ViaPlugin remaps 1.21.11 Spigot names to 26.1.2 Mojang names and enables the plugin; logs ok marker.'
        ExpectedRefs = @(
            'org/bukkit/craftbukkit/v1_21_R7/CraftServer',
            'org/bukkit/craftbukkit/v1_21_R7/CraftServer.getServer:()Lnet/minecraft/server/dedicated/DedicatedServer;',
            'net/minecraft/server/MinecraftServer.am:()I',
            'net/minecraft/server/MinecraftServer.R:()I',
            'net/minecraft/nbt/NBTTagCompound',
            'net/minecraft/nbt/NBTTagCompound."<init>":()V',
            'net/minecraft/nbt/NBTTagCompound.a:(Ljava/lang/String;Ljava/lang/String;)V',
            'net/minecraft/nbt/NBTTagCompound.a:(Ljava/lang/String;I)V',
            'net/minecraft/nbt/NBTTagCompound.i:(Ljava/lang/String;)Ljava/util/Optional;',
            'net/minecraft/nbt/NBTTagCompound.e:(Ljava/lang/String;)Ljava/util/Optional;',
            'net/minecraft/nbt/NBTTagCompound.i:()I',
            'net/minecraft/world/item/ItemStack."<init>":(Lnet/minecraft/world/level/IMaterial;I)V',
            'net/minecraft/world/item/Items.b:Lnet/minecraft/world/item/Item;',
            'net/minecraft/world/item/ItemStack.N:()I',
            'net/minecraft/world/item/ItemStack.f:()Z',
            'net/minecraft/world/item/ItemStack.e:(I)V',
            'net/minecraft/server/level/EntityPlayer'
        )
        ForbiddenRefs = @(
            'org/bukkit/craftbukkit/CraftServer',
            'net/minecraft/nbt/CompoundTag',
            'net/minecraft/server/level/ServerPlayer',
            'net/minecraft/world/inventory/ClickType',
            'net/minecraft/world/item/Items.STONE'
        )
    },
    @{
        Name = 'legacy-1.21.8-nms'
        PluginName = 'ViaProbeLegacy1218'
        ServerVersion = '1.21.8'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.legacy1218.Legacy1218NmsPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-1.21.8-nms=ok'
        NativeBehavior = 'Paper 1.21.8: loads through the server runtime plugin remapper and logs ok marker; 1.21.8 Spigot names (v1_21_R5, MinecraftServer.ak, ItemStack.M) differ from 1.21.11.'
        ViaPluginBehavior = 'ViaPlugin selects the 1.21.8 mapping (not 1.21.11) and enables the plugin; logs ok marker.'
        ExpectedRefs = @(
            'org/bukkit/craftbukkit/v1_21_R5/CraftServer',
            'org/bukkit/craftbukkit/v1_21_R5/CraftServer.getServer:()Lnet/minecraft/server/dedicated/DedicatedServer;',
            'net/minecraft/server/MinecraftServer.ak:()I',
            'net/minecraft/server/MinecraftServer.N:()I',
            'net/minecraft/nbt/NBTTagCompound',
            'net/minecraft/nbt/NBTTagCompound."<init>":()V',
            'net/minecraft/nbt/NBTTagCompound.a:(Ljava/lang/String;Ljava/lang/String;)V',
            'net/minecraft/nbt/NBTTagCompound.a:(Ljava/lang/String;I)V',
            'net/minecraft/nbt/NBTTagCompound.i:(Ljava/lang/String;)Ljava/util/Optional;',
            'net/minecraft/nbt/NBTTagCompound.e:(Ljava/lang/String;)Ljava/util/Optional;',
            'net/minecraft/nbt/NBTTagCompound.i:()I',
            'net/minecraft/world/item/ItemStack."<init>":(Lnet/minecraft/world/level/IMaterial;I)V',
            'net/minecraft/world/item/Items.b:Lnet/minecraft/world/item/Item;',
            'net/minecraft/world/item/ItemStack.M:()I',
            'net/minecraft/world/item/ItemStack.f:()Z',
            'net/minecraft/world/item/ItemStack.e:(I)V',
            'net/minecraft/server/level/EntityPlayer'
        )
        ForbiddenRefs = @(
            'org/bukkit/craftbukkit/CraftServer',
            'net/minecraft/nbt/CompoundTag',
            'net/minecraft/server/level/ServerPlayer',
            'net/minecraft/world/inventory/ClickType',
            'v1_21_R7',
            'net/minecraft/server/MinecraftServer.am:()I',
            'net/minecraft/server/MinecraftServer.R:()I',
            'net/minecraft/world/item/ItemStack.N:()I',
            'net/minecraft/world/item/Items.STONE'
        )
    },
    @{
        Name = 'legacy-1.21.9-nms'
        PluginName = 'ViaProbeLegacy1219'
        ServerVersion = '1.21.9'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.legacy1219.Legacy1219NmsPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-1.21.9-nms=ok'
        NativeBehavior = 'Paper 1.21.9: loads through the server runtime plugin remapper and logs ok marker; 1.21.9 Spigot names use CraftBukkit v1_21_R6.'
        ViaPluginBehavior = 'ViaPlugin resolves the R6 token across 1.21.9/1.21.10 mappings (agreement required), remaps to 26.1.2 Mojang names and logs ok marker.'
        ExpectedRefs = @(
            'org/bukkit/craftbukkit/v1_21_R6/CraftServer',
            'org/bukkit/craftbukkit/v1_21_R6/CraftServer.getServer:()Lnet/minecraft/server/dedicated/DedicatedServer;',
            'net/minecraft/server/MinecraftServer',
            'net/minecraft/nbt/NBTTagCompound',
            'net/minecraft/world/item/ItemStack',
            'net/minecraft/server/level/EntityPlayer'
        )
        ForbiddenRefs = @(
            'org/bukkit/craftbukkit/CraftServer',
            'v1_21_R5',
            'v1_21_R7',
            'net/minecraft/nbt/CompoundTag',
            'net/minecraft/server/level/ServerPlayer'
        )
    },
    @{
        Name = 'legacy-1.21.10-nms'
        PluginName = 'ViaProbeLegacy12110'
        ServerVersion = '1.21.10'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.legacy12110.Legacy12110NmsPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-1.21.10-nms=ok'
        NativeBehavior = 'Paper 1.21.10: loads through the server runtime plugin remapper and logs ok marker; 1.21.10 Spigot names use CraftBukkit v1_21_R6.'
        ViaPluginBehavior = 'ViaPlugin resolves the R6 token across 1.21.9/1.21.10 mappings (agreement required), remaps to 26.1.2 Mojang names and logs ok marker.'
        ExpectedRefs = @(
            'org/bukkit/craftbukkit/v1_21_R6/CraftServer',
            'org/bukkit/craftbukkit/v1_21_R6/CraftServer.getServer:()Lnet/minecraft/server/dedicated/DedicatedServer;',
            'net/minecraft/server/MinecraftServer',
            'net/minecraft/nbt/NBTTagCompound',
            'net/minecraft/world/item/ItemStack',
            'net/minecraft/server/level/EntityPlayer'
        )
        ForbiddenRefs = @(
            'org/bukkit/craftbukkit/CraftServer',
            'v1_21_R5',
            'v1_21_R7',
            'net/minecraft/nbt/CompoundTag',
            'net/minecraft/server/level/ServerPlayer'
        )
    },
    @{
        Name = 'legacy-reflection'
        PluginName = 'ViaProbeLegacyReflection'
        ServerVersion = '1.21.11'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.reflection.LegacyReflectionPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-reflection=ok'
        NativeBehavior = 'Paper 1.21.11: its runtime reflection remapper rewrites the legacy class-name string and the plugin logs ok marker; unremapped 26.1.2 throws ClassNotFoundException (Class.forName("net.minecraft.nbt.NBTTagCompound")) and logs =fail.'
        ViaPluginBehavior = 'ViaReflection rewrites the statically-known legacy class-name string to net.minecraft.nbt.CompoundTag (constructor + toString are identity names) and the plugin logs ok marker. If reflection class-name rewriting is not implemented, this fixture is expected to fail with ClassNotFoundException.'
        ExpectedRefs = @(
            'net.minecraft.nbt.NBTTagCompound',
            'java/lang/Class.forName:(Ljava/lang/String;)Ljava/lang/Class;',
            'java/lang/reflect/Method.invoke:(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;'
        )
        ForbiddenRefs = @(
            'net/minecraft/',
            'org/bukkit/craftbukkit',
            'NBTTagCompound.a',
            'NBTTagCompound.i',
            'NBTTagCompound.e'
        )
    },
    @{
        Name = 'incompatible-missing'
        PluginName = 'ViaProbeIncompatibleMissing'
        ServerVersion = '1.21.11'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.incompatible.IncompatibleMissingPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] incompatible-missing=unexpectedly-ok'
        NativeBehavior = 'Paper 1.21.11: links against InventoryClickType and logs the unexpectedly-ok marker (fixture validity check). Unremapped Paper 26.1.2: fails linkage (NoClassDefFoundError net/minecraft/world/inventory/InventoryClickType); marker absent.'
        ViaPluginBehavior = 'UNSUPPORTED: net.minecraft.world.inventory.ClickType / InventoryClickType is genuinely absent from 26.1.2; ViaPlugin must report UNSUPPORTED and not enable/patch the plugin. Marker must never print on 26.1.2.'
        ExpectedRefs = @(
            'net/minecraft/world/inventory/InventoryClickType',
            'net/minecraft/world/inventory/InventoryClickType.a:Lnet/minecraft/world/inventory/InventoryClickType;',
            'net/minecraft/world/inventory/InventoryClickType.a:()I',
            'getstatic',
            'invokevirtual'
        )
        ForbiddenRefs = @(
            'net/minecraft/world/inventory/ClickType'
        )
    },
    @{
        Name = 'legacy-api'
        PluginName = 'ViaProbeLegacyApi'
        ServerVersion = '1.21.11'
        Release = '21'
        Reobfuscate = $true
        MainClass = 'viaprobe.legacyapi.LegacyApiPlugin'
        ApiVersion = '1.21'
        ClassFileMajor = 65
        Marker = '[VIAPLUGIN-PROBE] legacy-api=ok'
        NativeBehavior = 'Paper 1.21.11: pure Bukkit API plugin with api-version 1.21 logs ok marker. Paper 26.1.2: expected to load and log ok marker unmodified (legacy api-version is accepted, no NMS used).'
        ViaPluginBehavior = 'UNCHANGED/COMPATIBLE: no legacy NMS/CraftBukkit references (reobf changes 0 references); bytecode must not be modified; plugin logs ok marker.'
        ExpectedRefs = @(
            'org/bukkit/Bukkit.getBukkitVersion:()Ljava/lang/String;',
            'java/lang/String.split:(Ljava/lang/String;I)[Ljava/lang/String;'
        )
        ForbiddenRefs = @(
            'net/minecraft/',
            'net.minecraft.',
            'org/bukkit/craftbukkit',
            'v1_21_R',
            'NBTTagCompound',
            'InventoryClickType'
        )
    }
)

# ---------------------------------------------------------------------------
# Build
# ---------------------------------------------------------------------------
$PluginsBuiltDir = Join-Path $Root 'test-fixtures\plugins-built'
if (-not (Test-Path -LiteralPath $PluginsBuiltDir)) {
    New-Item -ItemType Directory -Force -Path $PluginsBuiltDir | Out-Null
}
$BuildRoot = Join-Path $Root 'test-fixtures\build'
if (-not (Test-Path -LiteralPath $BuildRoot)) {
    New-Item -ItemType Directory -Force -Path $BuildRoot | Out-Null
}

Write-Host "ViaPlugin test fixture build"
Write-Host "  root     : $Root"
Write-Host "  javac    : $JdkJavacVersion"
Write-Host "  reobf    : $ReobfToolPath"
Write-Host ""

$pluginManifestEntries = @()

foreach ($fixture in $Fixtures) {
    $name = $fixture.Name
    Write-Host "Building $name ($($fixture.ServerVersion), --release $($fixture.Release), reobf=$($fixture.Reobfuscate))"

    $pluginRoot = Join-Path $Root "test-plugins\$name"
    $sourceDir = Join-Path $pluginRoot 'src\main\java'
    $resourcesDir = Join-Path $pluginRoot 'src\main\resources'
    if (-not (Test-Path -LiteralPath $sourceDir)) { throw "Missing source dir for $name : $sourceDir" }
    if (-not (Test-Path -LiteralPath (Join-Path $resourcesDir 'plugin.yml'))) { throw "Missing plugin.yml for $name" }

    $buildDir = Join-Path $BuildRoot $name
    $classesDir = Join-Path $buildDir 'classes'
    if (Test-Path -LiteralPath $classesDir) { Remove-Item -Recurse -Force -LiteralPath $classesDir }
    New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

    # 1) Compile against the real cached server jar + Paper API jars of the source version.
    $sources = @(Get-ChildItem -Recurse -File -LiteralPath $sourceDir -Filter '*.java' | Sort-Object FullName | ForEach-Object { $_.FullName })
    if ($sources.Count -eq 0) { throw "No Java sources under $sourceDir" }
    $javacArgs = @('--release', [string]$fixture.Release, '-encoding', 'UTF-8', '-classpath', $Classpaths[$fixture.ServerVersion], '-d', $classesDir) + $sources
    Invoke-Proc $Javac $javacArgs | Out-Null

    # 2) Copy resources (plugin.yml).
    Get-ChildItem -Recurse -File -LiteralPath $resourcesDir | ForEach-Object {
        $relative = $_.FullName.Substring($resourcesDir.Length).TrimStart('\')
        $destination = Join-Path $classesDir $relative
        $destinationDir = Split-Path -Parent $destination
        if (-not (Test-Path -LiteralPath $destinationDir)) {
            New-Item -ItemType Directory -Force -Path $destinationDir | Out-Null
        }
        Copy-Item -Force -LiteralPath $_.FullName -Destination $destination
    }

    # 3) Pack dev-named jar.
    $rawJar = Join-Path $buildDir "$name.dev.jar"
    if (Test-Path -LiteralPath $rawJar) { Remove-Item -Force -LiteralPath $rawJar }
    Invoke-Proc $Jar @('--create', '--date', $JarDate, '--file', $rawJar, '-C', $classesDir, '.') | Out-Null

    # 4) Reobfuscate legacy jars with the real Paper reobf.tiny (mojang -> spigot).
    $finalJar = Join-Path $PluginsBuiltDir "$name.jar"
    if ($finalJar -and (Test-Path -LiteralPath $finalJar)) { Remove-Item -Force -LiteralPath $finalJar }
    $reobfSummary = $null
    if ($fixture.Reobfuscate) {
        $mappingPath = $MappingPaths[$fixture.ServerVersion]
        $reobfOutput = @(Invoke-Proc $Java @('-cp', $AsmClasspath, $ReobfToolPath, $mappingPath, $rawJar, $finalJar))
        $reobfSummary = (@($reobfOutput | Where-Object { $_ -like 'ReobfTool:*' }) | Select-Object -First 1)
        if (-not $reobfSummary) { throw "ReobfTool did not print a summary for $name" }
        Write-Host "  $reobfSummary"
    } else {
        Copy-Item -Force -LiteralPath $rawJar -Destination $finalJar
        Write-Host '  (no reobfuscation: already compiled for 26.1.2 Mojang-named runtime)'
    }

    # 5) Inspect final jar: entries, plugin.yml metadata, bytecode major version, refs.
    $entries = @(Invoke-Proc $Jar @('tf', $finalJar) | ForEach-Object { $_.Trim() } | Where-Object { $_ -and -not $_.EndsWith('/') })
    $classEntries = @($entries | Where-Object { $_.EndsWith('.class') } | Sort-Object)
    if ($classEntries.Count -eq 0) { throw "No classes in $finalJar" }
    if (-not ($entries -contains 'plugin.yml')) { throw "plugin.yml missing from $finalJar" }
    $pluginYml = Get-ZipEntryText -JarPath $finalJar -EntryName 'plugin.yml'
    Assert-Contains $pluginYml "name: $($fixture.PluginName)" "$name plugin.yml name"
    Assert-Contains $pluginYml "main: $($fixture.MainClass)" "$name plugin.yml main"
    if ($pluginYml -notmatch ("api-version:\s*'?" + [regex]::Escape($fixture.ApiVersion) + "'?\s*(\r?\n|$)")) {
        throw "Verification failed for $name plugin.yml: expected api-version $($fixture.ApiVersion)"
    }

    $allCompact = ''
    foreach ($classEntry in $classEntries) {
        $className = ($classEntry -replace '\.class$', '') -replace '/', '.'
        $allCompact += (Get-JavapCompact -JarPath $finalJar -ClassName $className) + '||'
    }
    if ($allCompact -notmatch 'majorversion:(\d+)') {
        throw "Verification failed for ${name}: javap did not report a major version"
    }
    $actualMajor = [int]$Matches[1]
    if ($actualMajor -ne [int]$fixture.ClassFileMajor) {
        throw "Verification failed for ${name}: classfile major version $actualMajor, expected $($fixture.ClassFileMajor)"
    }
    if (-not $SkipVerification) {
        foreach ($needle in $fixture.ExpectedRefs) {
            Assert-Contains $allCompact $needle "$name expected reference"
        }
        foreach ($needle in $fixture.ForbiddenRefs) {
            Assert-NotContains $allCompact $needle "$name forbidden reference"
        }
        foreach ($classEntry in $classEntries) {
            Assert-Contains $allCompact ($classEntry -replace '\.class$', '') "$name class entry $classEntry"
        }
        if (-not $fixture.Reobfuscate) {
            # Control plugin: must not contain any legacy mapping output.
            Assert-NotContains (Get-ZipEntryText -JarPath $finalJar -EntryName 'plugin.yml') 'api-version: ''1.21''' "$name modern api-version"
        }
    }

    # 6) Manifest entry.
    $reobfInfo = $null
    if ($fixture.Reobfuscate) {
        $mappingPath = $MappingPaths[$fixture.ServerVersion]
        $reobfInfo = [ordered]@{
            tool          = 'tools/fixtures/ReobfTool.java'
            tinyVersion   = '2'
            namespaces    = 'mojang -> spigot'
            path          = (Get-RelPath $mappingPath)
            sha256        = (Get-FileSha256 $mappingPath)
            summary       = [string]$reobfSummary
        }
    }
    $apiJarEntries = @()
    foreach ($apiJar in $ApiJarsByVersion[$fixture.ServerVersion]) {
        $apiJarEntries += [ordered]@{
            path   = (Get-RelPath $apiJar)
            sha256 = (Get-FileSha256 $apiJar)
        }
    }
    $pluginManifestEntries += [ordered]@{
        name                  = $name
        pluginName            = $fixture.PluginName
        jar                   = "test-fixtures/plugins-built/$name.jar"
        sha256                = (Get-FileSha256 $finalJar)
        sizeBytes             = [int64](Get-Item -LiteralPath $finalJar).Length
        mainClass             = $fixture.MainClass
        pluginApiVersion      = $fixture.ApiVersion
        marker                = $fixture.Marker
        compileRelease        = [int]$fixture.Release
        bytecodeMajorVersion  = $actualMajor
        sourceServerVersion   = $fixture.ServerVersion
        sourceServerJar       = [ordered]@{
            path   = (Get-RelPath $ServerJars[$fixture.ServerVersion])
            sha256 = (Get-FileSha256 $ServerJars[$fixture.ServerVersion])
        }
        paperApiJars          = @($apiJarEntries)
        reobfuscated          = [bool]$fixture.Reobfuscate
        reobfMapping          = $reobfInfo
        classes               = @($classEntries)
        verifiedRefs          = @($fixture.ExpectedRefs)
        forbiddenRefsAbsent   = @($fixture.ForbiddenRefs)
        nativeBehavior        = $fixture.NativeBehavior
        viaPluginExpectation  = $fixture.ViaPluginBehavior
    }

    $hash = (Get-FileSha256 $finalJar)
    Write-Host "  built $name.jar ($($classEntries.Count) class(es), major $actualMajor, sha256 $hash)"
    Write-Host "  marker: $($fixture.Marker)"
    Write-Host ""
}

if ($SkipVerification) {
    Write-Host 'WARNING: -SkipVerification was supplied; javap reference assertions were skipped.'
}

# ---------------------------------------------------------------------------
# Deployment lists, manifest, summary
# ---------------------------------------------------------------------------
function Write-DeployList {
    param([string]$FileName, [string[]]$Jars)
    $path = Join-Path $PluginsBuiltDir $FileName
    [System.IO.File]::WriteAllText($path, (($Jars -join "`r`n") + "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
}
Write-DeployList -FileName 'deploy-A.txt' -Jars $DeployA   # Paper 1.21.11 baseline
Write-DeployList -FileName 'deploy-B.txt' -Jars $DeployB   # Paper 26.1.2, no ViaPlugin
Write-DeployList -FileName 'deploy-C.txt' -Jars $DeployC   # Paper 26.1.2 + ViaPlugin

$dependencyEntries = @()
foreach ($asmJar in $AsmJars) {
    $artifact = [System.IO.Path]::GetFileName($asmJar)
    $dependencyEntries += [ordered]@{
        artifact = "org.ow2.asm:$artifact"
        version  = $AsmVersion
        path     = (Get-RelPath $asmJar)
        sha256   = (Get-FileSha256 $asmJar)
    }
}

$manifestObject = [ordered]@{
    schemaVersion        = 1
    generator            = 'ViaPlugin test fixtures build script'
    buildScript          = 'scripts/build-test-plugins.ps1'
    reobfTool            = 'tools/fixtures/ReobfTool.java'
    builtAtUtc           = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
    jdk                  = [ordered]@{
        home        = [System.IO.Path]::GetRelativePath($Root, $JdkHome)
        javac       = $JdkJavacVersion
        java        = $JdkJavaVersion
    }
    serverNote           = 'Jars were compiled and reobfuscated only. No Paper/Minecraft server was launched and no EULA was accepted.'
    dependencies         = @($dependencyEntries)
    deployment           = [ordered]@{
        A = [ordered]@{ server = 'Paper 1.21.11'; viaPlugin = $false; jars = @($DeployA) }
        B = [ordered]@{ server = 'Paper 26.1.2'; viaPlugin = $false; jars = @($DeployB) }
        C = [ordered]@{ server = 'Paper 26.1.2'; viaPlugin = $true; jars = @($DeployC) }
    }
    plugins              = @($pluginManifestEntries)
}
$manifestPath = Join-Path $PluginsBuiltDir 'manifest.json'
$manifestJson = ($manifestObject | ConvertTo-Json -Depth 14) + "`n"
[System.IO.File]::WriteAllText($manifestPath, $manifestJson, (New-Object System.Text.UTF8Encoding($false)))

Write-Host 'Final artifacts in test-fixtures/plugins-built:'
foreach ($entry in $pluginManifestEntries) {
    Write-Host ("  {0,-28} {1}  {2}" -f "$($entry.name).jar", $entry.sha256, $entry.marker)
}
Write-Host ("Wrote {0} (sha256 {1})" -f (Get-RelPath $manifestPath), (Get-FileSha256 $manifestPath))
Write-Host ('Wrote deploy-A.txt / deploy-B.txt / deploy-C.txt')
Write-Host 'Done. No Paper/Minecraft server was launched.'
