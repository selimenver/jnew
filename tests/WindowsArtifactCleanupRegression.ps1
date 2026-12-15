$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $root 'windows-installer.ps1')

$identityType = 'Jnew.NativeFileIdentity' -as [type]
$fileInformationType = if ($null -eq $identityType) { $null } else {
    $identityType.GetNestedType('ByHandleFileInformation', [Reflection.BindingFlags]::NonPublic)
}
$fileTimeFields = @('CreationTime', 'LastAccessTime', 'LastWriteTime')
$fileTimesAreExplicit = $null -ne $fileInformationType
foreach ($fieldName in $fileTimeFields) {
    $field = if ($null -eq $fileInformationType) { $null } else {
        $fileInformationType.GetField($fieldName, [Reflection.BindingFlags]::Instance -bor [Reflection.BindingFlags]::Public)
    }
    if ($null -eq $field -or $field.FieldType -ne [System.Runtime.InteropServices.ComTypes.FILETIME]) {
        $fileTimesAreExplicit = $false
    }
}

$testRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew artifact cleanup-' + [guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($testRoot) | Out-Null
$passed = 0

function Assert-CleanupCase([string]$Name, [bool]$Condition, [string]$Details = '') {
    if (-not $Condition) { throw "FAIL: $Name $Details" }
    $script:passed++
    Write-Output "PASS: $Name"
}

function Get-SharingViolationCode([Exception]$Exception) {
    $current = $Exception
    while ($null -ne $current) {
        if ($current -is [IO.IOException] -and (($current.HResult -band 0xFFFF) -eq 32)) {
            return 32
        }
        $current = $current.InnerException
    }
    return $null
}

try {
    Assert-CleanupCase 'Embedded installer C# compiles with explicit Windows API FILETIME fields' $fileTimesAreExplicit

    $expectedShareFailure = [IO.IOException]::new('sharing violation', -2147024864)
    $wrappedShareFailure = [InvalidOperationException]::new('wrapped sharing violation', $expectedShareFailure)
    $unrelatedFailure = [IO.IOException]::new('unrelated I/O failure', -2147024891)
    Assert-CleanupCase 'Sharing violation is recognized through an exception wrapper' `
        ((Get-SharingViolationCode $wrappedShareFailure) -eq 32)
    Assert-CleanupCase 'Unrelated I/O failure is not accepted as a sharing violation' `
        ($null -eq (Get-SharingViolationCode $unrelatedFailure))

    $preexistingPath = Join-Path $testRoot '.jnew-preexisting-artifact'
    [IO.File]::WriteAllText($preexistingPath, 'owned transaction content', [Text.Encoding]::ASCII)
    $preexistingHash = Get-Sha256 $preexistingPath
    $preexistingTransaction = New-InstallerTransaction $testRoot
    $preexistingRejected = $false
    try {
        Register-TransactionArtifact $preexistingTransaction $preexistingPath $preexistingHash -PendingCreation
    } catch {
        $preexistingRejected = $true
    }
    $preexistingRetained = @(Cleanup-TransactionArtifacts $preexistingTransaction)
    Assert-CleanupCase 'Pre-existing transaction path is not adopted or deleted' `
        ($preexistingRejected -and [IO.File]::Exists($preexistingPath) -and
            [IO.File]::ReadAllText($preexistingPath) -ceq 'owned transaction content' -and
            $preexistingRetained -contains $preexistingPath)

    $sameContentPath = Join-Path $testRoot '.jnew-same-content-artifact'
    $sameContentReplacement = Join-Path $testRoot '.jnew-same-content-replacement'
    $sameContentOldName = Join-Path $testRoot '.jnew-same-content-old-name'
    [IO.File]::WriteAllText($sameContentPath, 'owned transaction content', [Text.Encoding]::ASCII)
    $sameContentHash = Get-Sha256 $sameContentPath
    $sameContentTransaction = New-InstallerTransaction $testRoot
    Register-TransactionArtifact $sameContentTransaction $sameContentPath $sameContentHash
    [IO.File]::WriteAllText($sameContentReplacement, 'owned transaction content', [Text.Encoding]::ASCII)
    [IO.File]::Replace($sameContentReplacement, $sameContentPath, $sameContentOldName)
    $sameContentRemoved = Remove-VerifiedArtifact $sameContentTransaction $sameContentPath $sameContentHash
    $sameContentRetained = @(Cleanup-TransactionArtifacts $sameContentTransaction)
    Assert-CleanupCase 'Same-content replacement is preserved by file identity check' `
        (-not $sameContentRemoved -and [IO.File]::Exists($sameContentPath) -and $sameContentRetained -contains $sameContentPath)

    $changedContentPath = Join-Path $testRoot '.jnew-changed-content-artifact'
    $changedContentReplacement = Join-Path $testRoot '.jnew-changed-content-replacement'
    $changedContentOldName = Join-Path $testRoot '.jnew-changed-content-old-name'
    [IO.File]::WriteAllText($changedContentPath, 'owned transaction content', [Text.Encoding]::ASCII)
    $changedContentHash = Get-Sha256 $changedContentPath
    $changedContentTransaction = New-InstallerTransaction $testRoot
    Register-TransactionArtifact $changedContentTransaction $changedContentPath $changedContentHash
    [IO.File]::WriteAllText($changedContentReplacement, 'unexpected replacement content', [Text.Encoding]::ASCII)
    [IO.File]::Replace($changedContentReplacement, $changedContentPath, $changedContentOldName)
    $changedContentRemoved = Remove-VerifiedArtifact $changedContentTransaction $changedContentPath $changedContentHash
    $changedContentRetained = @(Cleanup-TransactionArtifacts $changedContentTransaction)
    Assert-CleanupCase 'Changed-content replacement is preserved and reported' `
        (-not $changedContentRemoved -and [IO.File]::Exists($changedContentPath) -and
            [IO.File]::ReadAllText($changedContentPath) -ceq 'unexpected replacement content' -and
            $changedContentRetained -contains $changedContentPath)

    $racePath = Join-Path $testRoot '.jnew-race-artifact'
    $raceReplacement = Join-Path $testRoot '.jnew-race-replacement'
    $raceBackup = Join-Path $testRoot '.jnew-race-backup'
    [IO.File]::WriteAllText($racePath, 'owned transaction content', [Text.Encoding]::ASCII)
    $raceHash = Get-Sha256 $racePath
    $raceTransaction = New-InstallerTransaction $testRoot
    Register-TransactionArtifact $raceTransaction $racePath $raceHash
    [IO.File]::WriteAllText($raceReplacement, 'unexpected replacement content', [Text.Encoding]::ASCII)
    $hookState = @{ Blocked = $false; Error = $null }
    $script:ArtifactCleanupRaceHookState = @{
        State = $hookState
        Path = $racePath
        Replacement = $raceReplacement
        Backup = $raceBackup
    }
    $script:InstallerFaultHook = {
        param($Name, $Context)
        $race = $script:ArtifactCleanupRaceHookState
        if ($Name -ceq 'before-verified-artifact-delete' -and $Context.Path -ceq $race.Path) {
            $race.State.Reached = $true
            try {
                [IO.File]::Replace($race.Replacement, $Context.Path, $race.Backup)
            } catch {
                $sharingViolationCode = Get-SharingViolationCode $_.Exception
                $race.State.Error = $_.Exception.Message
                if ($null -eq $sharingViolationCode) {
                    throw "File.Replace failed for an unexpected reason: $($_.Exception.Message)"
                }
                $race.State.SharingViolationCode = $sharingViolationCode
                $race.State.Blocked = $true
            }
        }
    }
    try {
        $raceRemoved = Remove-VerifiedArtifact $raceTransaction $racePath $raceHash
    } finally {
        $script:InstallerFaultHook = $null
        $script:ArtifactCleanupRaceHookState = $null
    }
    Assert-CleanupCase 'Handle-based delete prevents path replacement after verification' `
        ($hookState.Blocked -and $hookState.SharingViolationCode -eq 32 -and $raceRemoved -and -not [IO.File]::Exists($racePath) -and
            [IO.File]::Exists($raceReplacement)) "reached=$($hookState.Reached) blocked=$($hookState.Blocked) removed=$raceRemoved targetExists=$([IO.File]::Exists($racePath)) replacementExists=$([IO.File]::Exists($raceReplacement)) error=$($hookState.Error) cleanup=$($raceTransaction.ArtifactErrors[$racePath])"

    Write-Output "RESULT: $passed Windows artifact cleanup checks passed"
} finally {
    $script:InstallerFaultHook = $null
    $script:ArtifactCleanupRaceHookState = $null
    if ([IO.Directory]::Exists($testRoot)) {
        $attributes = [IO.File]::GetAttributes($testRoot)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing to remove a reparse-point test directory: $testRoot"
        }
        [IO.Directory]::Delete($testRoot, $true)
    }
}
