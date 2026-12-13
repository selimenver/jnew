$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $root 'windows-installer.ps1')

$testRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew artifact cleanup-' + [guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($testRoot) | Out-Null
$passed = 0

function Assert-CleanupCase([string]$Name, [bool]$Condition, [string]$Details = '') {
    if (-not $Condition) { throw "FAIL: $Name $Details" }
    $script:passed++
    Write-Output "PASS: $Name"
}

try {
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
    $script:InstallerFaultHook = {
        param($Name, $Context)
        if ($Name -ceq 'before-verified-artifact-delete' -and $Context.Path -ceq $racePath) {
            $hookState.Reached = $true
            try {
                [IO.File]::Replace($raceReplacement, $Context.Path, $raceBackup)
            } catch {
                $hookState.Blocked = $true
                $hookState.Error = $_.Exception.Message
            }
        }
    }.GetNewClosure()
    try {
        $raceRemoved = Remove-VerifiedArtifact $raceTransaction $racePath $raceHash
    } finally {
        $script:InstallerFaultHook = $null
    }
    Assert-CleanupCase 'Handle-based delete prevents path replacement after verification' `
        ($hookState.Blocked -and $raceRemoved -and -not [IO.File]::Exists($racePath) -and
            [IO.File]::Exists($raceReplacement)) "reached=$($hookState.Reached) blocked=$($hookState.Blocked) removed=$raceRemoved targetExists=$([IO.File]::Exists($racePath)) replacementExists=$([IO.File]::Exists($raceReplacement)) error=$($hookState.Error) cleanup=$($raceTransaction.ArtifactErrors[$racePath])"

    Write-Output "RESULT: $passed Windows artifact cleanup checks passed"
} finally {
    $script:InstallerFaultHook = $null
    if ([IO.Directory]::Exists($testRoot)) {
        $attributes = [IO.File]::GetAttributes($testRoot)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing to remove a reparse-point test directory: $testRoot"
        }
        [IO.Directory]::Delete($testRoot, $true)
    }
}
