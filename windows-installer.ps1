param(
    [ValidateSet('install', 'uninstall', 'recover')][string]$Action,
    [string]$ExpectedJarSha256,
    [string]$ExpectedLauncherSha256
)
$ErrorActionPreference = 'Stop'

$script:InstallerSourceRoot = $PSScriptRoot
$script:InstallerFaultHook = $null
$script:InstallerMarkerName = '.jnew-install'
$script:InstallerLauncherName = 'jnew.bat'

if ($null -eq ('Jnew.NativeFileIdentity' -as [type])) {
    Add-Type -TypeDefinition @'
using Microsoft.Win32.SafeHandles;
using System;
using System.ComponentModel;
using System.IO;
using System.Runtime.InteropServices;

namespace Jnew {
    public sealed class NativeFileSnapshot {
        public string Identity { get; set; }
        public long Length { get; set; }
        public uint Attributes { get; set; }
        public uint LinkCount { get; set; }
    }

    public static class NativeFileIdentity {
        private const uint GenericRead = 0x80000000;
        private const uint DeleteAccess = 0x00010000;
        private const uint ShareRead = 0x00000001;
        private const uint OpenExisting = 3;
        private const uint OpenReparsePoint = 0x00200000;
        private const int FileDispositionInfo = 4;

        [StructLayout(LayoutKind.Sequential)]
        private struct ByHandleFileInformation {
            public uint FileAttributes;
            public System.Runtime.InteropServices.ComTypes.FILETIME CreationTime;
            public System.Runtime.InteropServices.ComTypes.FILETIME LastAccessTime;
            public System.Runtime.InteropServices.ComTypes.FILETIME LastWriteTime;
            public uint VolumeSerialNumber;
            public uint FileSizeHigh;
            public uint FileSizeLow;
            public uint NumberOfLinks;
            public uint FileIndexHigh;
            public uint FileIndexLow;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct FileDispositionInformation {
            [MarshalAs(UnmanagedType.Bool)]
            public bool DeleteFile;
        }

        [DllImport("kernel32.dll", EntryPoint = "CreateFileW", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern SafeFileHandle CreateFile(
            string fileName, uint desiredAccess, uint shareMode, IntPtr securityAttributes,
            uint creationDisposition, uint flagsAndAttributes, IntPtr templateFile);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandle(
            SafeFileHandle handle, out ByHandleFileInformation information);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetFileInformationByHandle(
            SafeFileHandle handle, int informationClass, ref FileDispositionInformation information, uint bufferSize);

        public static SafeFileHandle OpenForRead(string path) {
            return Open(path, GenericRead);
        }

        public static SafeFileHandle OpenForDelete(string path) {
            return Open(path, GenericRead | DeleteAccess);
        }

        private static SafeFileHandle Open(string path, uint access) {
            SafeFileHandle handle = CreateFile(path, access, ShareRead, IntPtr.Zero, OpenExisting,
                OpenReparsePoint, IntPtr.Zero);
            if (handle.IsInvalid) {
                int error = Marshal.GetLastWin32Error();
                handle.Dispose();
                throw new Win32Exception(error, "Could not open transaction artifact without following reparse points.");
            }
            return handle;
        }

        public static NativeFileSnapshot GetSnapshot(SafeFileHandle handle) {
            ByHandleFileInformation information;
            if (!GetFileInformationByHandle(handle, out information)) {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Could not read transaction artifact identity.");
            }
            if (information.VolumeSerialNumber == 0
                    || (information.FileIndexHigh == 0 && information.FileIndexLow == 0)) {
                throw new IOException("The filesystem did not provide a usable transaction artifact identity.");
            }
            return new NativeFileSnapshot {
                Identity = String.Format("{0:X8}:{1:X8}{2:X8}", information.VolumeSerialNumber,
                    information.FileIndexHigh, information.FileIndexLow),
                Length = ((long)information.FileSizeHigh << 32) | information.FileSizeLow,
                Attributes = information.FileAttributes,
                LinkCount = information.NumberOfLinks
            };
        }

        public static void DeleteByHandle(SafeFileHandle handle, string expectedIdentity) {
            NativeFileSnapshot current = GetSnapshot(handle);
            if (current.Identity != expectedIdentity || current.LinkCount != 1
                    || (current.Attributes & (uint)FileAttributes.Directory) != 0
                    || (current.Attributes & (uint)FileAttributes.ReparsePoint) != 0) {
                throw new IOException("The verified transaction artifact identity or link count changed before deletion.");
            }
            FileDispositionInformation information = new FileDispositionInformation { DeleteFile = true };
            if (!SetFileInformationByHandle(handle, FileDispositionInfo, ref information,
                    (uint)Marshal.SizeOf(typeof(FileDispositionInformation)))) {
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Could not mark the verified transaction artifact for deletion by handle.");
            }
        }
    }
}
'@
}

function Invoke-InstallerCheckpoint([string]$Name, $Context = $null) {
    if ($null -ne $script:InstallerFaultHook) {
        [void](& $script:InstallerFaultHook $Name $Context)
    }
}

function Test-EntryExistsNoFollow([string]$Path) {
    try {
        [void][IO.File]::GetAttributes($Path)
        return $true
    } catch [IO.FileNotFoundException] {
        return $false
    } catch [IO.DirectoryNotFoundException] {
        return $false
    }
}

function Assert-RegularFile([string]$Path) {
    if (-not (Test-EntryExistsNoFollow $Path)) { throw "Required file is missing: $Path" }
    $attributes = [IO.File]::GetAttributes($Path)
    if (($attributes -band [IO.FileAttributes]::Directory) -ne 0 -or ($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing to use a non-regular or reparse-point file: $Path"
    }
    if (([IO.FileInfo]::new($Path)).Length -gt 134217728) {
        throw "Refusing an installation file larger than 128 MiB: $Path"
    }
}

function Get-Sha256([string]$Path) {
    Assert-RegularFile $Path
    $algorithm = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.File]::OpenRead($Path)
    try { return ([BitConverter]::ToString($algorithm.ComputeHash($stream)).Replace('-', '').ToLowerInvariant()) }
    finally { $stream.Dispose(); $algorithm.Dispose() }
}

function Read-Record([string]$MarkerPath) {
    if (-not (Test-EntryExistsNoFollow $MarkerPath)) { return $null }
    Assert-RegularFile $MarkerPath
    if (([IO.FileInfo]::new($MarkerPath)).Length -gt 4096) { throw 'The jnew ownership record is too large.' }
    $lines = [IO.File]::ReadAllLines($MarkerPath)
    if ($lines.Length -ne 5 -or $lines[0] -cne 'JNEW_INSTALL_V1' -or $lines[1] -cne $script:InstallerLauncherName -or $lines[2] -notmatch '^[0-9a-f]{64}$' -or $lines[3] -notmatch '^[0-9a-f]{64}$' -or $lines[4] -notin @('true', 'false')) {
        throw "The jnew ownership record is invalid: $MarkerPath"
    }
    return @{
        Launcher = $lines[1]
        JarHash = $lines[2]
        LauncherHash = $lines[3]
        PathAdded = ($lines[4] -ceq 'true')
    }
}

function New-InstallerTransaction([string]$InstallDir) {
    $token = [guid]::NewGuid().ToString('N')
    return @{
        Id = $token
        InstallDir = $InstallDir
        Artifacts = @{}
        ArtifactErrors = @{}
        Backups = @{}
        Published = @{}
        Previous = @{}
        NewHashes = @{}
        CanonicalPaths = @{}
        PreservePaths = [Collections.Generic.List[string]]::new()
        PathChangeAttempted = $false
        PathBefore = $null
        PathAfter = $null
        OwnershipChangeAttempted = $false
        OwnershipBefore = $null
        OwnershipAfter = $null
        StageDir = Join-Path $InstallDir ('.jnew-stage-' + $token)
    }
}

function New-TransactionPath($Transaction, [string]$Kind, [string]$Name) {
    return Join-Path $Transaction.InstallDir ('.jnew-' + $Kind + '-' + $Transaction.Id + '-' + $Name)
}

function Register-TransactionArtifact($Transaction, [string]$Path, [string]$ExpectedHash, [switch]$PendingCreation) {
    $Transaction.Artifacts[$Path] = @{
        ExpectedHash = $ExpectedHash
        FileIdentity = $null
        RegisteredHash = $null
        Verified = $false
    }
    if ($PendingCreation) {
        if (Test-EntryExistsNoFollow $Path) {
            $Transaction.ArtifactErrors[$Path] = 'The transaction path already existed before this transaction created its artifact.'
            throw "Refusing an unexpected pre-existing transaction artifact: $Path"
        }
        return
    }
    if (-not (Test-EntryExistsNoFollow $Path)) {
        $Transaction.ArtifactErrors[$Path] = 'The transaction-created artifact is missing.'
        throw "Cannot register a missing transaction artifact: $Path"
    }
    $snapshot = $null
    try {
        $snapshot = Open-TransactionArtifact $Path $false
        $matches = $null -eq $ExpectedHash -or $snapshot.Hash -ceq $ExpectedHash
        $Transaction.Artifacts[$Path] = @{
            ExpectedHash = if ($null -eq $ExpectedHash) { $snapshot.Hash } else { $ExpectedHash }
            FileIdentity = $snapshot.Identity
            RegisteredHash = $snapshot.Hash
            Verified = $matches
        }
        if (-not $matches) { throw "Transaction artifact contents do not match the expected hash: $Path" }
    } finally {
        if ($null -ne $snapshot) {
            $snapshot.Stream.Dispose()
            $snapshot.Handle.Dispose()
        }
    }
}

function Open-TransactionArtifact([string]$Path, [bool]$ForDelete) {
    $handle = if ($ForDelete) {
        [Jnew.NativeFileIdentity]::OpenForDelete($Path)
    } else {
        [Jnew.NativeFileIdentity]::OpenForRead($Path)
    }
    $stream = $null
    try {
        $native = [Jnew.NativeFileIdentity]::GetSnapshot($handle)
        if (($native.Attributes -band [uint32][IO.FileAttributes]::Directory) -ne 0 -or
                ($native.Attributes -band [uint32][IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing a non-regular or reparse-point transaction artifact: $Path"
        }
        if ($native.LinkCount -ne 1) { throw "Refusing a transaction artifact with an unexpected hard-link count: $Path" }
        if ($native.Length -gt 134217728) { throw "Transaction artifact exceeds the 128 MiB limit: $Path" }

        $stream = [IO.FileStream]::new($handle, [IO.FileAccess]::Read, 16384, $false)
        $algorithm = [Security.Cryptography.SHA256]::Create()
        try {
            $contentHash = ([BitConverter]::ToString($algorithm.ComputeHash($stream)).Replace('-', '').ToLowerInvariant())
            if ($stream.Length -ne $native.Length) { throw "Transaction artifact changed while being checked: $Path" }
        } finally {
            $algorithm.Dispose()
        }
        return @{
            Handle = $handle
            Stream = $stream
            Identity = $native.Identity
            Hash = $contentHash
            Length = $native.Length
        }
    } catch {
        if ($null -ne $stream) { $stream.Dispose() }
        $handle.Dispose()
        throw
    }
}

function Get-StrictArtifactHash([string]$Path) {
    $snapshot = Open-TransactionArtifact $Path $false
    try { return $snapshot.Hash }
    finally {
        $snapshot.Stream.Dispose()
        $snapshot.Handle.Dispose()
    }
}

function Assert-NoReparsePath([string]$Path, [switch]$MustExist) {
    $fullPath = [IO.Path]::GetFullPath($Path)
    $current = [IO.Path]::GetPathRoot($fullPath)
    if (-not (Test-EntryExistsNoFollow $current)) { throw "Required path root is missing: $current" }
    $attributes = [IO.File]::GetAttributes($current)
    if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing a reparse-point path root: $current" }
    $remainder = $fullPath.Substring($current.Length)
    $parts = @($remainder.Split([IO.Path]::DirectorySeparatorChar, [StringSplitOptions]::RemoveEmptyEntries))
    for ($index = 0; $index -lt $parts.Count; $index++) {
        $current = Join-Path $current $parts[$index]
        if (-not (Test-EntryExistsNoFollow $current)) {
            if ($MustExist) { throw "Required path is missing: $current" }
            return
        }
        $attributes = [IO.File]::GetAttributes($current)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing a reparse-point path: $current" }
        if ($index -lt ($parts.Count - 1) -and ($attributes -band [IO.FileAttributes]::Directory) -eq 0) {
            throw "A path component is not a directory: $current"
        }
    }
}

function Assert-RecoveryDirectoryEntries([string]$InstallDir) {
    $knownTransactionName = '^\.jnew-(?:stage-[0-9a-f]{32}|(?:record-stage|backup|failed-publish|remove-backup|remove-quarantine)-[0-9a-f]{32}-.+|recovery-(?:stage|backup)-[0-9a-f]{32}(?:-.+)?)$'
    foreach ($item in @(Get-ChildItem -LiteralPath $InstallDir -Force -ErrorAction Stop)) {
        if ($item.Name -in @('jnew.jar', $script:InstallerLauncherName, $script:InstallerMarkerName)) { continue }
        if ($item.Name -notmatch $knownTransactionName) {
            throw "Recovery refused an unexpected installation entry: $($item.FullName)"
        }
        $attributes = [IO.File]::GetAttributes($item.FullName)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Recovery refused a reparse-point transaction artifact: $($item.FullName)"
        }
        if (($attributes -band [IO.FileAttributes]::Directory) -ne 0) {
            if ($item.Name -notmatch '^\.jnew-stage-[0-9a-f]{32}$' -or
                    @(Get-ChildItem -LiteralPath $item.FullName -Force -ErrorAction Stop).Count -ne 0) {
                throw "Recovery refused a non-empty or unexpected transaction directory: $($item.FullName)"
            }
        } else {
            [void](Get-StrictArtifactHash $item.FullName)
        }
    }
}

function Add-PreservedPath($Transaction, [string]$Path) {
    if ([string]::IsNullOrEmpty($Path)) { return }
    if (-not $Transaction.PreservePaths.Contains($Path)) { $Transaction.PreservePaths.Add($Path) }
}

function Get-RetainedPaths($Transaction) {
    $paths = [Collections.Generic.List[string]]::new()
    foreach ($path in $Transaction.Artifacts.Keys) {
        if ((Test-EntryExistsNoFollow $path) -and -not $paths.Contains($path)) { $paths.Add($path) }
    }
    foreach ($path in $Transaction.CanonicalPaths.Values) {
        if ((Test-EntryExistsNoFollow $path) -and -not $paths.Contains($path)) { $paths.Add($path) }
    }
    foreach ($path in $Transaction.PreservePaths) {
        if ((Test-EntryExistsNoFollow $path) -and -not $paths.Contains($path)) { $paths.Add($path) }
    }
    return $paths.ToArray()
}

function Get-UserPath {
    $key = [Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment', $false)
    if ($null -eq $key) { return @{ Data = ''; Kind = [Microsoft.Win32.RegistryValueKind]::ExpandString; Exists = $false } }
    try {
        $exists = $key.GetValueNames() -contains 'Path'
        if (-not $exists) { return @{ Data = ''; Kind = [Microsoft.Win32.RegistryValueKind]::ExpandString; Exists = $false } }
        return @{
            Data = [string]$key.GetValue('Path', '', [Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
            Kind = $key.GetValueKind('Path')
            Exists = $true
        }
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

function Restore-OwnershipHash($Transaction, [Collections.Generic.List[string]]$Errors) {
    if (-not $Transaction.OwnershipChangeAttempted) { return }
    try {
        $current = Get-OwnershipHash
        if ($current -ceq $Transaction.OwnershipBefore) { return }
        if ($current -cne $Transaction.OwnershipAfter) {
            throw 'The registry ownership value changed independently; it was left unchanged.'
        }
        Invoke-InstallerCheckpoint 'before-ownership-rollback' @{ Before = $Transaction.OwnershipBefore; After = $Transaction.OwnershipAfter }
        if ($null -eq $Transaction.OwnershipBefore) {
            Remove-OwnershipHash $Transaction.OwnershipAfter
        } else {
            Set-OwnershipHash $Transaction.OwnershipBefore
        }
        if ((Get-OwnershipHash) -cne $Transaction.OwnershipBefore) {
            throw 'The previous registry ownership value could not be verified after rollback.'
        }
    } catch {
        $Errors.Add("Registry ownership rollback failed: $($_.Exception.Message)")
    }
}

function Restore-UserPath($Transaction, [Collections.Generic.List[string]]$Errors) {
    if (-not $Transaction.PathChangeAttempted) { return }
    try {
        $current = Get-UserPath
        if ($current.Data -ceq $Transaction.PathBefore.Data -and $current.Kind -eq $Transaction.PathBefore.Kind -and $current.Exists -eq $Transaction.PathBefore.Exists) {
            return
        }
        if ($current.Data -cne $Transaction.PathAfter.Data -or $current.Kind -ne $Transaction.PathAfter.Kind -or $current.Exists -ne $Transaction.PathAfter.Exists) {
            throw 'PATH changed independently; its current value was preserved.'
        }
        Set-UserPath $Transaction.PathBefore.Data $Transaction.PathBefore.Kind $Transaction.PathBefore.Exists
        $restored = Get-UserPath
        if ($restored.Data -cne $Transaction.PathBefore.Data -or $restored.Kind -ne $Transaction.PathBefore.Kind -or $restored.Exists -ne $Transaction.PathBefore.Exists) {
            throw 'The previous PATH value could not be verified after rollback.'
        }
    } catch {
        $Errors.Add("PATH rollback failed: $($_.Exception.Message)")
    }
}

function Normalize-PathEntry([string]$Value) {
    $value = [Environment]::ExpandEnvironmentVariables($Value.Trim().Trim('"')).Replace('/', '\')
    try { $value = [IO.Path]::GetFullPath($value) } catch { }
    return $value.TrimEnd('\').ToLowerInvariant()
}

function Test-PathContains([string]$Data, [string]$InstallDir) {
    foreach ($entry in $Data.Split(';')) {
        if (-not [string]::IsNullOrWhiteSpace($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $InstallDir)) {
            return $true
        }
    }
    return $false
}

function Remove-OneInstallPathEntry([string]$Data, [string]$InstallDir) {
    $entries = [Collections.Generic.List[string]]::new()
    $removed = $false
    foreach ($entry in $Data.Split(';')) {
        if (-not $removed -and -not [string]::IsNullOrEmpty($entry) -and (Normalize-PathEntry $entry) -ceq (Normalize-PathEntry $InstallDir)) {
            $removed = $true
        } else {
            $entries.Add($entry)
        }
    }
    return @{ Data = ($entries -join ';'); Removed = $removed }
}

function Replace-File([string]$Source, [string]$Destination, [string]$BackupPath, [string]$ExpectedDestinationHash = $null) {
    Assert-RegularFile $Source
    if (Test-EntryExistsNoFollow $Destination) {
        Assert-RegularFile $Destination
        if ($null -ne $ExpectedDestinationHash -and (Get-Sha256 $Destination) -cne $ExpectedDestinationHash) {
            throw "Refusing to replace a file that changed during installation: $Destination"
        }
        if ([string]::IsNullOrEmpty($BackupPath) -or (Test-EntryExistsNoFollow $BackupPath)) {
            throw "Refusing to replace without a fresh, unused backup path: $BackupPath"
        }
        Invoke-InstallerCheckpoint 'before-atomic-file-replace' @{ Source = $Source; Destination = $Destination; Backup = $BackupPath }
        [IO.File]::Replace($Source, $Destination, $BackupPath)
    } else {
        if (-not [string]::IsNullOrEmpty($BackupPath) -and (Test-EntryExistsNoFollow $BackupPath)) {
            throw "Refusing to overwrite an unexpected transaction file: $BackupPath"
        }
        [IO.File]::Move($Source, $Destination)
    }
}

function Write-Record($Transaction, [string]$MarkerPath, [string]$JarHash, [string]$LauncherHash, [bool]$PathAdded) {
    $recordTemp = New-TransactionPath $Transaction 'record-stage' $script:InstallerMarkerName
    $backupPath = $Transaction.Backups['marker']
    $lines = @('JNEW_INSTALL_V1', $script:InstallerLauncherName, $JarHash, $LauncherHash, $PathAdded.ToString().ToLowerInvariant())
    [IO.File]::WriteAllLines($recordTemp, $lines, [Text.Encoding]::ASCII)
    $recordHash = Get-Sha256 $recordTemp
    Register-TransactionArtifact $Transaction $recordTemp $recordHash
    $Transaction.NewHashes['marker'] = $recordHash
    Invoke-InstallerCheckpoint 'before-marker-write' @{ Path = $MarkerPath; Temp = $recordTemp }
    if ($Transaction.Previous['marker'].Exists) {
        Register-TransactionArtifact $Transaction $backupPath $Transaction.Previous['marker'].Hash -PendingCreation
        Replace-File $recordTemp $MarkerPath $backupPath $Transaction.Previous['marker'].Hash
    } else {
        Replace-File $recordTemp $MarkerPath $null
    }
    $Transaction.Published['marker'] = $true
    if ($Transaction.Previous['marker'].Exists) {
        Register-TransactionArtifact $Transaction $backupPath $Transaction.Previous['marker'].Hash
    }
    Invoke-InstallerCheckpoint 'after-marker-publication' @{ Path = $MarkerPath; Hash = $recordHash }
    return $recordHash
}

function Remove-VerifiedArtifact($Transaction, [string]$Path, [string]$ExpectedHash) {
    if (-not (Test-EntryExistsNoFollow $Path)) { return $true }
    $artifact = $Transaction.Artifacts[$Path]
    if ($null -eq $artifact -or -not $artifact.Verified -or
            $artifact.ExpectedHash -cne $ExpectedHash -or
            $artifact.RegisteredHash -cne $ExpectedHash -or
            [string]::IsNullOrWhiteSpace($artifact.FileIdentity)) {
        $Transaction.ArtifactErrors[$Path] = 'Registered identity or content hash is unavailable.'
        return $false
    }
    $opened = $null
    try {
        $opened = Open-TransactionArtifact $Path $true
        if ($opened.Identity -cne $artifact.FileIdentity -or $opened.Hash -cne $ExpectedHash) {
            $Transaction.ArtifactErrors[$Path] = 'File identity or content changed after registration.'
            return $false
        }
        Invoke-InstallerCheckpoint 'before-verified-artifact-delete' @{
            Path = $Path
            FileIdentity = $opened.Identity
            Hash = $opened.Hash
        }
        [Jnew.NativeFileIdentity]::DeleteByHandle($opened.Handle, $opened.Identity)
    } catch {
        $Transaction.ArtifactErrors[$Path] = $_.Exception.Message
        return $false
    } finally {
        if ($null -ne $opened) {
            $opened.Stream.Dispose()
            $opened.Handle.Dispose()
        }
    }
    return (-not (Test-EntryExistsNoFollow $Path))
}

function Cleanup-TransactionArtifacts($Transaction) {
    $retained = [Collections.Generic.List[string]]::new()
    foreach ($path in @($Transaction.Artifacts.Keys)) {
        if (-not (Test-EntryExistsNoFollow $path)) { continue }
        $expectedHash = $Transaction.Artifacts[$path].ExpectedHash
        if (-not (Remove-VerifiedArtifact $Transaction $path $expectedHash)) {
            $retained.Add($path)
        }
    }
    if (Test-EntryExistsNoFollow $Transaction.StageDir) {
        try {
            $attributes = [IO.File]::GetAttributes($Transaction.StageDir)
            if (($attributes -band [IO.FileAttributes]::Directory) -eq 0 -or ($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                $retained.Add($Transaction.StageDir)
            } else {
                [IO.Directory]::Delete($Transaction.StageDir, $false)
            }
        } catch { $retained.Add($Transaction.StageDir) }
    }
    return $retained.ToArray()
}

function Restore-InstallFile($Transaction, [string]$Role, [Collections.Generic.List[string]]$Errors) {
    $path = $Transaction.CanonicalPaths[$Role]
    $previous = $Transaction.Previous[$Role]
    $newHash = $Transaction.NewHashes[$Role]
    $backupPath = $Transaction.Backups[$Role]
    try {
        $exists = Test-EntryExistsNoFollow $path
        if ($previous.Exists) {
            if ($exists) {
                Assert-RegularFile $path
                $currentHash = Get-Sha256 $path
                if ($currentHash -ceq $previous.Hash) { return }
                if ($currentHash -cne $newHash) { throw "Unexpected destination was preserved: $path" }
            }
            if ([string]::IsNullOrEmpty($backupPath)) { throw "No transaction backup path was recorded for $path" }
            if (-not (Test-EntryExistsNoFollow $backupPath)) { throw "Verified rollback backup is missing: $backupPath" }
            Assert-RegularFile $backupPath
            if ((Get-Sha256 $backupPath) -cne $previous.Hash) { throw "Rollback backup changed and was preserved: $backupPath" }
            Invoke-InstallerCheckpoint ("before-rollback-restore:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Backup = $backupPath }
            if ($exists) {
                $failedPath = New-TransactionPath $Transaction 'failed-publish' ([IO.Path]::GetFileName($path))
                Replace-File $backupPath $path $failedPath $newHash
                [void]$Transaction.Artifacts.Remove($backupPath)
                Add-PreservedPath $Transaction $failedPath
                Register-TransactionArtifact $Transaction $failedPath $newHash
            } else {
                [IO.File]::Move($backupPath, $path)
                [void]$Transaction.Artifacts.Remove($backupPath)
            }
            if ((Get-Sha256 $path) -cne $previous.Hash) { throw "Restored file hash did not match the previous installation: $path" }
        } elseif ($exists) {
            if (-not $Transaction.Published[$Role]) {
                throw "A destination appeared without a verified publication and was preserved: $path"
            }
            Assert-RegularFile $path
            if ((Get-Sha256 $path) -cne $newHash) { throw "Unexpected destination was preserved: $path" }
            $failedPath = New-TransactionPath $Transaction 'failed-publish' ([IO.Path]::GetFileName($path))
            [IO.File]::Move($path, $failedPath)
            Add-PreservedPath $Transaction $failedPath
            Register-TransactionArtifact $Transaction $failedPath $newHash
        }
    } catch {
        $Errors.Add("$($_.Exception.Message)")
        Add-PreservedPath $Transaction $path
        if (-not [string]::IsNullOrEmpty($backupPath)) { Add-PreservedPath $Transaction $backupPath }
    }
}

function Restore-InstallTransaction($Transaction, [Collections.Generic.List[string]]$Errors) {
    foreach ($role in @('marker', 'launcher', 'jar')) { Restore-InstallFile $Transaction $role $Errors }
    Restore-OwnershipHash $Transaction $Errors
    Restore-UserPath $Transaction $Errors
}

function Invoke-InstallTransaction([string]$SourceDirectory, [string]$LocalRoot, [bool]$Confirmed) {
    $installDir = Join-Path $LocalRoot 'jnew'
    $markerPath = Join-Path $installDir $script:InstallerMarkerName
    if (Test-EntryExistsNoFollow $LocalRoot) {
        $parentAttributes = [IO.File]::GetAttributes($LocalRoot)
        if (($parentAttributes -band [IO.FileAttributes]::Directory) -eq 0 -or ($parentAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing an unsafe installation parent: $LocalRoot"
        }
    } else {
        [IO.Directory]::CreateDirectory($LocalRoot) | Out-Null
    }
    $createdInstallDir = -not (Test-EntryExistsNoFollow $installDir)
    if ($createdInstallDir) { [IO.Directory]::CreateDirectory($installDir) | Out-Null }
    $dirAttributes = [IO.File]::GetAttributes($installDir)
    if (($dirAttributes -band [IO.FileAttributes]::Directory) -eq 0 -or ($dirAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing an unsafe installation directory: $installDir"
    }

    $sourceJar = Join-Path $SourceDirectory 'jnew.jar'
    $sourceLauncher = Join-Path $SourceDirectory $script:InstallerLauncherName
    Assert-RegularFile $sourceJar
    Assert-RegularFile $sourceLauncher
    $sourceJarHash = Get-Sha256 $sourceJar
    $sourceLauncherHash = Get-Sha256 $sourceLauncher
    $record = Read-Record $markerPath
    $oldOwnershipHash = Get-OwnershipHash
    $oldMarkerHash = if ($record) { Get-Sha256 $markerPath } else { $null }
    if ($record -and $oldOwnershipHash -cne $oldMarkerHash) {
        throw 'The ownership record is modified or unverified; refusing to replace installed files.'
    }

    $paths = @{
        jar = (Join-Path $installDir 'jnew.jar')
        launcher = (Join-Path $installDir $script:InstallerLauncherName)
        marker = $markerPath
    }
    $expectedOld = @{
        jar = $(if ($record) { $record.JarHash } else { $null })
        launcher = $(if ($record) { $record.LauncherHash } else { $null })
        marker = $oldMarkerHash
    }
    foreach ($role in @('jar', 'launcher', 'marker')) {
        $path = $paths[$role]
        if (Test-EntryExistsNoFollow $path) {
            Assert-RegularFile $path
            if ($null -eq $record) { throw "Refusing to overwrite an unowned file: $path" }
            if ((Get-Sha256 $path) -cne $expectedOld[$role]) { throw "Refusing to replace a modified jnew file: $path" }
        }
    }

    $transaction = New-InstallerTransaction $installDir
    $transaction.OwnershipBefore = $oldOwnershipHash
    foreach ($role in @('jar', 'launcher', 'marker')) {
        $path = $paths[$role]
        $transaction.CanonicalPaths[$role] = $path
        $exists = Test-EntryExistsNoFollow $path
        $transaction.Previous[$role] = @{ Exists = $exists; Hash = $(if ($exists) { Get-Sha256 $path } else { $null }) }
    }

    try {
        if (Test-EntryExistsNoFollow $transaction.StageDir) { throw "Transaction staging path already exists: $($transaction.StageDir)" }
        [IO.Directory]::CreateDirectory($transaction.StageDir) | Out-Null
        $stagedJar = Join-Path $transaction.StageDir 'jnew.jar'
        $stagedLauncher = Join-Path $transaction.StageDir $script:InstallerLauncherName
        [IO.File]::Copy($sourceJar, $stagedJar)
        [IO.File]::Copy($sourceLauncher, $stagedLauncher)
        Assert-RegularFile $stagedJar
        Assert-RegularFile $stagedLauncher
        $stagedJarHash = Get-Sha256 $stagedJar
        $stagedLauncherHash = Get-Sha256 $stagedLauncher
        if ($stagedJarHash -cne $sourceJarHash -or $stagedLauncherHash -cne $sourceLauncherHash) {
            throw 'Copied files failed verification.'
        }
        Register-TransactionArtifact $transaction $stagedJar $stagedJarHash
        Register-TransactionArtifact $transaction $stagedLauncher $stagedLauncherHash
        $transaction.NewHashes['jar'] = $stagedJarHash
        $transaction.NewHashes['launcher'] = $stagedLauncherHash

        foreach ($role in @('jar', 'launcher')) {
            $path = $paths[$role]
            $stagedPath = if ($role -eq 'jar') { $stagedJar } else { $stagedLauncher }
            $backupPath = $null
            if ($transaction.Previous[$role].Exists) {
                $backupPath = New-TransactionPath $transaction 'backup' $role
                $transaction.Backups[$role] = $backupPath
                Register-TransactionArtifact $transaction $backupPath $transaction.Previous[$role].Hash -PendingCreation
            }
            Invoke-InstallerCheckpoint ("before-replace:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Backup = $backupPath }
            Replace-File $stagedPath $path $backupPath $transaction.Previous[$role].Hash
            $transaction.Published[$role] = $true
            if ($backupPath -and (Get-Sha256 $backupPath) -cne $transaction.Previous[$role].Hash) {
                throw "Displaced file failed verification and was preserved at $backupPath"
            }
            if ($backupPath) {
                Register-TransactionArtifact $transaction $backupPath $transaction.Previous[$role].Hash
            }
            if ((Get-Sha256 $path) -cne $transaction.NewHashes[$role]) { throw "Published file failed verification: $path" }
            Invoke-InstallerCheckpoint ("after-replace:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Backup = $backupPath }
        }

        $pathState = Get-UserPath
        $already = Test-PathContains $pathState.Data $installDir
        $pathAdded = [bool]($already -and $record -and $record.PathAdded)
        if (-not $already) {
            $answer = if ($Confirmed) { 'y' } else { Read-Host "Add $installDir to your current user's PATH? (y/N)" }
            if ($answer -match '^(y|yes)$') {
                $beforeWrite = Get-UserPath
                if (Test-PathContains $beforeWrite.Data $installDir) {
                    $already = $true
                } else {
                    $updated = if ([string]::IsNullOrEmpty($beforeWrite.Data)) { $installDir } else { $beforeWrite.Data + ';' + $installDir }
                    $transaction.PathChangeAttempted = $true
                    $transaction.PathBefore = $beforeWrite
                    $transaction.PathAfter = @{ Data = $updated; Kind = $beforeWrite.Kind; Exists = $true }
                    Set-UserPath $updated $beforeWrite.Kind $true
                    $pathAdded = $true
                    Invoke-InstallerCheckpoint 'after-install-path-write' @{ Path = $updated }
                }
            }
        }
        if ($transaction.PathChangeAttempted) {
            $observedPath = Get-UserPath
            if ($observedPath.Data -cne $transaction.PathAfter.Data -or $observedPath.Kind -ne $transaction.PathAfter.Kind -or $observedPath.Exists -ne $transaction.PathAfter.Exists) {
                $pathAdded = $false
                Write-Host 'PATH changed during installation; preserving the concurrent value. Remove the entry manually if needed.'
            }
        } elseif ($already -and -not ($record -and $record.PathAdded)) {
            $pathAdded = $false
        }

        $markerBackup = $null
        if ($transaction.Previous.marker.Exists) {
            $markerBackup = New-TransactionPath $transaction 'backup' 'marker'
            $transaction.Backups['marker'] = $markerBackup
        }
        $newMarkerHash = Write-Record $transaction $markerPath $sourceJarHash $sourceLauncherHash $pathAdded
        if ($markerBackup -and (Get-Sha256 $markerBackup) -cne $transaction.Previous.marker.Hash) {
            throw "Ownership marker backup failed verification and was preserved at $markerBackup"
        }
        $transaction.OwnershipAfter = $newMarkerHash
        $transaction.OwnershipChangeAttempted = $true
        Set-OwnershipHash $newMarkerHash
        Invoke-InstallerCheckpoint 'after-ownership-hash-write' @{ Hash = $newMarkerHash }

        foreach ($role in @('jar', 'launcher')) {
            if ((Get-Sha256 $paths[$role]) -cne $transaction.NewHashes[$role]) {
                throw "Installed file failed final verification: $($paths[$role])"
            }
        }
        $finalRecord = Read-Record $markerPath
        if ((Get-Sha256 $markerPath) -cne $newMarkerHash -or $finalRecord.JarHash -cne $transaction.NewHashes.jar -or $finalRecord.LauncherHash -cne $transaction.NewHashes.launcher -or (Get-OwnershipHash) -cne $newMarkerHash) {
            throw 'The installed payload and ownership record did not verify as one transaction.'
        }
        Invoke-InstallerCheckpoint 'after-install-verified' @{ InstallDir = $installDir }
    } catch {
        $failure = $_.Exception
        $rollbackErrors = [Collections.Generic.List[string]]::new()
        Restore-InstallTransaction $transaction $rollbackErrors
        if ($rollbackErrors.Count -eq 0 -and $transaction.PreservePaths.Count -eq 0) {
            $retained = Cleanup-TransactionArtifacts $transaction
            foreach ($path in $retained) { Add-PreservedPath $transaction $path }
        } else {
            foreach ($role in @('jar', 'launcher', 'marker')) { Add-PreservedPath $transaction $paths[$role] }
        }
        $retainedPaths = Get-RetainedPaths $transaction
        if ($rollbackErrors.Count -gt 0 -or $transaction.PreservePaths.Count -gt 0 -or $retainedPaths.Count -gt 0) {
            [Console]::Error.WriteLine("Upgrade failed and rollback is incomplete. Preserve these recovery paths: $($retainedPaths -join '; ')")
            foreach ($errorText in $rollbackErrors) { [Console]::Error.WriteLine($errorText) }
        } else {
            [Console]::Error.WriteLine('Upgrade failed; the previous installation was restored and verified.')
        }
        if ($createdInstallDir) {
            try { [IO.Directory]::Delete($installDir, $false) } catch { }
        }
        throw "Installation failed: $($failure.Message)"
    }

    $retained = Cleanup-TransactionArtifacts $transaction
    if ($retained.Count -gt 0) {
        [Console]::Error.WriteLine("Installation succeeded, but verified cleanup retained recovery files: $($retained -join '; ')")
    }
    Write-Host "jnew installed to $installDir. Java 17 or newer is required to run it."
    if ($pathAdded -or $already) { Write-Host 'Open a new terminal before running jnew.' }
}

function Restore-UninstallFiles($Transaction, [Collections.Generic.List[string]]$Errors) {
    foreach ($role in @('jar', 'launcher', 'marker')) {
        $path = $Transaction.CanonicalPaths[$role]
        $previous = $Transaction.Previous[$role]
        if (-not $previous.Exists) { continue }
        $backupPath = $Transaction.Backups[$role]
        try {
            if (Test-EntryExistsNoFollow $path) {
                Assert-RegularFile $path
                if ((Get-Sha256 $path) -ceq $previous.Hash) { continue }
                throw "Unexpected destination was preserved during uninstall rollback: $path"
            }
            $restorePath = $backupPath
            if (-not (Test-EntryExistsNoFollow $restorePath)) {
                $quarantinePath = $Transaction.Quarantines[$role]
                if (-not (Test-EntryExistsNoFollow $quarantinePath)) {
                    throw "No verified recovery copy remains for $path"
                }
                $restorePath = $quarantinePath
            }
            Assert-RegularFile $restorePath
            if ((Get-Sha256 $restorePath) -cne $previous.Hash) {
                throw "Recovery copy changed and was preserved: $restorePath"
            }
            Invoke-InstallerCheckpoint ("before-uninstall-restore:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Backup = $restorePath }
            [IO.File]::Copy($restorePath, $path, $false)
            if ((Get-Sha256 $path) -cne $previous.Hash) { throw "Restored file failed verification: $path" }
        } catch {
            $Errors.Add($_.Exception.Message)
            Add-PreservedPath $Transaction $path
            Add-PreservedPath $Transaction $backupPath
            if ($Transaction.Quarantines.ContainsKey($role)) { Add-PreservedPath $Transaction $Transaction.Quarantines[$role] }
        }
    }
}

function Restore-UninstallTransaction($Transaction, [Collections.Generic.List[string]]$Errors) {
    Restore-UninstallFiles $Transaction $Errors
    Restore-OwnershipHash $Transaction $Errors
    Restore-UserPath $Transaction $Errors
}

function Invoke-UninstallTransaction([string]$SourceDirectory, [string]$LocalRoot, [bool]$Confirmed) {
    $installDir = Join-Path $LocalRoot 'jnew'
    if (-not (Test-EntryExistsNoFollow $installDir)) { Write-Host 'jnew is not installed.'; return }
    $attributes = [IO.File]::GetAttributes($installDir)
    if (($attributes -band [IO.FileAttributes]::Directory) -eq 0 -or ($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing an unsafe installation directory: $installDir"
    }
    $markerPath = Join-Path $installDir $script:InstallerMarkerName
    if (-not (Test-EntryExistsNoFollow $markerPath)) {
        if ((Test-EntryExistsNoFollow (Join-Path $installDir 'jnew.jar')) -or (Test-EntryExistsNoFollow (Join-Path $installDir $script:InstallerLauncherName))) {
            throw 'No valid jnew ownership record exists; refusing to delete files.'
        }
        Write-Host 'jnew is not installed.'
        return
    }
    $record = Read-Record $markerPath
    if ($null -eq $record) { throw 'No valid jnew ownership record exists; refusing to delete files.' }
    $markerHash = Get-Sha256 $markerPath
    if ((Get-OwnershipHash) -cne $markerHash) { throw 'The ownership record is modified or unverified; refusing to delete files.' }
    $sourceJar = Join-Path $SourceDirectory 'jnew.jar'
    $sourceLauncher = Join-Path $SourceDirectory $script:InstallerLauncherName
    Assert-RegularFile $sourceJar
    Assert-RegularFile $sourceLauncher
    if ($record.JarHash -cne (Get-Sha256 $sourceJar) -or $record.LauncherHash -cne (Get-Sha256 $sourceLauncher)) {
        throw 'The ownership hashes do not match this jnew release; refusing to delete files.'
    }

    $paths = @{
        jar = (Join-Path $installDir 'jnew.jar')
        launcher = (Join-Path $installDir $script:InstallerLauncherName)
        marker = $markerPath
    }
    $expected = @{ jar = $record.JarHash; launcher = $record.LauncherHash; marker = $markerHash }
    $transaction = New-InstallerTransaction $installDir
    $transaction.OwnershipBefore = $markerHash
    $transaction.OwnershipAfter = $null
    $transaction.CanonicalPaths = $paths
    $transaction.Quarantines = @{}
    foreach ($role in @('jar', 'launcher', 'marker')) {
        $path = $paths[$role]
        if (Test-EntryExistsNoFollow $path) {
            Assert-RegularFile $path
            if ((Get-Sha256 $path) -cne $expected[$role]) { throw "Preserved modified or unexpected file: $path" }
            $transaction.Previous[$role] = @{ Exists = $true; Hash = $expected[$role] }
        } else {
            $transaction.Previous[$role] = @{ Exists = $false; Hash = $null }
        }
    }
    $answer = if ($Confirmed) { 'y' } else { Read-Host "Remove jnew-owned files from $installDir and its jnew-added PATH entry? (y/N)" }
    if ($answer -notmatch '^(y|yes)$') { Write-Host 'Uninstallation cancelled.'; return }

    try {
        foreach ($role in @('jar', 'launcher', 'marker')) {
            if (-not $transaction.Previous[$role].Exists) { continue }
            $backupPath = New-TransactionPath $transaction 'remove-backup' $role
            $quarantinePath = New-TransactionPath $transaction 'remove-quarantine' $role
            $transaction.Backups[$role] = $backupPath
            $transaction.Quarantines[$role] = $quarantinePath
            [IO.File]::Copy($paths[$role], $backupPath, $false)
            Register-TransactionArtifact $transaction $backupPath $expected[$role]
            if ((Get-Sha256 $backupPath) -cne $expected[$role]) { throw "Uninstall backup failed verification: $backupPath" }
        }
        foreach ($role in @('jar', 'launcher', 'marker')) {
            if (-not $transaction.Previous[$role].Exists) { continue }
            $path = $paths[$role]
            $quarantinePath = $transaction.Quarantines[$role]
            Register-TransactionArtifact $transaction $quarantinePath $expected[$role] -PendingCreation
            Invoke-InstallerCheckpoint ("before-quarantine:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Quarantine = $quarantinePath }
            if ((Get-Sha256 $path) -cne $expected[$role]) { throw "Owned file changed before quarantine: $path" }
            [IO.File]::Move($path, $quarantinePath)
            if ((Get-Sha256 $quarantinePath) -cne $expected[$role]) {
                Add-PreservedPath $transaction $quarantinePath
                throw "Displaced file changed during uninstall; preserved at $quarantinePath"
            }
            Register-TransactionArtifact $transaction $quarantinePath $expected[$role]
            Invoke-InstallerCheckpoint ("after-quarantine:" + [IO.Path]::GetFileName($path)) @{ Path = $path; Quarantine = $quarantinePath }
        }

        if ($record.PathAdded) {
            $pathBefore = Get-UserPath
            $without = Remove-OneInstallPathEntry $pathBefore.Data $installDir
            if ($without.Removed) {
                $transaction.PathChangeAttempted = $true
                $transaction.PathBefore = $pathBefore
                $transaction.PathAfter = @{ Data = $without.Data; Kind = $pathBefore.Kind; Exists = $pathBefore.Exists }
                Set-UserPath $without.Data $pathBefore.Kind $pathBefore.Exists
                Invoke-InstallerCheckpoint 'after-uninstall-path-write' @{ Path = $without.Data }
            }
        }
        $transaction.OwnershipChangeAttempted = $true
        Remove-OwnershipHash $markerHash
        Invoke-InstallerCheckpoint 'after-uninstall-ownership-remove' @{ Hash = $markerHash }

        foreach ($role in @('jar', 'launcher', 'marker')) {
            if (-not $transaction.Quarantines.ContainsKey($role)) { continue }
            $quarantinePath = $transaction.Quarantines[$role]
            Invoke-InstallerCheckpoint ("before-delete-quarantine:" + [IO.Path]::GetFileName($paths[$role])) @{ Path = $quarantinePath }
            if (-not (Remove-VerifiedArtifact $transaction $quarantinePath $expected[$role])) {
                throw "Could not verify or remove uninstall quarantine; preserved at $quarantinePath"
            }
            Invoke-InstallerCheckpoint ("after-delete-quarantine:" + [IO.Path]::GetFileName($paths[$role])) @{ Path = $quarantinePath }
        }
        foreach ($role in @('jar', 'launcher', 'marker')) {
            if (Test-EntryExistsNoFollow $paths[$role]) {
                Add-PreservedPath $transaction $paths[$role]
                throw "An unexpected file appeared during uninstall and was preserved: $($paths[$role])"
            }
        }
    } catch {
        $failure = $_.Exception
        $rollbackErrors = [Collections.Generic.List[string]]::new()
        Restore-UninstallTransaction $transaction $rollbackErrors
        if ($rollbackErrors.Count -eq 0 -and $transaction.PreservePaths.Count -eq 0) {
            $retained = Cleanup-TransactionArtifacts $transaction
            foreach ($path in $retained) { Add-PreservedPath $transaction $path }
        } else {
            foreach ($path in $paths.Values) { Add-PreservedPath $transaction $path }
        }
        $retainedPaths = Get-RetainedPaths $transaction
        if ($rollbackErrors.Count -gt 0 -or $transaction.PreservePaths.Count -gt 0 -or $retainedPaths.Count -gt 0) {
            [Console]::Error.WriteLine("Uninstall failed and rollback is incomplete. Preserve these recovery paths: $($retainedPaths -join '; ')")
            foreach ($errorText in $rollbackErrors) { [Console]::Error.WriteLine($errorText) }
        } else {
            [Console]::Error.WriteLine('Uninstall failed; the previous installation was restored and verified.')
        }
        throw "Uninstallation failed: $($failure.Message)"
    }

    $retained = Cleanup-TransactionArtifacts $transaction
    if ($retained.Count -gt 0) {
        [Console]::Error.WriteLine("Uninstallation completed, but verified cleanup retained recovery files: $($retained -join '; ')")
    }
    try { [IO.Directory]::Delete($installDir, $false) } catch [IO.IOException] { }
    Write-Host 'jnew-owned files were removed. Any remaining unrelated files were preserved.'
    if (-not $record.PathAdded) { Write-Host 'No PATH entry was recorded as jnew-added; any user-managed entry was left unchanged. Remove it manually if desired.' }
}

function Invoke-RecoveryTransaction([string]$SourceDirectory, [string]$LocalRoot,
        [string]$ExpectedJarSha256, [string]$ExpectedLauncherSha256) {
    if ($ExpectedJarSha256 -notmatch '^[0-9a-fA-F]{64}$' -or
            $ExpectedLauncherSha256 -notmatch '^[0-9a-fA-F]{64}$') {
        throw 'Recovery requires independently obtained SHA-256 pins for both official release files.'
    }
    $expectedJarHash = $ExpectedJarSha256.ToLowerInvariant()
    $expectedLauncherHash = $ExpectedLauncherSha256.ToLowerInvariant()
    $installDir = [IO.Path]::GetFullPath((Join-Path $LocalRoot 'jnew'))
    if (-not (Test-EntryExistsNoFollow $installDir)) { throw "Recovery refused because the installation directory is missing: $installDir" }
    Assert-NoReparsePath $LocalRoot -MustExist
    Assert-NoReparsePath $installDir -MustExist
    $installAttributes = [IO.File]::GetAttributes($installDir)
    if (($installAttributes -band [IO.FileAttributes]::Directory) -eq 0) { throw "Recovery refused a non-directory installation path: $installDir" }

    $sourceDirectory = [IO.Path]::GetFullPath($SourceDirectory)
    Assert-NoReparsePath $sourceDirectory -MustExist
    $sourceJar = Join-Path $sourceDirectory 'jnew.jar'
    $sourceLauncher = Join-Path $sourceDirectory $script:InstallerLauncherName
    Assert-NoReparsePath $sourceJar -MustExist
    Assert-NoReparsePath $sourceLauncher -MustExist
    $sourceSnapshots = [Collections.Generic.List[object]]::new()
    $payloadSnapshots = [Collections.Generic.List[object]]::new()
    try {
        $sourceJarSnapshot = Open-TransactionArtifact $sourceJar $false
        $sourceSnapshots.Add($sourceJarSnapshot)
        $sourceLauncherSnapshot = Open-TransactionArtifact $sourceLauncher $false
        $sourceSnapshots.Add($sourceLauncherSnapshot)
        if ($sourceJarSnapshot.Hash -cne $expectedJarHash -or $sourceLauncherSnapshot.Hash -cne $expectedLauncherHash) {
            throw 'The supplied release files do not match the independently provided SHA-256 pins.'
        }

        Assert-RecoveryDirectoryEntries $installDir
        $installedJar = Join-Path $installDir 'jnew.jar'
        $installedLauncher = Join-Path $installDir $script:InstallerLauncherName
        $payloads = @(
            @{ Path = $installedJar; Source = $sourceJar; Hash = $expectedJarHash; Name = 'JAR' },
            @{ Path = $installedLauncher; Source = $sourceLauncher; Hash = $expectedLauncherHash; Name = 'launcher' }
        )
        $missingPayloads = [Collections.Generic.List[object]]::new()
        foreach ($payload in $payloads) {
            if (Test-EntryExistsNoFollow $payload.Path) {
                $snapshot = Open-TransactionArtifact $payload.Path $false
                $payloadSnapshots.Add($snapshot)
                if ($snapshot.Hash -cne $payload.Hash) {
                    throw "Recovery refused a modified installed $($payload.Name): $($payload.Path)"
                }
            } else {
                $missingPayloads.Add($payload)
            }
        }

        $markerPath = Join-Path $installDir $script:InstallerMarkerName
        $markerExists = Test-EntryExistsNoFollow $markerPath
        $previousMarkerHash = $null
        if ($markerExists) {
            $previousMarkerHash = Get-StrictArtifactHash $markerPath
            $record = Read-Record $markerPath
        }
        $oldOwnershipHash = Get-OwnershipHash

        foreach ($payload in $missingPayloads) {
            [IO.File]::Copy($payload.Source, $payload.Path, $false)
            if ((Get-StrictArtifactHash $payload.Path) -cne $payload.Hash) {
                throw "A restored official $($payload.Name) failed its SHA-256 verification: $($payload.Path)"
            }
            $payloadSnapshots.Add((Open-TransactionArtifact $payload.Path $false))
        }

        if ($markerExists -and $missingPayloads.Count -eq 0 -and $oldOwnershipHash -ceq $previousMarkerHash) {
            if ($record.JarHash -ceq $expectedJarHash -and $record.LauncherHash -ceq $expectedLauncherHash) {
                Write-Host 'The installation payload and registry ownership hash are already verified; no recovery changes were needed.'
                return
            }
        }

        Assert-RecoveryDirectoryEntries $installDir
        $transaction = New-InstallerTransaction $installDir
        $transaction.Previous['marker'] = @{ Exists = $markerExists; Hash = $previousMarkerHash }
        if ($markerExists) {
            $transaction.Backups['marker'] = New-TransactionPath $transaction 'recovery-backup' 'marker'
        }
        $newMarkerHash = Write-Record $transaction $markerPath $expectedJarHash $expectedLauncherHash $false
        Invoke-InstallerCheckpoint 'after-recovery-marker-write' @{ Path = $markerPath; Hash = $newMarkerHash }
        foreach ($payload in $payloads) {
            if ((Get-StrictArtifactHash $payload.Path) -cne $payload.Hash) {
                throw "An installed payload changed during recovery: $($payload.Path)"
            }
        }
        if ((Get-OwnershipHash) -cne $oldOwnershipHash) {
            throw 'The registry ownership value changed during recovery; the marker backup was preserved.'
        }
        Set-OwnershipHash $newMarkerHash
        if ((Get-StrictArtifactHash $markerPath) -cne $newMarkerHash -or (Get-OwnershipHash) -cne $newMarkerHash) {
            throw 'Recovery could not verify the marker and registry ownership hash together; preserve the recovery backup and retry.'
        }
        Write-Host "Recovered jnew ownership for independently verified files in $installDir. PathAdded was set to false; review PATH manually if needed."
    } finally {
        foreach ($snapshot in $payloadSnapshots) {
            $snapshot.Stream.Dispose()
            $snapshot.Handle.Dispose()
        }
        foreach ($snapshot in $sourceSnapshots) {
            $snapshot.Stream.Dispose()
            $snapshot.Handle.Dispose()
        }
    }
}

function Invoke-JnewInstaller([string]$Action, [string]$SourceDirectory = $script:InstallerSourceRoot,
        [bool]$Confirmed = $false, [string]$ExpectedJarSha256, [string]$ExpectedLauncherSha256) {
    try {
        if ([string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) { throw 'LOCALAPPDATA is not set for this user.' }
        $localRoot = [IO.Path]::GetFullPath($env:LOCALAPPDATA)
        if ($Action -eq 'install') { Invoke-InstallTransaction $SourceDirectory $localRoot $Confirmed }
        elseif ($Action -eq 'uninstall') { Invoke-UninstallTransaction $SourceDirectory $localRoot $Confirmed }
        else { Invoke-RecoveryTransaction $SourceDirectory $localRoot $ExpectedJarSha256 $ExpectedLauncherSha256 }
        return 0
    } catch {
        [Console]::Error.WriteLine("jnew installer: $($_.Exception.Message)")
        return 1
    }
}

if ($PSBoundParameters.ContainsKey('Action')) {
    exit (Invoke-JnewInstaller -Action $Action -ExpectedJarSha256 $ExpectedJarSha256 -ExpectedLauncherSha256 $ExpectedLauncherSha256)
}
