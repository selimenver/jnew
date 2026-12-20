$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath($PSScriptRoot)
$compilerCandidates = @(Get-Command javac -All -CommandType Application | ForEach-Object Source)
if ($env:JAVA_HOME) {
    $javaHomeCompiler = Join-Path $env:JAVA_HOME 'bin\javac.exe'
    if (Test-Path -LiteralPath $javaHomeCompiler -PathType Leaf) { $compilerCandidates += $javaHomeCompiler }
}

function Get-CompilerVersionOutput([string]$CompilerPath) {
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $CompilerPath
    $startInfo.Arguments = '-version'
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true

    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) { return '' }
        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $process.WaitForExit()
        $stdout = $stdoutTask.GetAwaiter().GetResult()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        if ($process.ExitCode -ne 0) { return '' }
        return $stdout + "`n" + $stderr
    } finally { $process.Dispose() }
}

$validCompilers = @(
    foreach ($candidate in ($compilerCandidates | Select-Object -Unique)) {
        try { $versionOutput = Get-CompilerVersionOutput $candidate } catch { continue }
        $versionMatch = [regex]::Match($versionOutput, '(?m)\bjavac\s+(\d+)')
        if ($versionMatch.Success -and [int]$versionMatch.Groups[1].Value -ge 17) {
            [pscustomobject]@{ Path = $candidate; Major = [int]$versionMatch.Groups[1].Value }
        }
    }
)
if ($validCompilers.Count -eq 0) { throw 'A JDK 17 or newer javac is required.' }
$javacCommand = ($validCompilers | Sort-Object Major -Descending | Select-Object -First 1).Path
$jdkBin = Split-Path -Parent $javacCommand
$javaCommand = Join-Path $jdkBin 'java.exe'
$jarCommand = Join-Path $jdkBin 'jar.exe'
foreach ($tool in @($javaCommand, $jarCommand)) {
    if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Selected JDK tool is missing: $tool" }
}

function Assert-NoReparsePath([string]$Path, [switch]$MustExist) {
    $full = [IO.Path]::GetFullPath($Path)
    $current = [IO.Path]::GetPathRoot($full)
    $rootAttributes = [IO.File]::GetAttributes($current)
    if (($rootAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse-point path root: $current" }
    $remainder = $full.Substring($current.Length)
    $parts = @($remainder.Split([IO.Path]::DirectorySeparatorChar, [StringSplitOptions]::RemoveEmptyEntries))
    for ($index = 0; $index -lt $parts.Count; $index++) {
        $current = Join-Path $current $parts[$index]
        if (-not (Test-Path -LiteralPath $current)) {
            if ($MustExist) { throw "Required path is missing: $current" }
            return
        }
        $attributes = [IO.File]::GetAttributes($current)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse-point path: $current" }
        if ($index -lt ($parts.Count - 1) -and ($attributes -band [IO.FileAttributes]::Directory) -eq 0) {
            throw "A path component is not a directory: $current"
        }
    }
}

function Invoke-Verifier([string[]]$Arguments) {
    & $script:javaCommand -cp $script:verifierClasses JarArtifactVerifier @Arguments
    if ($LASTEXITCODE -ne 0) { throw "JAR artifact verification failed: $($Arguments -join ' ')" }
}

function Copy-VerifiedInput([string]$Source, [string]$Destination) {
    Assert-NoReparsePath $Source -MustExist
    $attributes = [IO.File]::GetAttributes($Source)
    if (($attributes -band [IO.FileAttributes]::Directory) -ne 0) { throw "Release input is not a regular file: $Source" }
    Invoke-Verifier @('copy-no-follow', $Source, $Destination)
}

function New-WindowsPackageArchive([string]$SourceDirectory, [string]$DestinationPath, [string[]]$FileNames) {
    Add-Type -AssemblyName System.IO.Compression
    $archiveStream = [IO.File]::Open($DestinationPath, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    $archive = $null
    try {
        $archive = [IO.Compression.ZipArchive]::new($archiveStream, [IO.Compression.ZipArchiveMode]::Create)
        foreach ($fileName in $FileNames) {
            $sourcePath = Join-Path $SourceDirectory $fileName
            $entry = $archive.CreateEntry(('jnew-windows/' + $fileName), [IO.Compression.CompressionLevel]::Optimal)
            $sourceStream = [IO.File]::OpenRead($sourcePath)
            try {
                $entryStream = $entry.Open()
                try { $sourceStream.CopyTo($entryStream) } finally { $entryStream.Dispose() }
            } finally { $sourceStream.Dispose() }
        }
    } finally {
        if ($null -ne $archive) { $archive.Dispose() } else { $archiveStream.Dispose() }
    }
}

$dist = Join-Path $root 'dist'
if (-not (Test-Path -LiteralPath $dist)) { [IO.Directory]::CreateDirectory($dist) | Out-Null }
Assert-NoReparsePath $dist -MustExist
if (([IO.File]::GetAttributes($dist) -band [IO.FileAttributes]::Directory) -eq 0) { throw "Package output is not a directory: $dist" }

$stageRoot = Join-Path $dist ('.windows-stage-' + [guid]::NewGuid().ToString('N'))
$windowsStage = Join-Path $stageRoot 'jnew-windows'
$productionSourcesDir = Join-Path $stageRoot 'production-sources'
$productionClasses = Join-Path $stageRoot 'production-classes'
$verifierClasses = Join-Path $stageRoot 'verifier-classes'
$expectedJar = Join-Path $stageRoot 'expected-jnew.jar'
$archiveJarCheck = Join-Path $stageRoot 'archive-jnew.jar'
$temporaryArchive = Join-Path $stageRoot 'package.zip'
$preserveStage = $false
$stageCreated = $false
$temporaryArchiveCreated = $false

try {
    New-Item -ItemType Directory -Path $stageRoot -ErrorAction Stop | Out-Null
    $stageCreated = $true
    foreach ($directory in @($windowsStage, $productionSourcesDir, $productionClasses, $verifierClasses)) {
        New-Item -ItemType Directory -Path $directory -ErrorAction Stop | Out-Null
        Assert-NoReparsePath $directory -MustExist
    }

    $sourceDirectory = Join-Path $root 'src'
    $launcherDirectory = Join-Path $root 'launcher-src'
    $manifestPath = Join-Path $root 'MANIFEST.MF'
    $verifierSource = Join-Path $root 'tools\JarArtifactVerifier.java'
    foreach ($path in @($sourceDirectory, $launcherDirectory, $manifestPath, $verifierSource)) {
        Assert-NoReparsePath $path -MustExist
    }
    if (([IO.File]::GetAttributes($sourceDirectory) -band [IO.FileAttributes]::Directory) -eq 0 -or
        ([IO.File]::GetAttributes($launcherDirectory) -band [IO.FileAttributes]::Directory) -eq 0) {
        throw 'Production source roots must be regular directories.'
    }

    & $javacCommand -Xlint:all -d $verifierClasses $verifierSource
    if ($LASTEXITCODE -ne 0) { throw "JAR verifier compilation failed with exit code $LASTEXITCODE." }
    $script:javaCommand = $javaCommand
    $script:verifierClasses = $verifierClasses

    $sourceTree = @(Get-ChildItem -LiteralPath $sourceDirectory -Force -Recurse)
    foreach ($item in $sourceTree) {
        Assert-NoReparsePath $item.FullName -MustExist
    }
    if (@($sourceTree | Where-Object { -not $_.PSIsContainer -and $_.Extension -ceq '.java' -and
        $_.DirectoryName -cne $sourceDirectory }).Count -gt 0) {
        throw 'Nested Java source files are not part of the production source layout.'
    }
    $productionSources = @(Get-ChildItem -LiteralPath $sourceDirectory -Filter '*.java' -File | Sort-Object Name)
    if ($productionSources.Count -eq 0) { throw 'No production Java sources were found.' }
    foreach ($source in $productionSources) {
        $relative = $source.FullName.Substring($sourceDirectory.Length + 1)
        $stagedSource = Join-Path $productionSourcesDir $relative
        $stagedParent = Split-Path -Parent $stagedSource
        [IO.Directory]::CreateDirectory($stagedParent) | Out-Null
        Copy-VerifiedInput $source.FullName $stagedSource
    }
    $resourceFiles = @($sourceTree | Where-Object { -not $_.PSIsContainer -and $_.Extension -cne '.java' } |
        Sort-Object FullName)

    $runtimeCheckSource = Join-Path $launcherDirectory 'RuntimeCheck.java'
    Copy-VerifiedInput $runtimeCheckSource (Join-Path $stageRoot 'RuntimeCheck.java')
    Copy-VerifiedInput $manifestPath (Join-Path $stageRoot 'MANIFEST.MF')
    $stagedManifest = Join-Path $stageRoot 'MANIFEST.MF'

    $stagedSources = @(Get-ChildItem -LiteralPath $productionSourcesDir -Filter '*.java' -File -Recurse |
        Sort-Object FullName | ForEach-Object FullName)
    & $javacCommand --release 17 -Xlint:all -d $productionClasses @stagedSources
    if ($LASTEXITCODE -ne 0) { throw "Production compilation failed with exit code $LASTEXITCODE." }
    & $javacCommand --release 8 -Xlint:all -cp $productionClasses -d $productionClasses (Join-Path $stageRoot 'RuntimeCheck.java')
    if ($LASTEXITCODE -ne 0) { throw "RuntimeCheck compilation failed with exit code $LASTEXITCODE." }
    foreach ($resource in $resourceFiles) {
        $relative = $resource.FullName.Substring($sourceDirectory.Length + 1)
        $destination = Join-Path $productionClasses $relative
        [IO.Directory]::CreateDirectory((Split-Path -Parent $destination)) | Out-Null
        Copy-VerifiedInput $resource.FullName $destination
    }

    & $jarCommand --create --file $expectedJar --manifest $stagedManifest -C $productionClasses .
    if ($LASTEXITCODE -ne 0) { throw "Expected JAR creation failed with exit code $LASTEXITCODE." }
    Invoke-Verifier @('verify-output', $expectedJar, $productionClasses, $stagedManifest)

    $jarInput = Join-Path $root 'jnew.jar'
    Copy-VerifiedInput $jarInput (Join-Path $windowsStage 'jnew.jar')
    Invoke-Verifier @('compare', $expectedJar, (Join-Path $windowsStage 'jnew.jar'))

    foreach ($file in @('jnew.bat', 'install.bat', 'uninstall.bat', 'windows-installer.ps1')) {
        Copy-VerifiedInput (Join-Path $root $file) (Join-Path $windowsStage $file)
    }
    $stagedNames = @(Get-ChildItem -LiteralPath $windowsStage -Force |
        ForEach-Object Name | Sort-Object -CaseSensitive)
    $expectedStagedNames = @('install.bat', 'jnew.bat', 'jnew.jar', 'uninstall.bat', 'windows-installer.ps1') |
        Sort-Object -CaseSensitive
    if (Compare-Object -ReferenceObject $expectedStagedNames -DifferenceObject $stagedNames -CaseSensitive) {
        throw 'Windows release staging contains missing or unexpected entries.'
    }
    foreach ($name in $expectedStagedNames) {
        $stagedPath = Join-Path $windowsStage $name
        Assert-NoReparsePath $stagedPath -MustExist
        if (([IO.File]::GetAttributes($stagedPath) -band [IO.FileAttributes]::Directory) -ne 0) {
            throw "Windows release staging contains a non-file input: $stagedPath"
        }
    }

    Assert-NoReparsePath $dist -MustExist
    Assert-NoReparsePath $stageRoot -MustExist
    Assert-NoReparsePath $windowsStage -MustExist
    if (Test-Path -LiteralPath $temporaryArchive) { throw "Temporary archive path unexpectedly exists: $temporaryArchive" }
    New-WindowsPackageArchive $windowsStage $temporaryArchive $expectedStagedNames
    $temporaryArchiveCreated = $true
    Assert-NoReparsePath $dist -MustExist
    Assert-NoReparsePath $temporaryArchive -MustExist
    Invoke-Verifier @('extract-entry', $temporaryArchive, 'jnew-windows/jnew.jar', $archiveJarCheck)
    Invoke-Verifier @('compare', $expectedJar, $archiveJarCheck)

    $windowsArchive = Join-Path $dist 'jnew-windows.zip'
    if (Test-Path -LiteralPath $windowsArchive) {
        Assert-NoReparsePath $windowsArchive -MustExist
        $attributes = [IO.File]::GetAttributes($windowsArchive)
        if (($attributes -band [IO.FileAttributes]::Directory) -ne 0) { throw "Refusing non-file package target: $windowsArchive" }
        $oldHash = (Get-FileHash -LiteralPath $windowsArchive -Algorithm SHA256).Hash
        $backup = Join-Path $dist ('.jnew-windows-backup-' + [guid]::NewGuid().ToString('N') + '.zip')
        $newHash = (Get-FileHash -LiteralPath $temporaryArchive -Algorithm SHA256).Hash
        [IO.File]::Replace($temporaryArchive, $windowsArchive, $backup)
        if ((Get-FileHash -LiteralPath $windowsArchive -Algorithm SHA256).Hash -cne $newHash) {
            try {
                if ((Get-FileHash -LiteralPath $backup -Algorithm SHA256).Hash -cne $oldHash) {
                    throw "Previous archive backup failed verification: $backup"
                }
                [IO.File]::Replace($backup, $windowsArchive, (Join-Path $dist ('.jnew-windows-rejected-' + [guid]::NewGuid().ToString('N') + '.zip')))
            } catch {
                $preserveStage = $true
                throw "Archive publication failed; recovery archive retained at $backup. $($_.Exception.Message)"
            }
            throw 'Published archive failed verification; the previous archive was restored.'
        }
        if ((Get-FileHash -LiteralPath $backup -Algorithm SHA256).Hash -cne $oldHash) {
            $preserveStage = $true
            throw "Previous archive backup changed and was preserved at $backup."
        }
        [IO.File]::Delete($backup)
    } else {
        [IO.File]::Move($temporaryArchive, $windowsArchive)
    }
    Write-Output "Created $windowsArchive"
    Write-Output 'Create the Linux archive on Linux with: sh ./package-linux.sh'
} finally {
    if (-not $preserveStage -and $stageCreated -and [IO.Directory]::Exists($stageRoot)) {
        try {
            Assert-NoReparsePath $stageRoot -MustExist
            $unsafeItem = Get-ChildItem -LiteralPath $stageRoot -Force -Recurse |
                Where-Object { ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 } | Select-Object -First 1
            if ($unsafeItem) { throw "Refusing cleanup because a reparse point appeared: $($unsafeItem.FullName)" }
            [IO.Directory]::Delete($stageRoot, $true)
        } catch {
            [Console]::Error.WriteLine("Preserved package staging directory: $stageRoot ($($_.Exception.Message))")
        }
    } elseif ($preserveStage) {
        [Console]::Error.WriteLine("Preserved package recovery directory: $stageRoot")
    }
    if ($preserveStage -and $temporaryArchiveCreated -and (Test-Path -LiteralPath $temporaryArchive)) {
        [Console]::Error.WriteLine("Preserved temporary archive for inspection: $temporaryArchive")
    }
}
