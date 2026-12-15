param([ValidateSet('TA','TB','TC')][string]$Group='TC')
$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
$oldPair = $env:VIAPLUGIN_TAB_PAIR
try {
    $suffix = $Group.Substring(1).ToLowerInvariant()
    $base = Join-Path $PWD "test-fixtures/servers/thirdparty-$suffix/plugins/TAB"
    $config = Join-Path $base 'config.yml'
    $groups = Join-Path $base 'groups.yml'
    $original = [IO.File]::ReadAllBytes($config)
    $defaults = [IO.File]::ReadAllBytes($groups)
    $utf = [Text.UTF8Encoding]::new($false)
    $changed = $utf.GetString($original) -replace '(?m)^scoreboard:\r?\n  enabled: false', "scoreboard:`n  enabled: true"
    $env:VIAPLUGIN_TAB_PAIR = '1'
    try {
        [IO.File]::WriteAllText($config, $changed, $utf)
        [IO.File]::WriteAllText($groups, @"
_DEFAULT_:
  tabprefix: "VP["
  tagprefix: "VT["
  customtabname: "%player%"
  tabsuffix: "]PV"
  tagsuffix: "]TV"
"@, $utf)
        & .\gradlew.bat --offline thirdPartyTest "-PtpGroup=$Group"
        $status = $LASTEXITCODE
    } finally {
        [IO.File]::WriteAllBytes($config, $original)
        [IO.File]::WriteAllBytes($groups, $defaults)
    }
} finally {
    $env:VIAPLUGIN_TAB_PAIR = $oldPair
    Pop-Location
}
exit $status
