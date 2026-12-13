param([Parameter(Mandatory = $true)][ValidateSet('install', 'uninstall')][string]$Action)
$ErrorActionPreference = 'Stop'

$installDir = $null
$markerPath = $null
$launcherName = 'jnew.bat'
$markerName = '.jnew-install'
$pathAddedDuringAttempt = $false
$pathWrittenValue = $null
$pathWrittenKind = $null
$pathOriginalExists = $false

function Get-Sha256([string]$Path) {
    $algorithm = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.File]::OpenRead($Path)
    try { return ([BitConverter]::ToString($algorithm.ComputeHash($stream)).Replace('-', '').ToLowerInvariant()) }
    finally { $stream.Dispose(); $algorithm.Dispose() }
}

function Assert-RegularFile([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { throw "Required file is missing: $Path" }
    $item = Get-Item -LiteralPath $Path -Force
    if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing to use a reparse point: $Path" }
    if ($item.Length -gt 134217728) { throw "Refusing an installation file larger than 128 MiB: $Path" }
}

function Read-Record {
    if (-not (Test-Path -LiteralPath $markerPath -PathType Leaf)) { return $null }
    Assert-RegularFile $markerPath
    if ((Get-Item -LiteralPath $markerPath).Length -gt 4096) { throw 'The jnew ownership record is too large.' }
    $lines = [IO.File]::ReadAllLines($markerPath)
    if ($lines.Length -lt 5 -or $lines[0] -cne 'JNEW_INSTALL_V1' -or $lines[2] -notmatch '^[0-9a-f]{64}$' -or $lines[3] -notmatch '^[0-9a-f]{64}$' -or $lines[4] -notin @('true','false')) { throw 'The jnew ownership record is invalid.' }
    return @{ Launcher = $lines[1]; JarHash = $lines[2]; LauncherHash = $lines[3]; PathAdded = ($lines[4] -ceq 'true') }
}

function Replace-File([string]$Source, [string]$Destination) {
    $backup = Join-Path $installDir ('.jnew-replace-' + [guid]::NewGuid().ToString('N'))
    [IO.File]::Replace($Source, $Destination, $backup)
    [IO.File]::Delete($backup)
}

function Normalize-PathEntry([string]$Value) {
    $value = [Environment]::ExpandEnvironmentVariables($Value.Trim().Trim('"')).Replace('/', '\')
    try { $value = [IO.Path]::GetFullPath($value) } catch { }
    return $value.TrimEnd('\').ToLowerInvariant()
}

function Get-UserPath {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    if ($null -eq $key) { return @{ Data = ''; Kind = [Microsoft.Win32.RegistryValueKind]::ExpandString; Exists = $false } }
    try {
        $exists = $key.GetValueNames() -contains 'Path'
        if (-not $exists) { return @{ Data = ''; Kind = [Microsoft.Win32.RegistryValueKind]::ExpandString; Exists = $false } }
        return @{ Data = [string]$key.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames); Kind = $key.GetValueKind('Path'); Exists = $true }
    } finally { $key.Dispose() }
}

function Set-UserPath([string]$Data, $Kind, [bool]$Exists) {
    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
    try {
        if ($Exists) { $key.SetValue('Path', $Data, $Kind) }
        else { $key.DeleteValue('Path', $false) }
    } finally { $key.Dispose() }
}

function Get-OwnershipHash {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $false)
    if ($null -eq $key) { return $null }
    try {
        if ($key.GetValueNames() -notcontains 'InstallRecordSha256') { return $null }
        return [string]$key.GetValue('InstallRecordSha256', '')
    } finally { $key.Dispose() }
}

function Set-OwnershipHash([string]$Hash) {
    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Software\jnew')
    try { $key.SetValue('InstallRecordSha256', $Hash, [Microsoft.Win32.RegistryValueKind]::String) }
    finally { $key.Dispose() }
}

function Remove-OwnershipHash([string]$Expected) {
    if ((Get-OwnershipHash) -cne $Expected) { throw 'The current-user installation record changed; refusing to remove it.' }
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\jnew', $true)
    if ($null -eq $key) { throw 'Could not open the current-user installation record.' }
    try { $key.DeleteValue('InstallRecordSha256', $false) } finally { $key.Dispose() }
}

function Write-Record([string]$JarHash, [string]$LauncherHash, [bool]$PathAdded) {
    $recordTemp = Join-Path $installDir ('.jnew-record-' + [guid]::NewGuid().ToString('N'))
    try {
        [IO.File]::WriteAllLines($recordTemp, @('JNEW_INSTALL_V1', $launcherName, $JarHash, $LauncherHash, $PathAdded.ToString().ToLowerInvariant()), [Text.Encoding]::ASCII)
        if (Test-Path -LiteralPath $markerPath) { Replace-File $recordTemp $markerPath }
        else { [IO.File]::Move($recordTemp, $markerPath) }
    } finally { if (Test-Path -LiteralPath $recordTemp) { [IO.File]::Delete($recordTemp) } }
}

try {
    if ([string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) { throw 'LOCALAPPDATA is not set for this user.' }
    $localRoot = [IO.Path]::GetFullPath($env:LOCALAPPDATA)
    $installDir = Join-Path $localRoot 'jnew'
    $markerPath = Join-Path $installDir '.jnew-install'
    if (Test-Path -LiteralPath $localRoot) {
        if (([IO.File]::GetAttributes($localRoot) -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing a reparse-point installation parent: $localRoot" }
    }

    if ($Action -eq 'install') {
        $sourceDir = [IO.Path]::GetFullPath($PSScriptRoot)
        $sourceJar = Join-Path $sourceDir 'jnew.jar'
        $sourceLauncher = Join-Path $sourceDir $launcherName
        Assert-RegularFile $sourceJar
        Assert-RegularFile $sourceLauncher
        if (-not (Test-Path -LiteralPath $installDir)) { [IO.Directory]::CreateDirectory($installDir) | Out-Null }
        if (([IO.File]::GetAttributes($installDir) -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing a reparse-point installation directory: $installDir" }
        $record = Read-Record
        if ($null -ne $record -and (Get-OwnershipHash) -cne (Get-Sha256 $markerPath)) { throw 'The ownership record is modified or unverified; refusing to replace installed files.' }
        foreach ($file in @(@{ Path = (Join-Path $installDir 'jnew.jar'); Hash = $(if ($record) { $record.JarHash } else { $null }) }, @{ Path = (Join-Path $installDir $launcherName); Hash = $(if ($record) { $record.LauncherHash } else { $null }) })) {
            if (Test-Path -LiteralPath $file.Path) {
                Assert-RegularFile $file.Path
                if ($null -eq $file.Hash) { throw "Refusing to overwrite an unowned file: $($file.Path)" }
                if ((Get-Sha256 $file.Path) -cne $file.Hash) { throw "Refusing to replace a modified jnew file: $($file.Path)" }
            }
        }

        $stage = Join-Path $installDir ('.jnew-stage-' + [guid]::NewGuid().ToString('N'))
        [IO.Directory]::CreateDirectory($stage) | Out-Null
        try {
            $stagedJar = Join-Path $stage 'jnew.jar'
            $stagedLauncher = Join-Path $stage $launcherName
            [IO.File]::Copy($sourceJar, $stagedJar)
            [IO.File]::Copy($sourceLauncher, $stagedLauncher)
            if ((Get-Sha256 $stagedJar) -cne (Get-Sha256 $sourceJar) -or (Get-Sha256 $stagedLauncher) -cne (Get-Sha256 $sourceLauncher)) { throw 'Copied files failed verification.' }
            foreach ($item in @(@{ Temp = $stagedJar; Dest = (Join-Path $installDir 'jnew.jar') }, @{ Temp = $stagedLauncher; Dest = (Join-Path $installDir $launcherName) })) {
                if (Test-Path -LiteralPath $item.Dest) { Replace-File $item.Temp $item.Dest }
                else { [IO.File]::Move($item.Temp, $item.Dest) }
            }
            $jarHash = Get-Sha256 (Join-Path $installDir 'jnew.jar')
            $launcherHash = Get-Sha256 (Join-Path $installDir $launcherName)
        } finally {
            if (Test-Path -LiteralPath $stage) {
                $stageAttributes = [IO.File]::GetAttributes($stage)
                if (($stageAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing to remove reparse-point staging path: $stage" }
                foreach ($stagedFile in @((Join-Path $stage 'jnew.jar'), (Join-Path $stage $launcherName))) {
                    if (Test-Path -LiteralPath $stagedFile) {
                        $fileAttributes = [IO.File]::GetAttributes($stagedFile)
                        if (($fileAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing to remove reparse-point staging file: $stagedFile" }
                        [IO.File]::Delete($stagedFile)
                    }
                }
                [IO.Directory]::Delete($stage, $false)
            }
        }

        $path = Get-UserPath
        $already = $false
        foreach ($entry in $path.Data.Split(';')) { if (-not [string]::IsNullOrWhiteSpace($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $installDir)) { $already = $true } }
        $pathAdded = [bool]($already -and $record -and $record.PathAdded)
        if (-not $already) {
            $answer = Read-Host "Add $installDir to your current user's PATH? (y/N)"
            if ($answer -match '^(y|yes)$') {
                $currentBeforeWrite = Get-UserPath
                $addedMeanwhile = $false
                foreach ($entry in $currentBeforeWrite.Data.Split(';')) {
                    if (-not [string]::IsNullOrWhiteSpace($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $installDir)) { $addedMeanwhile = $true }
                }
                if ($addedMeanwhile) {
                    $already = $true
                    Write-Host 'The target was added to PATH during installation; preserving the concurrent entry.'
                } else {
                    $updated = if ([string]::IsNullOrEmpty($currentBeforeWrite.Data)) { $installDir } else { $currentBeforeWrite.Data + ';' + $installDir }
                    Set-UserPath $updated $currentBeforeWrite.Kind $true
                    $pathAdded = $true
                    $pathAddedDuringAttempt = $true
                    $pathWrittenValue = $updated
                    $pathWrittenKind = $currentBeforeWrite.Kind
                    $pathOriginalExists = $currentBeforeWrite.Exists
                }
            } else {
                Write-Host 'PATH was not changed. Add the installation directory to your user PATH manually to run jnew by name.'
            }
        }
        if ($pathAddedDuringAttempt) {
            $currentPath = Get-UserPath
            if ($currentPath.Data -cne $pathWrittenValue -or $currentPath.Kind -ne $pathWrittenKind) {
                $pathAdded = $false
                Write-Record $jarHash $launcherHash $false
                Write-Host 'PATH changed during installation; its current value was preserved. Remove the entry manually if needed.'
            }
        }
        Write-Record $jarHash $launcherHash $pathAdded
        Set-OwnershipHash (Get-Sha256 $markerPath)
        Write-Host "jnew installed to $installDir. Java 17 or newer is required to run it."
        if ($pathAdded -or $already) { Write-Host 'Open a new terminal before running jnew.' }
    } else {
        if (-not (Test-Path -LiteralPath $installDir)) { Write-Host 'jnew is not installed.'; exit 0 }
        $record = Read-Record
        if ($null -eq $record -or $record.Launcher -cne $launcherName) { throw 'No valid jnew ownership record exists; refusing to delete files.' }
        $markerHash = Get-Sha256 $markerPath
        if ((Get-OwnershipHash) -cne $markerHash) { throw 'The ownership record is modified or unverified; refusing to delete files.' }
        $sourceJar = Join-Path $PSScriptRoot 'jnew.jar'
        $sourceLauncher = Join-Path $PSScriptRoot $launcherName
        Assert-RegularFile $sourceJar
        Assert-RegularFile $sourceLauncher
        if ($record.JarHash -cne (Get-Sha256 $sourceJar) -or $record.LauncherHash -cne (Get-Sha256 $sourceLauncher)) { throw 'The ownership hashes do not match this jnew release; refusing to delete files.' }
        $answer = Read-Host "Remove jnew-owned files from $installDir and its jnew-added PATH entry? (y/N)"
        if ($answer -notmatch '^(y|yes)$') { Write-Host 'Uninstallation cancelled.'; exit 1 }
        $jarPath = Join-Path $installDir 'jnew.jar'
        $launcherPath = Join-Path $installDir $launcherName
        foreach ($item in @(@{ Path = $jarPath; Hash = $record.JarHash }, @{ Path = $launcherPath; Hash = $record.LauncherHash })) {
            if (Test-Path -LiteralPath $item.Path) {
                Assert-RegularFile $item.Path
                if ((Get-Sha256 $item.Path) -cne $item.Hash) { throw "Preserved modified file: $($item.Path)" }
            }
        }
        if ($record.PathAdded) {
            $path = Get-UserPath
            $kept = @()
            $removed = $false
            foreach ($entry in $path.Data.Split(';')) {
                if (-not $removed -and -not [string]::IsNullOrEmpty($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $installDir)) { $removed = $true }
                else { $kept += $entry }
            }
            if ($kept.Count -ne $path.Data.Split(';').Count) {
                try { Set-UserPath ($kept -join ';') $path.Kind $path.Exists }
                catch { throw "Could not update user PATH; files were not deleted. Remove $installDir from the current user's PATH manually. $($_.Exception.Message)" }
            }
        }
        foreach ($ownedPath in @($jarPath, $launcherPath, $markerPath)) { if (Test-Path -LiteralPath $ownedPath) { [IO.File]::Delete($ownedPath) } }
        try { [IO.Directory]::Delete($installDir) } catch [IO.IOException] { }
        Remove-OwnershipHash $markerHash
        Write-Host 'jnew-owned files were removed. Any remaining unrelated files were preserved.'
        if (-not $record.PathAdded) { Write-Host 'No PATH entry was recorded as jnew-added; any user-managed entry was left unchanged. Remove it manually if desired.' }
    }
} catch {
    if ($pathAddedDuringAttempt) {
        try {
            $currentPath = Get-UserPath
            if ($currentPath.Data -ceq $pathWrittenValue -and $currentPath.Kind -eq $pathWrittenKind) {
                $kept = @()
                $removed = $false
                foreach ($entry in $currentPath.Data.Split(';')) {
                    if (-not $removed -and -not [string]::IsNullOrEmpty($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $installDir)) { $removed = $true }
                    else { $kept += $entry }
                }
                if ($removed) { Set-UserPath ($kept -join ';') $currentPath.Kind $pathOriginalExists }
            } else {
                [Console]::Error.WriteLine("PATH changed during the failed install; preserved it. Remove $installDir manually if needed.")
            }
        } catch {
            [Console]::Error.WriteLine("Could not roll back the user PATH. Remove $installDir manually if needed.")
        }
    }
    [Console]::Error.WriteLine("jnew installer: $($_.Exception.Message)")
    exit 1
}
