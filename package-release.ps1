$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$dist = Join-Path $root 'dist'
$distFull = [IO.Path]::GetFullPath($dist)
if (Test-Path -LiteralPath $distFull) {
    if (([IO.File]::GetAttributes($distFull) -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse-point package directory: $distFull" }
} else { [IO.Directory]::CreateDirectory($distFull) | Out-Null }
$windowsStageRoot = Join-Path $dist ('.windows-stage-' + [guid]::NewGuid().ToString('N'))
$windowsStage = Join-Path $windowsStageRoot 'jnew-windows'
New-Item -ItemType Directory -Path $windowsStage -Force | Out-Null
try {
foreach ($file in @('jnew.jar', 'jnew.bat', 'install.bat', 'uninstall.bat', 'windows-installer.ps1')) {
    $source = Join-Path $root $file
    if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Required Windows release file is missing: $source" }
    Copy-Item -LiteralPath $source -Destination $windowsStage -Force
}
$windowsArchive = Join-Path $dist 'jnew-windows.zip'
$temporaryArchive = Join-Path $dist ('.jnew-windows-' + [guid]::NewGuid().ToString('N') + '.zip')
Compress-Archive -Path $windowsStage -DestinationPath $temporaryArchive
if (Test-Path -LiteralPath $windowsArchive) {
    $archiveItem = Get-Item -LiteralPath $windowsArchive -Force
    if (($archiveItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 -or $archiveItem.PSIsContainer) { throw "Refusing unsafe package target: $windowsArchive" }
    $backup = Join-Path $dist ('.jnew-windows-backup-' + [guid]::NewGuid().ToString('N') + '.zip')
    [IO.File]::Replace($temporaryArchive, $windowsArchive, $backup)
    [IO.File]::Delete($backup)
} else { [IO.File]::Move($temporaryArchive, $windowsArchive) }
Write-Output "Created $windowsArchive"
Write-Output 'Create the Linux archive on Linux with: sh ./package-linux.sh'
} finally {
    if (Test-Path -LiteralPath $windowsStageRoot) { Remove-Item -LiteralPath $windowsStageRoot -Recurse -Force }
    if (Test-Path -LiteralPath $temporaryArchive) { Remove-Item -LiteralPath $temporaryArchive -Force }
}
