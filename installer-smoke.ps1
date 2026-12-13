$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$jarPath = Join-Path $root 'jnew.jar'
$javaPath = (Get-Command java -ErrorAction Stop).Source
$registry = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
$hadPath = $registry.GetValueNames() -contains 'Path'
if ($hadPath) {
    $savedPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
    $savedKind = $registry.GetValueKind('Path')
}
$registry.Dispose()
$ownershipKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $false)
$hadOwnershipHash = $null -ne $ownershipKey -and ($ownershipKey.GetValueNames() -contains 'InstallRecordSha256')
if ($hadOwnershipHash) { $savedOwnershipHash = [string]$ownershipKey.GetValue('InstallRecordSha256', '') }
if ($null -ne $ownershipKey) { $ownershipKey.Dispose() }
$savedLocalAppData = $env:LOCALAPPDATA
$localRoot = $null
$passed = 0

function Assert-InstallCase([string]$Name, [bool]$Condition, [string]$Details = '') {
    if (-not $Condition) { throw "FAIL: $Name $Details" }
    $script:passed++
    Write-Output "PASS: $Name"
}

function Set-RegistryPath([string]$Value, $Kind = [Microsoft.Win32.RegistryValueKind]::ExpandString) {
    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
    try { $key.SetValue('Path', $Value, $Kind) } finally { $key.Dispose() }
}

function Set-InstallOwnershipHash([string]$Value) {
    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\jnew')
    try { $key.SetValue('InstallRecordSha256', $Value, [Microsoft.Win32.RegistryValueKind]::String) } finally { $key.Dispose() }
}

function Invoke-WithInput([string]$Directory, [string[]]$Arguments, [string]$InputText = '') {
    Push-Location $Directory
    try {
        $output = $InputText | & $script:javaPath -jar $script:jarPath @Arguments 2>&1
        return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($output -join "`n") }
    } finally { Pop-Location }
}

function Invoke-ArtifactWithInput([string]$ArtifactJar, [string]$Directory, [string]$LocalData, [string[]]$Arguments, [string]$InputText = '') {
    $previousLocalData = $env:LOCALAPPDATA
    $env:LOCALAPPDATA = $LocalData
    Push-Location $Directory
    try {
        $output = $InputText | & $script:javaPath -jar $ArtifactJar @Arguments 2>&1
        return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($output -join "`n") }
    } finally {
        Pop-Location
        $env:LOCALAPPDATA = $previousLocalData
    }
}

function Get-RegistryPathText {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { return [string]$key.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) }
    finally { $key.Dispose() }
}

function Invoke-BatchWithInput([string]$BatchPath, [string]$InputText) {
    $cmdLine = 'echo ' + $InputText + '|call "' + $BatchPath + '"'
    $output = & cmd.exe /d /s /c $cmdLine 2>&1
    return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($output -join "`n") }
}

try {
    $localRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew installer tests with spaces-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $localRoot | Out-Null
    $env:LOCALAPPDATA = $localRoot
    $installDir = Join-Path $localRoot 'jnew'
    Set-RegistryPath 'InitialIsolatedPathA;InitialIsolatedPathB' ([Microsoft.Win32.RegistryValueKind]::String)
    $isolatedOwnershipKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\jnew')
    try { $isolatedOwnershipKey.DeleteValue('InstallRecordSha256', $false) } finally { $isolatedOwnershipKey.Dispose() }

    $testClasses = Join-Path $localRoot 'regression classes'
    New-Item -ItemType Directory -Path $testClasses | Out-Null
    & javac --release 17 -cp $jarPath -d $testClasses (Join-Path $root 'tests\InstallationCommandRegressionChecks.java')
    if ($LASTEXITCODE -ne 0) { throw 'Could not compile installation regression checks.' }
    $regressionOutput = & $javaPath -cp "$testClasses;$jarPath" InstallationCommandRegressionChecks $root $installDir $jarPath 2>&1
    $regressionCode = $LASTEXITCODE
    Assert-InstallCase 'Registry PATH types, Unicode, empty/missing/long values, normalization, concurrency, process bounds, and installer regressions' ($regressionCode -eq 0) ($regressionOutput -join "`n")

    Set-RegistryPath '  KeepEntryA;KeepEntryB  ' ([Microsoft.Win32.RegistryValueKind]::String)
    $r = Invoke-WithInput $root @('install') "y`n"
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $actualPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames); $actualKind = $registry.GetValueKind('Path') } finally { $registry.Dispose() }
    Assert-InstallCase 'Java install copies files and adds current-user PATH while preserving PATH text and type' ($r.Code -eq 0 -and (Test-Path (Join-Path $installDir 'jnew.jar')) -and (Test-Path (Join-Path $installDir 'jnew.bat')) -and $actualPath -ceq "  KeepEntryA;KeepEntryB  ;$installDir" -and $actualKind -eq [Microsoft.Win32.RegistryValueKind]::String) "$($r.Text) | path=[$actualPath] expected=[  KeepEntryA;KeepEntryB  ;$installDir] kind=$actualKind"

    $r = Invoke-WithInput $root @('install')
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $repeatedPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Java install is idempotent without duplicate PATH entries' ($r.Code -eq 0 -and $repeatedPath -ceq $actualPath) $r.Text

    $installedJar = Join-Path $installDir 'jnew.jar'
    $installedMarker = Join-Path $installDir '.jnew-install'
    $originalJarBytes = [IO.File]::ReadAllBytes($installedJar)
    $originalMarkerBytes = [IO.File]::ReadAllBytes($installedMarker)
    $installedLauncher = Join-Path $installDir 'jnew.bat'
    $originalLauncherBytes = [IO.File]::ReadAllBytes($installedLauncher)
    [IO.File]::WriteAllText($installedLauncher, "@echo off`r`necho user modified launcher`r`n")
    $r = Invoke-WithInput $root @('uninstall') "yes`n"
    Assert-InstallCase 'Uninstall preserves a user-modified installed launcher and explains recovery' ($r.Code -ne 0 -and (Test-Path $installedJar) -and (Test-Path $installedLauncher) -and $r.Text.Contains('modified file')) $r.Text
    [IO.File]::WriteAllBytes($installedLauncher, $originalLauncherBytes)
    [IO.File]::WriteAllText($installedJar, 'user-modified jar')
    $r = Invoke-WithInput $root @('uninstall') "yes`n"
    Assert-InstallCase 'Uninstall preserves a user-modified installed file' ($r.Code -ne 0 -and (Test-Path $installedJar) -and (Test-Path (Join-Path $installDir 'jnew.bat'))) $r.Text

    $recordLines = [IO.File]::ReadAllLines($installedMarker)
    $recordLines[2] = (Get-FileHash -LiteralPath $installedJar -Algorithm SHA256).Hash.ToLowerInvariant()
    [IO.File]::WriteAllLines($installedMarker, $recordLines, [Text.Encoding]::ASCII)
    $forgedMarkerHash = (Get-FileHash -LiteralPath $installedMarker -Algorithm SHA256).Hash.ToLowerInvariant()
    Set-InstallOwnershipHash $forgedMarkerHash
    $r = Invoke-WithInput $root @('uninstall') "yes`n"
    Assert-InstallCase 'Forged ownership record cannot authorize deletion of modified files' ($r.Code -ne 0 -and (Test-Path $installedJar) -and (Test-Path (Join-Path $installDir 'jnew.bat'))) $r.Text
    [IO.File]::WriteAllBytes($installedJar, $originalJarBytes)
    [IO.File]::WriteAllBytes($installedMarker, $originalMarkerBytes)
    Set-InstallOwnershipHash ((Get-FileHash -LiteralPath $installedMarker -Algorithm SHA256).Hash.ToLowerInvariant())

    Set-Content -LiteralPath (Join-Path $installDir 'keep.txt') 'unrelated'
    $r = Invoke-WithInput $root @('uninstall') "yes`n"
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $afterUninstallPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Java uninstall removes only its PATH entry and preserves unrelated files' ($r.Code -eq 0 -and $afterUninstallPath -ceq '  KeepEntryA;KeepEntryB  ' -and (Test-Path (Join-Path $installDir 'keep.txt')) -and -not (Test-Path (Join-Path $installDir 'jnew.jar'))) $r.Text
    $r = Invoke-WithInput $root @('uninstall')
    Assert-InstallCase 'Repeated Java uninstall is harmless' ($r.Code -eq 0)

    $olderRoot = Join-Path $localRoot 'older release build'
    $olderSource = Join-Path $olderRoot 'sources'
    $olderClasses = Join-Path $olderRoot 'classes'
    $olderPayload = Join-Path $olderRoot 'payload'
    New-Item -ItemType Directory -Path $olderSource,$olderClasses,$olderPayload | Out-Null
    Copy-Item -LiteralPath (Join-Path $root 'src') -Destination $olderSource -Recurse
    $olderParser = Join-Path $olderSource 'src\CommandParser.java'
    $olderText = [IO.File]::ReadAllText($olderParser)
    if (-not $olderText.Contains('"1.1.0"')) { throw 'Could not prepare the older-version lifecycle fixture.' }
    [IO.File]::WriteAllText($olderParser, $olderText.Replace('"1.1.0"', '"1.0.0"'), [Text.UTF8Encoding]::new($false))
    $olderJavaSources = @(Get-ChildItem -LiteralPath $olderSource -Filter '*.java' -Recurse | ForEach-Object { $_.FullName })
    & javac --release 17 -d $olderClasses @olderJavaSources
    if ($LASTEXITCODE -ne 0) { throw 'Could not compile the older-version lifecycle fixture.' }
    $olderJar = Join-Path $olderPayload 'jnew.jar'
    & jar --create --file $olderJar --manifest (Join-Path $root 'MANIFEST.MF') -C $olderClasses .
    if ($LASTEXITCODE -ne 0) { throw 'Could not package the older-version lifecycle fixture.' }
    Copy-Item -LiteralPath (Join-Path $root 'jnew.bat') -Destination (Join-Path $olderPayload 'jnew.bat')
    $olderVersion = & $javaPath -jar $olderJar --version 2>&1
    $olderVersionText = $olderVersion -join "`n"
    Assert-InstallCase 'Older lifecycle fixture reports its older application version' ($LASTEXITCODE -eq 0 -and $olderVersionText -match '(?m)^jnew 1\.0\.0$') $olderVersionText

    $upgradeLocal = Join-Path $localRoot 'upgrade lifecycle local'
    $upgradeInstall = Join-Path $upgradeLocal 'jnew'
    Set-RegistryPath 'UpgradeKeepA;UpgradeKeepB' ([Microsoft.Win32.RegistryValueKind]::String)
    $r = Invoke-ArtifactWithInput $olderJar $olderPayload $upgradeLocal @('install') "y`n"
    Set-Content -LiteralPath (Join-Path $upgradeInstall 'user-note.txt') 'preserve through upgrade'
    $rUpgrade = Invoke-ArtifactWithInput $jarPath $root $upgradeLocal @('install')
    $upgradeVersion = & $javaPath -jar (Join-Path $upgradeInstall 'jnew.jar') --version 2>&1
    $upgradeVersionText = $upgradeVersion -join "`n"
    Assert-InstallCase 'Newer release upgrades an older owned install and preserves unrelated files' ($r.Code -eq 0 -and $rUpgrade.Code -eq 0 -and $LASTEXITCODE -eq 0 -and $upgradeVersionText -match '(?m)^jnew 1\.1\.0$' -and (Get-Content -LiteralPath (Join-Path $upgradeInstall 'user-note.txt') -Raw).Trim() -eq 'preserve through upgrade' -and (Get-RegistryPathText).Contains($upgradeInstall)) "$($r.Text) $($rUpgrade.Text) $upgradeVersionText"
    $r = Invoke-ArtifactWithInput $jarPath $root $upgradeLocal @('uninstall') "y`n"
    Assert-InstallCase 'Uninstall after upgrade removes jnew files and preserves unrelated content' ($r.Code -eq 0 -and -not (Test-Path (Join-Path $upgradeInstall 'jnew.jar')) -and (Test-Path (Join-Path $upgradeInstall 'user-note.txt')) -and (Get-RegistryPathText) -eq 'UpgradeKeepA;UpgradeKeepB') $r.Text

    $oldUninstallLocal = Join-Path $localRoot 'older uninstall local'
    $oldUninstallDir = Join-Path $oldUninstallLocal 'jnew'
    Set-RegistryPath 'OldUninstallKeepA;OldUninstallKeepB' ([Microsoft.Win32.RegistryValueKind]::String)
    $r = Invoke-ArtifactWithInput $olderJar $olderPayload $oldUninstallLocal @('install') "y`n"
    Set-Content -LiteralPath (Join-Path $oldUninstallDir 'user-note.txt') 'preserve during uninstall'
    $rNewUninstall = Invoke-ArtifactWithInput $jarPath $root $oldUninstallLocal @('uninstall') "yes`n"
    $oldPathBeforeCleanup = Get-RegistryPathText
    Assert-InstallCase 'Newer release safely refuses to uninstall a different release and preserves its files and PATH' ($r.Code -eq 0 -and $rNewUninstall.Code -ne 0 -and $rNewUninstall.Text.Contains('different jnew release') -and (Test-Path (Join-Path $oldUninstallDir 'jnew.jar')) -and (Test-Path (Join-Path $oldUninstallDir 'jnew.bat')) -and (Test-Path (Join-Path $oldUninstallDir 'user-note.txt')) -and $oldPathBeforeCleanup -eq "OldUninstallKeepA;OldUninstallKeepB;$oldUninstallDir") "$($r.Text) $($rNewUninstall.Text)"
    $rOldUninstall = Invoke-ArtifactWithInput $olderJar $olderPayload $oldUninstallLocal @('uninstall') "yes`n"
    Assert-InstallCase 'Matching older release can uninstall its intact payload and preserves unrelated files and PATH entries' ($rOldUninstall.Code -eq 0 -and -not (Test-Path (Join-Path $oldUninstallDir 'jnew.jar')) -and (Test-Path (Join-Path $oldUninstallDir 'user-note.txt')) -and (Get-RegistryPathText) -eq 'OldUninstallKeepA;OldUninstallKeepB') $rOldUninstall.Text

    $duplicateTarget = Join-Path $localRoot 'jnew'
    Set-RegistryPath ("KeepOne;" + $duplicateTarget.ToUpperInvariant() + '\;KeepTwo')
    $r = Invoke-WithInput $root @('install')
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $duplicatePath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Existing PATH duplicate with case and trailing slash is not added again' ($r.Code -eq 0 -and $duplicatePath -ceq ("KeepOne;" + $duplicateTarget.ToUpperInvariant() + '\;KeepTwo')) $r.Text
    $r = Invoke-WithInput $root @('uninstall') "y`n"
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $duplicateAfter = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Uninstall preserves a pre-existing PATH entry' ($r.Code -eq 0 -and $duplicateAfter -ceq $duplicatePath) $r.Text

    Set-RegistryPath 'StandaloneKeepA;StandaloneKeepB' ([Microsoft.Win32.RegistryValueKind]::ExpandString)
    $r = Invoke-BatchWithInput (Join-Path $root 'install.bat') 'y'
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $standalonePath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Standalone Windows installer works without invoking jnew' ($r.Code -eq 0 -and (Test-Path (Join-Path $installDir 'jnew.jar')) -and (Test-Path (Join-Path $installDir 'jnew.bat')) -and $standalonePath -ceq "StandaloneKeepA;StandaloneKeepB;$installDir") $r.Text

    $standaloneJar = Join-Path $installDir 'jnew.jar'
    $standaloneMarker = Join-Path $installDir '.jnew-install'
    $standaloneJarBytes = [IO.File]::ReadAllBytes($standaloneJar)
    $standaloneMarkerBytes = [IO.File]::ReadAllBytes($standaloneMarker)
    [IO.File]::WriteAllText($standaloneJar, 'modified standalone JAR')
    $standaloneRecord = [IO.File]::ReadAllLines($standaloneMarker)
    $standaloneRecord[2] = (Get-FileHash -LiteralPath $standaloneJar -Algorithm SHA256).Hash.ToLowerInvariant()
    [IO.File]::WriteAllLines($standaloneMarker, $standaloneRecord, [Text.Encoding]::ASCII)
    Set-InstallOwnershipHash ((Get-FileHash -LiteralPath $standaloneMarker -Algorithm SHA256).Hash.ToLowerInvariant())
    $r = Invoke-BatchWithInput (Join-Path $root 'uninstall.bat') 'y'
    Assert-InstallCase 'Standalone uninstaller rejects a forged record for a modified JAR' ($r.Code -ne 0 -and (Test-Path $standaloneJar) -and (Test-Path (Join-Path $installDir 'jnew.bat'))) $r.Text
    [IO.File]::WriteAllBytes($standaloneJar, $standaloneJarBytes)
    [IO.File]::WriteAllBytes($standaloneMarker, $standaloneMarkerBytes)
    Set-InstallOwnershipHash ((Get-FileHash -LiteralPath $standaloneMarker -Algorithm SHA256).Hash.ToLowerInvariant())

    $r = Invoke-BatchWithInput (Join-Path $root 'install.bat') ''
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $standaloneRepeatedPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Standalone Windows install is repeatable without duplicate PATH entries' ($r.Code -eq 0 -and $standaloneRepeatedPath -ceq $standalonePath) $r.Text
    $r = Invoke-BatchWithInput (Join-Path $root 'uninstall.bat') 'y'
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $standaloneAfter = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Standalone Windows uninstaller restores PATH' ($r.Code -eq 0 -and $standaloneAfter -ceq 'StandaloneKeepA;StandaloneKeepB') $r.Text

    Set-RegistryPath 'CrossInstallerKeepA;CrossInstallerKeepB' ([Microsoft.Win32.RegistryValueKind]::String)
    $r = Invoke-BatchWithInput (Join-Path $root 'install.bat') 'y'
    $standaloneRecordText = [IO.File]::ReadAllText((Join-Path $installDir '.jnew-install'))
    $rJavaUninstall = Invoke-WithInput $root @('uninstall') "yes`n"
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $crossInstallerPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Java uninstaller accepts the standalone Windows marker and removes its owned PATH entry' ($r.Code -eq 0 -and $standaloneRecordText.Contains("`r`n") -and $rJavaUninstall.Code -eq 0 -and -not (Test-Path (Join-Path $installDir 'jnew.jar')) -and $crossInstallerPath -ceq 'CrossInstallerKeepA;CrossInstallerKeepB') $rJavaUninstall.Text

    $symlinkLocal = Join-Path $localRoot 'symlink installation root'
    $symlinkInstall = Join-Path $symlinkLocal 'jnew'
    $env:LOCALAPPDATA = $symlinkLocal
    Set-RegistryPath $symlinkInstall
    $r = Invoke-WithInput $root @('install')
    if ($r.Code -ne 0) { throw "Could not prepare symlink deletion regression: $($r.Text)" }
    $outsideFile = Join-Path $localRoot 'outside install sentinel.txt'
    Set-Content -LiteralPath $outsideFile 'keep outside'
    $linkedLauncher = Join-Path $symlinkInstall 'jnew.bat'
    [IO.File]::Delete($linkedLauncher)
    $linkCreated = $false
    try { [IO.File]::CreateSymbolicLink($linkedLauncher, $outsideFile); $linkCreated = $true } catch { }
    if ($linkCreated) {
        $r = Invoke-WithInput $root @('uninstall') "y`n"
        Assert-InstallCase 'Uninstall refuses a replaced launcher symlink and preserves its target' ($r.Code -ne 0 -and [IO.File]::Exists($linkedLauncher) -and (Get-Content -LiteralPath $outsideFile -Raw).Trim() -eq 'keep outside') $r.Text
        [IO.File]::Delete($linkedLauncher)
        Copy-Item -LiteralPath (Join-Path $root 'jnew.bat') -Destination $linkedLauncher
    } else {
        Write-Output 'SKIP: installer symbolic-link regression (symlink creation unavailable)'
        Copy-Item -LiteralPath (Join-Path $root 'jnew.bat') -Destination $linkedLauncher
    }
    $r = Invoke-WithInput $root @('uninstall') "y`n"
    if ($r.Code -ne 0) { throw "Could not clean symlink regression installation: $($r.Text)" }

    Set-RegistryPath 'FailureKeepA;FailureKeepB' ([Microsoft.Win32.RegistryValueKind]::String)
    $failureLocal = Join-Path $localRoot 'unowned local data'
    $unownedInstall = Join-Path $failureLocal 'jnew'
    New-Item -ItemType Directory -Path $unownedInstall -Force | Out-Null
    Set-Content -LiteralPath (Join-Path $unownedInstall 'jnew.jar') 'user-owned'
    $env:LOCALAPPDATA = $failureLocal
    $r = Invoke-WithInput $root @('install') "y`n"
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $failurePath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } finally { $registry.Dispose() }
    Assert-InstallCase 'Install failure preserves PATH and unowned files without rollback' ($r.Code -ne 0 -and $failurePath -ceq "FailureKeepA;FailureKeepB;$unownedInstall" -and (Get-Content -LiteralPath (Join-Path $unownedInstall 'jnew.jar') -Raw).Trim() -eq 'user-owned' -and $r.Text.Contains('PATH was not rolled back')) $r.Text

    $incompleteSource = Join-Path $localRoot 'incomplete source'
    New-Item -ItemType Directory -Path $incompleteSource | Out-Null
    Copy-Item -LiteralPath $jarPath -Destination (Join-Path $incompleteSource 'jnew.jar')
    $env:LOCALAPPDATA = Join-Path $localRoot 'missing-payload-local'
    $output = '' | & $javaPath -jar (Join-Path $incompleteSource 'jnew.jar') install 2>&1
    $failureCode = $LASTEXITCODE
    Assert-InstallCase 'Missing installation payload fails before changing PATH or creating target' ($failureCode -ne 0 -and -not (Test-Path $env:LOCALAPPDATA)) ($output -join "`n")

    Write-Output "RESULT: $passed Windows installation checks passed"
} finally {
    $env:LOCALAPPDATA = $savedLocalAppData
    $registry = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
    try {
        if ($hadPath) { $registry.SetValue('Path', $savedPath, $savedKind) }
        else { $registry.DeleteValue('Path', $false) }
    } finally { $registry.Dispose() }
    $ownershipKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\jnew')
    try {
        if ($hadOwnershipHash) { $ownershipKey.SetValue('InstallRecordSha256', $savedOwnershipHash, [Microsoft.Win32.RegistryValueKind]::String) }
        else { $ownershipKey.DeleteValue('InstallRecordSha256', $false) }
        $emptyKey = $ownershipKey.GetValueNames().Count -eq 0
    } finally { $ownershipKey.Dispose() }
    if ($emptyKey) { [Microsoft.Win32.Registry]::CurrentUser.DeleteSubKey('Software\jnew', $false) }
    if ($null -ne $localRoot -and (Test-Path -LiteralPath $localRoot)) { Remove-Item -LiteralPath $localRoot -Recurse -Force }
}
