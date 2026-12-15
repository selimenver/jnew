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

function Invoke-NativeTool([string]$Command, [string[]]$Arguments, [AllowNull()][string]$InputText = $null) {
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        if ($null -eq $InputText) { $output = & $Command @Arguments 2>&1 }
        else { $output = $InputText | & $Command @Arguments 2>&1 }
        $exitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $previousPreference }
    return [pscustomobject]@{ ExitCode = $exitCode; Output = $output }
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
        $result = Invoke-NativeTool $script:javaPath (@('-jar', $script:jarPath) + $Arguments) $InputText
        return [pscustomobject]@{ Code = $result.ExitCode; Text = ($result.Output -join "`n") }
    } finally { Pop-Location }
}

function Invoke-ArtifactWithInput([string]$ArtifactJar, [string]$Directory, [string]$LocalData, [string[]]$Arguments, [string]$InputText = '') {
    $previousLocalData = $env:LOCALAPPDATA
    $env:LOCALAPPDATA = $LocalData
    Push-Location $Directory
    try {
        $result = Invoke-NativeTool $script:javaPath (@('-jar', $ArtifactJar) + $Arguments) $InputText
        return [pscustomobject]@{ Code = $result.ExitCode; Text = ($result.Output -join "`n") }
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
    $result = Invoke-NativeTool 'cmd.exe' @('/d', '/s', '/c', $cmdLine)
    return [pscustomobject]@{ Code = $result.ExitCode; Text = ($result.Output -join "`n") }
}

function Remove-TestOwnershipHash {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $true)
    if ($null -eq $key) { return }
    try { $key.DeleteValue('InstallRecordSha256', $false) } finally { $key.Dispose() }
}

function New-StandalonePayload([string]$Directory, [string]$JarText, [string]$LauncherText) {
    New-Item -ItemType Directory -Path $Directory -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $Directory 'jnew.jar'), $JarText, [Text.Encoding]::ASCII)
    [IO.File]::WriteAllText((Join-Path $Directory 'jnew.bat'), $LauncherText, [Text.Encoding]::ASCII)
}

function New-StandaloneFaultHook([string[]]$Points, [string]$MutatePoint = '', [string]$MutateText = '') {
    $failurePoints = @($Points)
    $mutationPoint = $MutatePoint
    $mutationText = $MutateText
    return {
        param($Name, $Context)
        if ($mutationPoint -and $Name -ceq $mutationPoint) {
            [IO.File]::WriteAllText($Context.Path, $mutationText, [Text.Encoding]::ASCII)
        }
        if ($failurePoints -contains $Name) { throw "injected standalone installer failure at $Name" }
    }.GetNewClosure()
}

function New-StandaloneLockedReplaceHook([string]$DestinationName, $Holder) {
    $targetName = $DestinationName
    $streamHolder = $Holder
    return {
        param($Name, $Context)
        if ($Name -ceq 'before-atomic-file-replace' -and [IO.Path]::GetFileName($Context.Destination) -ceq $targetName) {
            $streamHolder.Stream = [IO.File]::Open($Context.Destination, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::Read)
        }
    }.GetNewClosure()
}

function New-StandaloneRollbackLockHook($Holder) {
    $streamHolder = $Holder
    return {
        param($Name, $Context)
        if ($Name -ceq 'after-replace:jnew.jar') { throw 'injected failure after JAR replacement' }
        if ($Name -ceq 'before-rollback-restore:jnew.jar') {
            $streamHolder.Stream = [IO.File]::Open($Context.Path, [IO.FileMode]::Open, [IO.FileAccess]::ReadWrite, [IO.FileShare]::Read)
        }
    }.GetNewClosure()
}

function Invoke-StandaloneDirect([string]$Action, [string]$SourceDirectory, [string]$LocalData, $Hook = $null,
        [string]$ExpectedJarSha256 = '', [string]$ExpectedLauncherSha256 = '') {
    $oldLocalData = $env:LOCALAPPDATA
    $oldHook = $script:InstallerFaultHook
    $oldConsoleError = [Console]::Error
    $errorText = [IO.StringWriter]::new()
    $env:LOCALAPPDATA = $LocalData
    $script:InstallerFaultHook = $Hook
    [Console]::SetError($errorText)
    try {
        $code = Invoke-JnewInstaller -Action $Action -SourceDirectory $SourceDirectory -Confirmed $true `
            -ExpectedJarSha256 $ExpectedJarSha256 -ExpectedLauncherSha256 $ExpectedLauncherSha256
    } finally {
        [Console]::SetError($oldConsoleError)
        $script:InstallerFaultHook = $oldHook
        $env:LOCALAPPDATA = $oldLocalData
    }
    return [pscustomobject]@{ Code = $code; Text = $errorText.ToString() }
}

function Invoke-StandaloneCrash([string]$Action, [string]$SourceDirectory, [string]$LocalData, [string]$Checkpoint) {
    $scriptPath = Join-Path $script:root 'windows-installer.ps1'
    $childScript = ". '$scriptPath'; `$script:InstallerFaultHook = { param(`$Name, `$Context) if (`$Name -ceq '$Checkpoint') { [Environment]::Exit(73) } }; Invoke-JnewInstaller -Action '$Action' -SourceDirectory '$SourceDirectory' -Confirmed `$true"
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($childScript))
    $powershell51 = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    $previousLocalData = $env:LOCALAPPDATA
    $env:LOCALAPPDATA = $LocalData
    $process = [Diagnostics.Process]::new()
    try {
        $process.StartInfo = [Diagnostics.ProcessStartInfo]::new()
        $process.StartInfo.FileName = $powershell51
        $process.StartInfo.Arguments = '-NoProfile -EncodedCommand ' + $encoded
        $process.StartInfo.UseShellExecute = $false
        $process.StartInfo.RedirectStandardOutput = $true
        $process.StartInfo.RedirectStandardError = $true
        [void]$process.Start()
        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $process.WaitForExit()
        $text = $stdoutTask.GetAwaiter().GetResult() + $stderrTask.GetAwaiter().GetResult()
        return [pscustomobject]@{ Code = $process.ExitCode; Text = $text }
    } finally {
        $process.Dispose()
        $env:LOCALAPPDATA = $previousLocalData
    }
}

function Get-StandaloneState([string]$LocalData) {
    $install = Join-Path $LocalData 'jnew'
    $ownerKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $false)
    try { $ownerHash = if ($null -eq $ownerKey) { $null } else { [string]$ownerKey.GetValue('InstallRecordSha256', $null) } }
    finally { if ($null -ne $ownerKey) { $ownerKey.Dispose() } }
    return @{
        JarHash = if ([IO.File]::Exists((Join-Path $install 'jnew.jar'))) { (Get-FileHash -LiteralPath (Join-Path $install 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
        LauncherHash = if ([IO.File]::Exists((Join-Path $install 'jnew.bat'))) { (Get-FileHash -LiteralPath (Join-Path $install 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
        MarkerHash = if ([IO.File]::Exists((Join-Path $install '.jnew-install'))) { (Get-FileHash -LiteralPath (Join-Path $install '.jnew-install') -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
        OwnerHash = $ownerHash
        Path = Get-RegistryPathText
    }
}

function Get-RegistryValueSnapshot([string]$SubKeyPath, [string]$ValueName) {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($SubKeyPath, $false)
    if ($null -eq $key) {
        return @{ KeyExists = $false; ValueExists = $false; Value = $null; Kind = $null }
    }
    try {
        $valueExists = $key.GetValueNames() -contains $ValueName
        return @{
            KeyExists = $true
            ValueExists = $valueExists
            Value = if ($valueExists) { $key.GetValue($ValueName, $null, [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames) } else { $null }
            Kind = if ($valueExists) { $key.GetValueKind($ValueName) } else { $null }
        }
    } finally { $key.Dispose() }
}

function Restore-RegistryValueSnapshot([string]$SubKeyPath, [string]$ValueName, $Snapshot) {
    if ($Snapshot.KeyExists) {
        $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey($SubKeyPath)
        try {
            if ($Snapshot.ValueExists) { $key.SetValue($ValueName, $Snapshot.Value, $Snapshot.Kind) }
            else { $key.DeleteValue($ValueName, $false) }
        } finally { $key.Dispose() }
        return
    }

    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($SubKeyPath, $true)
    if ($null -eq $key) { return }
    try {
        $key.DeleteValue($ValueName, $false)
        $removeKey = $key.GetValueNames().Count -eq 0 -and $key.GetSubKeyNames().Count -eq 0
    } finally { $key.Dispose() }
    if ($removeKey) { [Microsoft.Win32.Registry]::CurrentUser.DeleteSubKey($SubKeyPath, $false) }
}

function Test-RegistryValueSnapshotEqual($Left, $Right) {
    return $Left.KeyExists -eq $Right.KeyExists -and $Left.ValueExists -eq $Right.ValueExists -and
        $Left.Kind -eq $Right.Kind -and $Left.Value -ceq $Right.Value
}

function Get-StandaloneDirectorySnapshot([string]$Directory) {
    $rows = [Collections.Generic.List[string]]::new()
    foreach ($entry in @(Get-ChildItem -LiteralPath $Directory -Force -Recurse -ErrorAction Stop)) {
        $relativePath = $entry.FullName.Substring($Directory.Length + 1)
        $attributes = [IO.File]::GetAttributes($entry.FullName)
        $row = "$relativePath|$([int]$attributes)"
        if (($attributes -band [IO.FileAttributes]::Directory) -eq 0 -and
                ($attributes -band [IO.FileAttributes]::ReparsePoint) -eq 0) {
            $row += '|' + [Convert]::ToBase64String([IO.File]::ReadAllBytes($entry.FullName))
        }
        $rows.Add($row)
    }
    $sortedRows = $rows.ToArray()
    [Array]::Sort($sortedRows, [StringComparer]::Ordinal)
    return [string]::Join("`n", $sortedRows)
}

function Get-DifferentSha256([string]$Hash) {
    $first = if ($Hash.Substring(0, 1) -ceq '0') { '1' } else { '0' }
    return $first + $Hash.Substring(1)
}

function Invoke-RecoveryPinValidationChecks([string]$SourceDirectory, [string]$LocalRoot) {
    $jarHash = (Get-FileHash -LiteralPath (Join-Path $SourceDirectory 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
    $launcherHash = (Get-FileHash -LiteralPath (Join-Path $SourceDirectory 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $cases = @(
        @{ Name = 'malformed expected JAR SHA-256'; JarHash = 'not-a-sha256'; LauncherHash = $launcherHash },
        @{ Name = 'malformed expected launcher SHA-256'; JarHash = $jarHash; LauncherHash = ('Z' * 64) },
        @{ Name = 'incorrect but well-formed JAR SHA-256'; JarHash = (Get-DifferentSha256 $jarHash); LauncherHash = $launcherHash },
        @{ Name = 'incorrect but well-formed launcher SHA-256'; JarHash = $jarHash; LauncherHash = (Get-DifferentSha256 $launcherHash) }
    )

    foreach ($case in $cases) {
        $fixtureLocal = Join-Path $LocalRoot ('standalone pin validation ' + [guid]::NewGuid().ToString('N'))
        $savedPath = Get-RegistryValueSnapshot 'Environment' 'Path'
        $savedOwner = Get-RegistryValueSnapshot 'Software\jnew' 'InstallRecordSha256'
        $savedLocalAppData = $env:LOCALAPPDATA
        try {
            $before = Start-StandaloneBaseline $fixtureLocal $SourceDirectory 'PinValidationKeepA;PinValidationKeepB'
            $installDirectory = Join-Path $fixtureLocal 'jnew'
            $jarPath = Join-Path $installDirectory 'jnew.jar'
            $launcherPath = Join-Path $installDirectory 'jnew.bat'
            $markerPath = Join-Path $installDirectory '.jnew-install'
            $jarBytes = [Convert]::ToBase64String([IO.File]::ReadAllBytes($jarPath))
            $launcherBytes = [Convert]::ToBase64String([IO.File]::ReadAllBytes($launcherPath))
            $markerBytes = [Convert]::ToBase64String([IO.File]::ReadAllBytes($markerPath))
            $treeSnapshot = Get-StandaloneDirectorySnapshot $installDirectory
            $pathSnapshot = Get-RegistryValueSnapshot 'Environment' 'Path'
            $ownerSnapshot = Get-RegistryValueSnapshot 'Software\jnew' 'InstallRecordSha256'

            $result = Invoke-StandaloneDirect 'recover' $SourceDirectory $fixtureLocal $null $case.JarHash $case.LauncherHash

            $pathAfter = Get-RegistryValueSnapshot 'Environment' 'Path'
            $ownerAfter = Get-RegistryValueSnapshot 'Software\jnew' 'InstallRecordSha256'
            $filesUnchanged = [Convert]::ToBase64String([IO.File]::ReadAllBytes($jarPath)) -ceq $jarBytes -and
                [Convert]::ToBase64String([IO.File]::ReadAllBytes($launcherPath)) -ceq $launcherBytes -and
                [Convert]::ToBase64String([IO.File]::ReadAllBytes($markerPath)) -ceq $markerBytes
            $treeUnchanged = (Get-StandaloneDirectorySnapshot $installDirectory) -ceq $treeSnapshot
            $stateAfter = Get-StandaloneState $fixtureLocal
            $unchanged = $result.Code -ne 0 -and $filesUnchanged -and
                (Test-RegistryValueSnapshotEqual $pathSnapshot $pathAfter) -and
                (Test-RegistryValueSnapshotEqual $ownerSnapshot $ownerAfter) -and
                $stateAfter.Path -ceq $before.Path -and $stateAfter.OwnerHash -ceq $before.OwnerHash -and
                $treeUnchanged
            Assert-InstallCase "Recovery rejects $($case.Name) without changing payloads, marker, ownership, PATH, or transaction artifacts" `
                $unchanged "$($result.Text) filesUnchanged=$filesUnchanged treeUnchanged=$treeUnchanged"
        } finally {
            Restore-RegistryValueSnapshot 'Environment' 'Path' $savedPath
            Restore-RegistryValueSnapshot 'Software\jnew' 'InstallRecordSha256' $savedOwner
            $env:LOCALAPPDATA = $savedLocalAppData
        }
    }
}

function Start-StandaloneBaseline([string]$LocalData, [string]$OldSource, [string]$PathText) {
    New-Item -ItemType Directory -Path $LocalData -Force | Out-Null
    Set-RegistryPath $PathText ([Microsoft.Win32.RegistryValueKind]::String)
    Remove-TestOwnershipHash
    $result = Invoke-StandaloneDirect 'install' $OldSource $LocalData
    if ($result.Code -ne 0) { throw "Could not create standalone transaction fixture: $($result.Text)" }
    return Get-StandaloneState $LocalData
}

function Assert-RestoredStandaloneState($Before, [string]$LocalData, [string]$Name) {
    $after = Get-StandaloneState $LocalData
    $restored = $after.JarHash -ceq $Before.JarHash -and $after.LauncherHash -ceq $Before.LauncherHash -and $after.MarkerHash -ceq $Before.MarkerHash -and $after.OwnerHash -ceq $Before.OwnerHash -and $after.Path -ceq $Before.Path
    Assert-InstallCase $Name $restored `
        "jar=$($after.JarHash) launcher=$($after.LauncherHash) marker=$($after.MarkerHash) owner=$($after.OwnerHash) path=$($after.Path)"
}

function Invoke-StandaloneTransactionFailureChecks {
    . (Join-Path $root 'windows-installer.ps1')
    $fixtureRoot = Join-Path $localRoot 'standalone transaction fixtures'
    $oldSource = Join-Path $fixtureRoot 'old release'
    $newSource = Join-Path $fixtureRoot 'new release'
    New-StandalonePayload $oldSource 'previous standalone payload' "@echo off`r`necho previous`r`n"
    New-StandalonePayload $newSource 'replacement standalone payload' "@echo off`r`necho replacement`r`n"
    Invoke-RecoveryPinValidationChecks $oldSource $localRoot
    $cases = @(
        @{ Name = 'upgrade failure after JAR replacement restores all old files'; Point = 'after-replace:jnew.jar' },
        @{ Name = 'registry ownership update failure restores files and registry'; Point = 'after-ownership-hash-write' }
    )
    foreach ($case in $cases) {
        $localData = Join-Path $localRoot ('standalone rollback ' + [guid]::NewGuid().ToString('N'))
        $before = Start-StandaloneBaseline $localData $oldSource 'StandaloneTxKeepA;StandaloneTxKeepB'
        $hook = New-StandaloneFaultHook @($case.Point)
        $result = Invoke-StandaloneDirect 'install' $newSource $localData $hook
        Assert-RestoredStandaloneState $before $localData $case.Name
        if ($result.Code -eq 0) { throw "Injected upgrade failure was accepted: $($case.Name)" }
    }

    foreach ($destinationName in @('jnew.bat', '.jnew-install')) {
        $localData = Join-Path $localRoot ('standalone replacement failure ' + [guid]::NewGuid().ToString('N'))
        $before = Start-StandaloneBaseline $localData $oldSource 'StandaloneReplaceKeepA;StandaloneReplaceKeepB'
        $holder = @{ Stream = $null }
        $lockHook = New-StandaloneLockedReplaceHook $destinationName $holder
        $result = Invoke-StandaloneDirect 'install' $newSource $localData $lockHook
        if ($null -ne $holder.Stream) { $holder.Stream.Dispose() }
        $testName = if ($destinationName -ceq 'jnew.bat') { 'Actual launcher File.Replace failure rolls back the JAR' } else { 'Actual ownership marker File.Replace failure rolls back both payload files' }
        Assert-RestoredStandaloneState $before $localData $testName
        if ($result.Code -eq 0) { throw "Actual File.Replace failure was accepted for $destinationName" }
    }

    $rollbackLocal = Join-Path $localRoot ('standalone rollback failure ' + [guid]::NewGuid().ToString('N'))
    $rollbackBefore = Start-StandaloneBaseline $rollbackLocal $oldSource 'RollbackKeepA;RollbackKeepB'
    $rollbackHolder = @{ Stream = $null }
    $rollbackHook = New-StandaloneRollbackLockHook $rollbackHolder
    $rollbackResult = Invoke-StandaloneDirect 'install' $newSource $rollbackLocal $rollbackHook
    if ($null -ne $rollbackHolder.Stream) { $rollbackHolder.Stream.Dispose() }
    $rollbackInstall = Join-Path $rollbackLocal 'jnew'
    $rollbackBackup = Get-ChildItem -LiteralPath $rollbackInstall -Filter '.jnew-backup-*-jar' -File | Select-Object -First 1
    $rollbackBackupVerified = $null -ne $rollbackBackup -and (Get-FileHash -LiteralPath $rollbackBackup.FullName -Algorithm SHA256).Hash.ToLowerInvariant() -ceq $rollbackBefore.JarHash
    Assert-InstallCase 'Rollback failure retains and reports the verified JAR backup' ($rollbackResult.Code -ne 0 -and $rollbackBackupVerified -and $rollbackResult.Text.Contains($rollbackBackup.FullName)) "$($rollbackResult.Text)"

    $markerRollbackLocal = Join-Path $localRoot ('standalone marker rollback failure ' + [guid]::NewGuid().ToString('N'))
    $markerRollbackBefore = Start-StandaloneBaseline $markerRollbackLocal $oldSource 'MarkerRollbackKeepA;MarkerRollbackKeepB'
    $markerRollbackHook = New-StandaloneFaultHook @('after-ownership-hash-write', 'before-rollback-restore:.jnew-install')
    $markerRollbackResult = Invoke-StandaloneDirect 'install' $newSource $markerRollbackLocal $markerRollbackHook
    $markerRollbackDir = Join-Path $markerRollbackLocal 'jnew'
    $markerRollbackBackup = Get-ChildItem -LiteralPath $markerRollbackDir -Filter '.jnew-backup-*-marker' -File | Select-Object -First 1
    $markerRollbackBackupValid = $null -ne $markerRollbackBackup -and
        (Get-FileHash -LiteralPath $markerRollbackBackup.FullName -Algorithm SHA256).Hash.ToLowerInvariant() -ceq $markerRollbackBefore.MarkerHash
    $markerRollbackAfter = Get-StandaloneState $markerRollbackLocal
    Assert-InstallCase 'Failed marker rollback preserves the old marker backup and independent registry rollback' `
        ($markerRollbackResult.Code -ne 0 -and $markerRollbackBackupValid -and
            $markerRollbackAfter.OwnerHash -ceq $markerRollbackBefore.OwnerHash -and
            $markerRollbackAfter.JarHash -ceq $markerRollbackBefore.JarHash -and
            $markerRollbackAfter.LauncherHash -ceq $markerRollbackBefore.LauncherHash -and
            $markerRollbackResult.Text.Contains($markerRollbackBackup.FullName)) $markerRollbackResult.Text
    $markerRollbackRecovery = Invoke-StandaloneDirect 'recover' $oldSource $markerRollbackLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $markerRollbackRecoveredState = Get-StandaloneState $markerRollbackLocal
    Assert-InstallCase 'Pinned recovery repairs failed marker restoration without trusting the failed-upgrade marker' `
        ($markerRollbackRecovery.Code -eq 0 -and $markerRollbackRecoveredState.MarkerHash -ceq $markerRollbackRecoveredState.OwnerHash -and
            $markerRollbackRecoveredState.JarHash -ceq $markerRollbackBefore.JarHash -and
            $markerRollbackRecoveredState.LauncherHash -ceq $markerRollbackBefore.LauncherHash) $markerRollbackRecovery.Text

    $registryRollbackLocal = Join-Path $localRoot ('standalone registry rollback failure ' + [guid]::NewGuid().ToString('N'))
    $registryRollbackBefore = Start-StandaloneBaseline $registryRollbackLocal $oldSource 'RegistryRollbackKeepA;RegistryRollbackKeepB'
    $registryRollbackHook = New-StandaloneFaultHook @('after-ownership-hash-write', 'before-ownership-rollback')
    $registryRollbackResult = Invoke-StandaloneDirect 'install' $newSource $registryRollbackLocal $registryRollbackHook
    $registryRollbackAfter = Get-StandaloneState $registryRollbackLocal
    Assert-InstallCase 'Failed registry rollback preserves the restored marker and payload evidence' `
        ($registryRollbackResult.Code -ne 0 -and
            $registryRollbackAfter.MarkerHash -ceq $registryRollbackBefore.MarkerHash -and
            $registryRollbackAfter.JarHash -ceq $registryRollbackBefore.JarHash -and
            $registryRollbackAfter.LauncherHash -ceq $registryRollbackBefore.LauncherHash -and
            $registryRollbackAfter.OwnerHash -cne $registryRollbackBefore.OwnerHash -and
            @(Get-ChildItem -LiteralPath (Join-Path $registryRollbackLocal 'jnew') -Directory -Filter '.jnew-stage-*').Count -gt 0) $registryRollbackResult.Text
    $registryRollbackRecovery = Invoke-StandaloneDirect 'recover' $oldSource $registryRollbackLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $registryRollbackRecoveredState = Get-StandaloneState $registryRollbackLocal
    Assert-InstallCase 'Pinned recovery repairs failed registry restoration after verifying the prior payload' `
        ($registryRollbackRecovery.Code -eq 0 -and $registryRollbackRecoveredState.MarkerHash -ceq $registryRollbackRecoveredState.OwnerHash -and
            $registryRollbackRecoveredState.JarHash -ceq $registryRollbackBefore.JarHash -and
            $registryRollbackRecoveredState.LauncherHash -ceq $registryRollbackBefore.LauncherHash) $registryRollbackRecovery.Text

    $crashLocal = Join-Path $localRoot ('standalone crash after marker ' + [guid]::NewGuid().ToString('N'))
    $crashBefore = Start-StandaloneBaseline $crashLocal $oldSource 'MarkerCrashKeepA;MarkerCrashKeepB'
    $markerCrash = Invoke-StandaloneCrash 'install' $newSource $crashLocal 'after-marker-publication'
    $markerCrashState = Get-StandaloneState $crashLocal
    Assert-InstallCase 'A process exit immediately after marker publication leaves a recoverable ownership mismatch' `
        ($markerCrash.Code -eq 73 -and $markerCrashState.MarkerHash -cne $crashBefore.MarkerHash -and
            $markerCrashState.OwnerHash -ceq $crashBefore.OwnerHash -and
            $markerCrashState.JarHash -ceq (Get-FileHash -LiteralPath (Join-Path $newSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant()) $markerCrash.Text
    $releaseJarHash = (Get-FileHash -LiteralPath (Join-Path $newSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
    $releaseLauncherHash = (Get-FileHash -LiteralPath (Join-Path $newSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $pathBeforeRecovery = $markerCrashState.Path
    $markerRecovery = Invoke-StandaloneDirect 'recover' $newSource $crashLocal $null $releaseJarHash $releaseLauncherHash
    $markerRecoveredState = Get-StandaloneState $crashLocal
    $markerRecoveredRecord = [IO.File]::ReadAllLines((Join-Path $crashLocal 'jnew\.jnew-install'))
    Assert-InstallCase 'Pinned recovery repairs interrupted marker publication without trusting PATH metadata' `
        ($markerRecovery.Code -eq 0 -and $markerRecoveredState.MarkerHash -ceq $markerRecoveredState.OwnerHash -and
            $markerRecoveredRecord[4] -ceq 'false' -and $markerRecoveredState.Path -ceq $pathBeforeRecovery -and
            $markerRecoveredState.JarHash -ceq $releaseJarHash -and $markerRecoveredState.LauncherHash -ceq $releaseLauncherHash) $markerRecovery.Text
    $upgradedAfterRecovery = Invoke-StandaloneDirect 'install' $newSource $crashLocal
    Assert-InstallCase 'Normal upgrade succeeds after explicit crash recovery' ($upgradedAfterRecovery.Code -eq 0) $upgradedAfterRecovery.Text

    $missingHashLocal = Join-Path $localRoot ('standalone recovery missing registry hash ' + [guid]::NewGuid().ToString('N'))
    $missingHashBefore = Start-StandaloneBaseline $missingHashLocal $oldSource 'MissingHashKeepA;MissingHashKeepB'
    Remove-TestOwnershipHash
    $missingHashRecovery = Invoke-StandaloneDirect 'recover' $oldSource $missingHashLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $missingHashAfter = Get-StandaloneState $missingHashLocal
    $missingHashRecord = [IO.File]::ReadAllLines((Join-Path $missingHashLocal 'jnew\.jnew-install'))
    Assert-InstallCase 'Pinned recovery repairs a missing registry hash only after validating both release payloads' `
        ($missingHashRecovery.Code -eq 0 -and $missingHashAfter.MarkerHash -ceq $missingHashAfter.OwnerHash -and
            $missingHashRecord[4] -ceq 'false' -and $missingHashAfter.Path -ceq $missingHashBefore.Path -and
            $missingHashAfter.JarHash -ceq $missingHashBefore.JarHash -and $missingHashAfter.LauncherHash -ceq $missingHashBefore.LauncherHash) $missingHashRecovery.Text

    foreach ($modifiedName in @('jnew.jar', 'jnew.bat')) {
        $modifiedLocal = Join-Path $localRoot ('standalone recovery modified ' + $modifiedName + ' ' + [guid]::NewGuid().ToString('N'))
        $modifiedBefore = Start-StandaloneBaseline $modifiedLocal $oldSource 'ModifiedRecoveryKeepA;ModifiedRecoveryKeepB'
        $modifiedPath = Join-Path $modifiedLocal ('jnew\' + $modifiedName)
        [IO.File]::WriteAllText($modifiedPath, 'modified recovery payload', [Text.Encoding]::ASCII)
        $modifiedHash = (Get-FileHash -LiteralPath $modifiedPath -Algorithm SHA256).Hash.ToLowerInvariant()
        $modifiedRecovery = Invoke-StandaloneDirect 'recover' $oldSource $modifiedLocal $null `
            (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
            (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
        $modifiedAfter = Get-StandaloneState $modifiedLocal
        Assert-InstallCase "Recovery refuses a modified $modifiedName without changing marker or registry" `
            ($modifiedRecovery.Code -ne 0 -and (Get-FileHash -LiteralPath $modifiedPath -Algorithm SHA256).Hash.ToLowerInvariant() -ceq $modifiedHash -and
                $modifiedAfter.MarkerHash -ceq $modifiedBefore.MarkerHash -and $modifiedAfter.OwnerHash -ceq $modifiedBefore.OwnerHash) $modifiedRecovery.Text
    }

    $metadataLocal = Join-Path $localRoot ('standalone recovery untrusted marker ' + [guid]::NewGuid().ToString('N'))
    $metadataBefore = Start-StandaloneBaseline $metadataLocal $oldSource 'MetadataKeepA;MetadataKeepB'
    $metadataMarkerPath = Join-Path $metadataLocal 'jnew\.jnew-install'
    $metadataLines = [IO.File]::ReadAllLines($metadataMarkerPath)
    $metadataLines[4] = 'untrusted'
    [IO.File]::WriteAllLines($metadataMarkerPath, $metadataLines, [Text.Encoding]::ASCII)
    $untrustedMetadataHash = (Get-FileHash -LiteralPath $metadataMarkerPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $metadataRecovery = Invoke-StandaloneDirect 'recover' $oldSource $metadataLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $metadataAfter = Get-StandaloneState $metadataLocal
    Assert-InstallCase 'Recovery refuses marker metadata that conflicts with pinned official payloads' `
        ($metadataRecovery.Code -ne 0 -and $metadataAfter.MarkerHash -ceq $untrustedMetadataHash -and
            $metadataAfter.OwnerHash -ceq $metadataBefore.OwnerHash) $metadataRecovery.Text

    $unexpectedRecoveryLocal = Join-Path $localRoot ('standalone recovery unexpected entry ' + [guid]::NewGuid().ToString('N'))
    $unexpectedRecoveryBefore = Start-StandaloneBaseline $unexpectedRecoveryLocal $oldSource 'UnexpectedRecoveryKeepA;UnexpectedRecoveryKeepB'
    $unexpectedRecoveryNote = Join-Path $unexpectedRecoveryLocal 'jnew\user-note.txt'
    [IO.File]::WriteAllText($unexpectedRecoveryNote, 'unrelated user data', [Text.Encoding]::ASCII)
    $unexpectedRecovery = Invoke-StandaloneDirect 'recover' $oldSource $unexpectedRecoveryLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $unexpectedRecoveryAfter = Get-StandaloneState $unexpectedRecoveryLocal
    Assert-InstallCase 'Recovery refuses unexpected installation entries without changing ownership' `
        ($unexpectedRecovery.Code -ne 0 -and [IO.File]::Exists($unexpectedRecoveryNote) -and
            $unexpectedRecoveryAfter.MarkerHash -ceq $unexpectedRecoveryBefore.MarkerHash -and
            $unexpectedRecoveryAfter.OwnerHash -ceq $unexpectedRecoveryBefore.OwnerHash) $unexpectedRecovery.Text

    $uninstallCrashLocal = Join-Path $localRoot ('standalone uninstall crash ' + [guid]::NewGuid().ToString('N'))
    $uninstallCrashBefore = Start-StandaloneBaseline $uninstallCrashLocal $oldSource 'UninstallCrashKeepA;UninstallCrashKeepB'
    $uninstallCrash = Invoke-StandaloneCrash 'uninstall' $oldSource $uninstallCrashLocal 'after-quarantine:.jnew-install'
    $uninstallInterruptedState = Get-StandaloneState $uninstallCrashLocal
    Assert-InstallCase 'A process exit during uninstall quarantine leaves verified recovery copies' `
        ($uninstallCrash.Code -eq 73 -and $null -eq $uninstallInterruptedState.MarkerHash -and
            $uninstallInterruptedState.OwnerHash -ceq $uninstallCrashBefore.OwnerHash) $uninstallCrash.Text
    $uninstallRecovery = Invoke-StandaloneDirect 'recover' $oldSource $uninstallCrashLocal $null `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant() `
        (Get-FileHash -LiteralPath (Join-Path $oldSource 'jnew.bat') -Algorithm SHA256).Hash.ToLowerInvariant()
    $uninstallRecoveredState = Get-StandaloneState $uninstallCrashLocal
    $uninstallRecoveredRecord = [IO.File]::ReadAllLines((Join-Path $uninstallCrashLocal 'jnew\.jnew-install'))
    Assert-InstallCase 'Explicit recovery restores an interrupted uninstall and uses PathAdded=false' `
        ($uninstallRecovery.Code -eq 0 -and $uninstallRecoveredState.MarkerHash -ceq $uninstallRecoveredState.OwnerHash -and
            $uninstallRecoveredRecord[4] -ceq 'false' -and $uninstallRecoveredState.Path -ceq $uninstallCrashBefore.Path) $uninstallRecovery.Text

    $pathFailureLocal = Join-Path $localRoot ('standalone uninstall PATH failure ' + [guid]::NewGuid().ToString('N'))
    $pathBefore = Start-StandaloneBaseline $pathFailureLocal $oldSource 'UninstallPathKeepA;UninstallPathKeepB'
    $pathHook = New-StandaloneFaultHook @('after-uninstall-path-write')
    $pathFailure = Invoke-StandaloneDirect 'uninstall' $oldSource $pathFailureLocal $pathHook
    Assert-RestoredStandaloneState $pathBefore $pathFailureLocal 'Uninstall failure after PATH update restores PATH, registry, and files'
    if ($pathFailure.Code -eq 0) { throw 'Injected PATH rollback failure was accepted.' }

    $deleteFailureLocal = Join-Path $localRoot ('standalone uninstall delete failure ' + [guid]::NewGuid().ToString('N'))
    $deleteBefore = Start-StandaloneBaseline $deleteFailureLocal $oldSource 'UninstallDeleteKeepA;UninstallDeleteKeepB'
    $deleteHook = New-StandaloneFaultHook @('after-delete-quarantine:jnew.jar')
    $deleteFailure = Invoke-StandaloneDirect 'uninstall' $oldSource $deleteFailureLocal $deleteHook
    Assert-RestoredStandaloneState $deleteBefore $deleteFailureLocal 'Uninstall deletion failure restores files after an earlier quarantine deletion'
    if ($deleteFailure.Code -eq 0) { throw 'Injected uninstall deletion failure was accepted.' }

    $modifiedLocal = Join-Path $localRoot ('standalone modified uninstall ' + [guid]::NewGuid().ToString('N'))
    $modifiedBefore = Start-StandaloneBaseline $modifiedLocal $oldSource 'ModifiedKeepA;ModifiedKeepB'
    $modifiedJar = Join-Path $modifiedLocal 'jnew\jnew.jar'
    [IO.File]::WriteAllText($modifiedJar, 'user modification', [Text.Encoding]::ASCII)
    [IO.File]::WriteAllText((Join-Path $modifiedLocal 'jnew\user-note.txt'), 'unrelated', [Text.Encoding]::ASCII)
    $modifiedFailure = Invoke-StandaloneDirect 'uninstall' $oldSource $modifiedLocal
    $modifiedAfter = Get-StandaloneState $modifiedLocal
    $modifiedPreserved = $modifiedFailure.Code -ne 0 -and [IO.File]::ReadAllText($modifiedJar) -ceq 'user modification' -and [IO.File]::Exists((Join-Path $modifiedLocal 'jnew\user-note.txt')) -and $modifiedAfter.Path -ceq $modifiedBefore.Path -and $modifiedAfter.OwnerHash -ceq $modifiedBefore.OwnerHash
    Assert-InstallCase 'Uninstall preserves modified owned and unrelated files without changing PATH or ownership' $modifiedPreserved $modifiedFailure.Text

    $unexpectedLocal = Join-Path $localRoot ('standalone unexpected uninstall ' + [guid]::NewGuid().ToString('N'))
    $unexpectedBefore = Start-StandaloneBaseline $unexpectedLocal $oldSource 'UnexpectedKeepA;UnexpectedKeepB'
    $unexpectedHook = New-StandaloneFaultHook @('after-quarantine:jnew.jar') 'after-quarantine:jnew.jar' 'unexpected canonical replacement'
    $unexpectedFailure = Invoke-StandaloneDirect 'uninstall' $oldSource $unexpectedLocal $unexpectedHook
    $unexpectedJar = Join-Path $unexpectedLocal 'jnew\jnew.jar'
    $unexpectedQuarantine = Get-ChildItem -LiteralPath (Join-Path $unexpectedLocal 'jnew') -Filter '.jnew-remove-quarantine-*-jar' -File | Select-Object -First 1
    $unexpectedPreserved = $null -ne $unexpectedQuarantine -and (Get-FileHash -LiteralPath $unexpectedQuarantine.FullName -Algorithm SHA256).Hash.ToLowerInvariant() -ceq $unexpectedBefore.JarHash
    Assert-InstallCase 'Uninstall preserves an unexpected destination and original quarantine copy' ($unexpectedFailure.Code -ne 0 -and [IO.File]::ReadAllText($unexpectedJar) -ceq 'unexpected canonical replacement' -and $unexpectedPreserved -and $unexpectedFailure.Text.Contains($unexpectedQuarantine.FullName)) $unexpectedFailure.Text

    $repeatLocal = Join-Path $localRoot ('standalone repeated uninstall ' + [guid]::NewGuid().ToString('N'))
    Start-StandaloneBaseline $repeatLocal $oldSource 'RepeatKeepA;RepeatKeepB' | Out-Null
    [IO.File]::WriteAllText((Join-Path $repeatLocal 'jnew\user-note.txt'), 'preserve on repeated uninstall', [Text.Encoding]::ASCII)
    $firstUninstall = Invoke-StandaloneDirect 'uninstall' $oldSource $repeatLocal
    $secondUninstall = Invoke-StandaloneDirect 'uninstall' $oldSource $repeatLocal
    Assert-InstallCase 'Repeated standalone uninstall is harmless and preserves unrelated files' ($firstUninstall.Code -eq 0 -and $secondUninstall.Code -eq 0 -and [IO.File]::Exists((Join-Path $repeatLocal 'jnew\user-note.txt'))) "$($firstUninstall.Text) $($secondUninstall.Text)"
}

try {
    $localRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew installer tests with spaces-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $localRoot | Out-Null
    $cleanupRegressionPath = Join-Path $root 'tests\WindowsArtifactCleanupRegression.ps1'
    $cleanupRegressionOutput = & (Get-Command pwsh.exe -ErrorAction Stop).Source -NoProfile -File $cleanupRegressionPath 2>&1
    $cleanupRegressionCode = $LASTEXITCODE
    Assert-InstallCase 'Windows artifact cleanup identity regressions' ($cleanupRegressionCode -eq 0) ($cleanupRegressionOutput -join "`n")
    $env:LOCALAPPDATA = $localRoot
    $installDir = Join-Path $localRoot 'jnew'
    Set-RegistryPath 'InitialIsolatedPathA;InitialIsolatedPathB' ([Microsoft.Win32.RegistryValueKind]::String)
    $isolatedOwnershipKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\jnew')
    try { $isolatedOwnershipKey.DeleteValue('InstallRecordSha256', $false) } finally { $isolatedOwnershipKey.Dispose() }

    $testClasses = Join-Path $localRoot 'regression classes'
    New-Item -ItemType Directory -Path $testClasses | Out-Null
    $productionSources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Filter '*.java' -File | ForEach-Object FullName)
    $productionCompile = Invoke-NativeTool 'javac' (@('--release', '17', '-d', $testClasses) + $productionSources)
    if ($productionCompile.ExitCode -ne 0) { throw "Could not compile production sources for installation regression checks: $($productionCompile.Output -join '`n')" }
    $testCompile = Invoke-NativeTool 'javac' @('--release', '17', '-cp', "$testClasses;$jarPath", '-d', $testClasses, (Join-Path $root 'tests\InstallationCommandRegressionChecks.java'))
    if ($testCompile.ExitCode -ne 0) { throw "Could not compile installation regression checks: $($testCompile.Output -join '`n')" }
    $regression = Invoke-NativeTool $javaPath @('-cp', "$testClasses;$jarPath", 'InstallationCommandRegressionChecks', $root, $installDir, $jarPath)
    Assert-InstallCase 'Registry PATH types, Unicode, empty/missing/long values, normalization, concurrency, process bounds, and installer regressions' ($regression.ExitCode -eq 0) ($regression.Output -join "`n")

    Set-RegistryPath '  KeepEntryA;KeepEntryB  ' ([Microsoft.Win32.RegistryValueKind]::String)
    $savedProcessPath = $env:PATH
    try {
        $env:PATH = (Split-Path -Parent $javaPath) + ';' + $env:SystemRoot + '\System32'
        $r = Invoke-WithInput $root @('install') "y`n"
        $processPathOmittedInstallDir = -not (($env:PATH -split ';') -contains $installDir)
    } finally { $env:PATH = $savedProcessPath }
    $registry = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    try { $actualPath = [string]$registry.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames); $actualKind = $registry.GetValueKind('Path') } finally { $registry.Dispose() }
    Assert-InstallCase 'Java install succeeds with stale process PATH, preserves registry PATH text and reports the running runtime' ($r.Code -eq 0 -and (Test-Path (Join-Path $installDir 'jnew.jar')) -and (Test-Path (Join-Path $installDir 'jnew.bat')) -and $actualPath -ceq "  KeepEntryA;KeepEntryB  ;$installDir" -and $actualKind -eq [Microsoft.Win32.RegistryValueKind]::String -and $processPathOmittedInstallDir -and $r.Text.Contains("which meets jnew's Java 17+ requirement") -and -not $r.Text.Contains('Could not install')) "$($r.Text) | path=[$actualPath] expected=[  KeepEntryA;KeepEntryB  ;$installDir] kind=$actualKind"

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
    if (-not $olderText.Contains('"1.1.1"')) { throw 'Could not prepare the older-version lifecycle fixture.' }
    [IO.File]::WriteAllText($olderParser, $olderText.Replace('"1.1.1"', '"1.0.0"'), [Text.UTF8Encoding]::new($false))
    $olderJavaSources = @(Get-ChildItem -LiteralPath $olderSource -Filter '*.java' -Recurse | ForEach-Object { $_.FullName })
    $olderCompile = Invoke-NativeTool 'javac' (@('--release', '17', '-d', $olderClasses) + $olderJavaSources)
    if ($olderCompile.ExitCode -ne 0) { throw "Could not compile the older-version lifecycle fixture: $($olderCompile.Output -join '`n')" }
    $launcherCompile = Invoke-NativeTool 'javac' @('--release', '8', '-d', $olderClasses, (Join-Path $root 'launcher-src\RuntimeCheck.java'))
    if ($launcherCompile.ExitCode -ne 0) { throw "Could not compile the Java 8 bootstrap for the older-version lifecycle fixture: $($launcherCompile.Output -join '`n')" }
    $olderJar = Join-Path $olderPayload 'jnew.jar'
    $package = Invoke-NativeTool 'jar' @('--create', '--file', $olderJar, '--manifest', (Join-Path $root 'MANIFEST.MF'), '-C', $olderClasses, '.')
    if ($package.ExitCode -ne 0) { throw "Could not package the older-version lifecycle fixture: $($package.Output -join '`n')" }
    Copy-Item -LiteralPath (Join-Path $root 'jnew.bat') -Destination (Join-Path $olderPayload 'jnew.bat')
    $olderVersion = Invoke-NativeTool $javaPath @('-jar', $olderJar, '--version')
    $olderVersionText = $olderVersion.Output -join "`n"
    Assert-InstallCase 'Older lifecycle fixture reports its older application version' ($olderVersion.ExitCode -eq 0 -and $olderVersionText -match '(?m)^jnew 1\.0\.0$') $olderVersionText

    $upgradeLocal = Join-Path $localRoot 'upgrade lifecycle local'
    $upgradeInstall = Join-Path $upgradeLocal 'jnew'
    Set-RegistryPath 'UpgradeKeepA;UpgradeKeepB' ([Microsoft.Win32.RegistryValueKind]::String)
    $r = Invoke-ArtifactWithInput $olderJar $olderPayload $upgradeLocal @('install') "y`n"
    Set-Content -LiteralPath (Join-Path $upgradeInstall 'user-note.txt') 'preserve through upgrade'
    $rUpgrade = Invoke-ArtifactWithInput $jarPath $root $upgradeLocal @('install')
    $upgradeVersion = Invoke-NativeTool $javaPath @('-jar', (Join-Path $upgradeInstall 'jnew.jar'), '--version')
    $upgradeVersionText = $upgradeVersion.Output -join "`n"
    Assert-InstallCase 'Newer release upgrades an older owned install and preserves unrelated files' ($r.Code -eq 0 -and $rUpgrade.Code -eq 0 -and $upgradeVersion.ExitCode -eq 0 -and $upgradeVersionText -match '(?m)^jnew 1\.1\.1$' -and (Get-Content -LiteralPath (Join-Path $upgradeInstall 'user-note.txt') -Raw).Trim() -eq 'preserve through upgrade' -and (Get-RegistryPathText).Contains($upgradeInstall)) "$($r.Text) $($rUpgrade.Text) $upgradeVersionText"
    $upgradeRecordPath = Join-Path $upgradeInstall '.jnew-install'
    $upgradeRecordLines = [IO.File]::ReadAllLines($upgradeRecordPath)
    $upgradeJarHash = (Get-FileHash -LiteralPath (Join-Path $upgradeInstall 'jnew.jar') -Algorithm SHA256).Hash.ToLowerInvariant()
    $upgradeMarkerHash = (Get-FileHash -LiteralPath $upgradeRecordPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $ownershipKey = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $false)
    try { $upgradeRegistryHash = [string]$ownershipKey.GetValue('InstallRecordSha256', '') } finally { $ownershipKey.Dispose() }
    Assert-InstallCase 'Successful Windows JAR replacement keeps marker and registry ownership hashes consistent' ($upgradeRecordLines[2] -ceq $upgradeJarHash -and $upgradeRegistryHash -ceq $upgradeMarkerHash) "recordJar=$($upgradeRecordLines[2]) actualJar=$upgradeJarHash registry=$upgradeRegistryHash marker=$upgradeMarkerHash"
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
    Invoke-StandaloneTransactionFailureChecks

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
    $incompleteRun = Invoke-NativeTool $javaPath @('-jar', (Join-Path $incompleteSource 'jnew.jar'), 'install') ''
    Assert-InstallCase 'Missing installation payload fails before changing PATH or creating target' ($incompleteRun.ExitCode -ne 0 -and -not (Test-Path $env:LOCALAPPDATA)) ($incompleteRun.Output -join "`n")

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
