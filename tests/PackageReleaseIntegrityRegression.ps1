$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$jdkCandidates = @(Get-Command javac -All -CommandType Application | ForEach-Object Source)
if ($env:JAVA_HOME) {
    $javaHomeCompiler = Join-Path $env:JAVA_HOME 'bin\javac.exe'
    if (Test-Path -LiteralPath $javaHomeCompiler -PathType Leaf) { $jdkCandidates += $javaHomeCompiler }
}
$jdkCandidates = @(
    foreach ($candidate in ($jdkCandidates | Select-Object -Unique)) {
        $version = (& $candidate -version 2>&1 | Out-String)
        $match = [regex]::Match($version, '(?m)\bjavac\s+(\d+)')
        if ($match.Success -and [int]$match.Groups[1].Value -ge 17) {
            [pscustomobject]@{ Path = $candidate; Major = [int]$match.Groups[1].Value }
        }
    }
)
if ($jdkCandidates.Count -eq 0) { throw 'A JDK 17 or newer is required for packaging regressions.' }
$jdkCommand = ($jdkCandidates | Sort-Object Major -Descending | Select-Object -First 1).Path
$jdkBin = Split-Path -Parent $jdkCommand
$jarCommand = Join-Path $jdkBin 'jar.exe'
$javaCommand = Join-Path $jdkBin 'java.exe'
$testRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew package regression-' + [guid]::NewGuid().ToString('N'))
$fixture = Join-Path $testRoot 'repo'
$passed = 0
$skipped = 0

function Assert-PackageCase([string]$Name, [bool]$Condition, [string]$Details = '') {
    if (-not $Condition) { throw "FAIL: $Name $Details" }
    $script:passed++
    Write-Output "PASS: $Name"
}

function Get-ArchiveHash {
    (Get-FileHash -LiteralPath (Join-Path $script:fixture 'dist\jnew-windows.zip') -Algorithm SHA256).Hash
}

function Invoke-PackageExpectFailure([string]$Name, [string]$ExpectedArchiveHash) {
    $failed = $false
    try { & (Join-Path $script:fixture 'package-release.ps1') | Out-Null } catch { $failed = $true }
    Assert-PackageCase $Name ($failed -and (Get-ArchiveHash) -ceq $ExpectedArchiveHash)
}

function New-MutatedJar([string]$Mutation) {
    $work = Join-Path $script:testRoot ('mutation-' + [guid]::NewGuid().ToString('N'))
    [IO.Directory]::CreateDirectory($work) | Out-Null
    Push-Location $work
    try {
        & $script:jarCommand xf (Join-Path $script:testRoot 'baseline.jar')
        if ($LASTEXITCODE -ne 0) { throw 'Could not extract baseline JAR for a regression.' }
    } finally { Pop-Location }

    switch ($Mutation) {
        'class' {
            $stream = [IO.File]::Open((Join-Path $work 'Main.class'), [IO.FileMode]::Append, [IO.FileAccess]::Write, [IO.FileShare]::None)
            try { $stream.WriteByte(1) } finally { $stream.Dispose() }
        }
        'resource' {
            [IO.File]::WriteAllText((Join-Path $work 'resources\config\default.properties'), "mode=modified`n", [Text.Encoding]::ASCII)
        }
        'missing' { [IO.File]::Delete((Join-Path $work 'Main.class')) }
        'resource-extra' { [IO.File]::WriteAllText((Join-Path $work 'rogue.properties'), 'unexpected', [Text.Encoding]::ASCII) }
        'test-entry' { [IO.File]::WriteAllText((Join-Path $work 'InstallationCommandRegressionChecks.class'), 'not a production class', [Text.Encoding]::ASCII) }
        default { throw "Unknown JAR mutation: $Mutation" }
    }
    & $script:jarCommand --create --file (Join-Path $script:fixture 'jnew.jar') --manifest (Join-Path $script:fixture 'MANIFEST.MF') -C $work .
    if ($LASTEXITCODE -ne 0) { throw "Could not create mutated JAR for $Mutation." }
}

try {
    [IO.Directory]::CreateDirectory($fixture) | Out-Null
    foreach ($directory in @('src', 'launcher-src', 'tools')) {
        Copy-Item -LiteralPath (Join-Path $repository $directory) -Destination $fixture -Recurse
    }
    foreach ($file in @('build-release.ps1', 'package-release.ps1', 'jnew.jar', 'MANIFEST.MF',
        'jnew.bat', 'install.bat', 'uninstall.bat', 'windows-installer.ps1')) {
        Copy-Item -LiteralPath (Join-Path $repository $file) -Destination $fixture
    }
    $resource = Join-Path $fixture 'src\resources\config\default.properties'
    [IO.Directory]::CreateDirectory((Split-Path -Parent $resource)) | Out-Null
    [IO.File]::WriteAllText($resource, "mode=release`n", [Text.Encoding]::ASCII)

    & (Join-Path $fixture 'build-release.ps1')
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Fixture production build failed.' }
    & (Join-Path $fixture 'package-release.ps1')
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { throw 'Could not create baseline Windows package.' }
    $baselineJar = Join-Path $testRoot 'baseline.jar'
    [IO.File]::Copy((Join-Path $fixture 'jnew.jar'), $baselineJar)
    $baselineArchiveHash = Get-ArchiveHash
    Assert-PackageCase 'Baseline package embeds the freshly built JAR' ($baselineArchiveHash.Length -eq 64)

    foreach ($mutation in @('class', 'resource', 'missing', 'resource-extra', 'test-entry')) {
        [IO.File]::Copy($baselineJar, (Join-Path $fixture 'jnew.jar'), $true)
        New-MutatedJar $mutation
        $label = switch ($mutation) {
            'class' { 'Modified class bytes with unchanged inventory are rejected' }
            'resource' { 'Modified production resource bytes are rejected' }
            'missing' { 'Missing production class entry is rejected' }
            'resource-extra' { 'Unexpected resource entry is rejected' }
            'test-entry' { 'Unexpected regression-test class entry is rejected' }
        }
        Invoke-PackageExpectFailure $label $baselineArchiveHash
    }

    [IO.File]::Copy($baselineJar, (Join-Path $fixture 'jnew.jar'), $true)
    $replacementJar = Join-Path $testRoot 'replacement.jar'
    [IO.File]::WriteAllText($replacementJar, 'not a jar', [Text.Encoding]::ASCII)
    $global:JnewPackageReplaceInput = $true
    $global:JnewPackageRootJar = Join-Path $fixture 'jnew.jar'
    $global:JnewPackageReplacementJar = $replacementJar
    function global:Compress-Archive {
        [CmdletBinding()]
        param([string[]]$Path, [string]$DestinationPath)
        if ($global:JnewPackageReplaceInput) {
            [IO.File]::Copy($global:JnewPackageReplacementJar, $global:JnewPackageRootJar, $true)
            $global:JnewPackageReplaceInput = $false
        }
        Microsoft.PowerShell.Archive\Compress-Archive -Path $Path -DestinationPath $DestinationPath
    }
    try {
        & (Join-Path $fixture 'package-release.ps1')
    } finally {
        Remove-Item Function:\global:Compress-Archive -ErrorAction SilentlyContinue
        $global:JnewPackageReplaceInput = $false
        [IO.File]::Copy($baselineJar, (Join-Path $fixture 'jnew.jar'), $true)
    }
    $zip = [IO.Compression.ZipFile]::OpenRead((Join-Path $fixture 'dist\jnew-windows.zip'))
    try {
        $entry = $zip.GetEntry('jnew-windows/jnew.jar')
        $entryStream = $entry.Open()
        try {
            $digest = [Security.Cryptography.SHA256]::Create()
            try { $archivedHash = [Convert]::ToHexString($digest.ComputeHash($entryStream)) } finally { $digest.Dispose() }
        } finally { $entryStream.Dispose() }
    } finally { $zip.Dispose() }
    $expectedHash = (Get-FileHash -LiteralPath $baselineJar -Algorithm SHA256).Hash
    Assert-PackageCase 'Replacing the source JAR after validation leaves the verified staged JAR in the archive' `
        ($archivedHash -ceq $expectedHash)
    $baselineArchiveHash = Get-ArchiveHash

    $savedSource = Join-Path $testRoot 'src-saved'
    $outsideSource = Join-Path $testRoot 'outside-source'
    [IO.Directory]::Move((Join-Path $fixture 'src'), $savedSource)
    [IO.Directory]::CreateDirectory($outsideSource) | Out-Null
    $junctionOutput = & cmd.exe /d /c ('mklink /J "' + (Join-Path $fixture 'src') + '" "' + $outsideSource + '"') 2>&1
    if ($LASTEXITCODE -eq 0) {
        Invoke-PackageExpectFailure 'Junctioned production source input is rejected' $baselineArchiveHash
        [IO.Directory]::Delete((Join-Path $fixture 'src'), $false)
    } else {
        $skipped++
        Write-Output 'SKIP: Junctioned source input (junction creation unavailable)'
    }
    [IO.Directory]::Move($savedSource, (Join-Path $fixture 'src'))

    $savedDist = Join-Path $testRoot 'dist-saved'
    $outsideDist = Join-Path $testRoot 'outside-dist'
    [IO.Directory]::Move((Join-Path $fixture 'dist'), $savedDist)
    [IO.Directory]::CreateDirectory($outsideDist) | Out-Null
    $sentinel = Join-Path $outsideDist 'sentinel.zip'
    [IO.File]::WriteAllText($sentinel, 'preserve', [Text.Encoding]::ASCII)
    $sentinelHash = (Get-FileHash -LiteralPath $sentinel -Algorithm SHA256).Hash
    $junctionOutput = & cmd.exe /d /c ('mklink /J "' + (Join-Path $fixture 'dist') + '" "' + $outsideDist + '"') 2>&1
    if ($LASTEXITCODE -eq 0) {
        $failed = $false
        try { & (Join-Path $fixture 'package-release.ps1') | Out-Null } catch { $failed = $true }
        Assert-PackageCase 'Junctioned package output directory is rejected' `
            ($failed -and (Get-FileHash -LiteralPath $sentinel -Algorithm SHA256).Hash -ceq $sentinelHash)
        Assert-PackageCase 'Junction target remains untouched' ((Get-FileHash -LiteralPath $sentinel -Algorithm SHA256).Hash -ceq $sentinelHash)
        [IO.Directory]::Delete((Join-Path $fixture 'dist'), $false)
    } else {
        $skipped++
        Write-Output 'SKIP: Junctioned package output (junction creation unavailable)'
    }
    [IO.Directory]::Move($savedDist, (Join-Path $fixture 'dist'))

    $symbolicLinkTarget = Join-Path $testRoot 'jnew-target.jar'
    [IO.File]::Copy($baselineJar, $symbolicLinkTarget)
    $rootJar = Join-Path $fixture 'jnew.jar'
    $savedJar = Join-Path $testRoot 'jnew-saved.jar'
    [IO.File]::Move($rootJar, $savedJar)
    $symbolicLinkCreated = $false
    try {
        New-Item -ItemType SymbolicLink -Path $rootJar -Target $symbolicLinkTarget -ErrorAction Stop | Out-Null
        $symbolicLinkCreated = $true
    } catch {
        $skipped++
        Write-Output 'SKIP: File symlink input (symbolic-link creation unavailable)'
    }
    if ($symbolicLinkCreated) {
        try {
        Invoke-PackageExpectFailure 'Reparse-point JAR input is rejected' $baselineArchiveHash
        } finally { Remove-Item -LiteralPath $rootJar -Force }
    }
    [IO.File]::Move($savedJar, $rootJar)

    Write-Output "RESULT: $passed Windows package integrity checks passed; $skipped skipped"
} finally {
    Remove-Item Function:\global:Compress-Archive -ErrorAction SilentlyContinue
    Remove-Variable JnewPackageReplaceInput, JnewPackageRootJar, JnewPackageReplacementJar -Scope Global -ErrorAction SilentlyContinue
    if ([IO.Directory]::Exists($testRoot)) {
        foreach ($path in @((Join-Path $fixture 'src'), (Join-Path $fixture 'dist'))) {
            if (Test-Path -LiteralPath $path) {
                $attributes = [IO.File]::GetAttributes($path)
                if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 -and
                    ($attributes -band [IO.FileAttributes]::Directory) -ne 0) {
                    [IO.Directory]::Delete($path, $false)
                }
            }
        }
        $testJarPath = Join-Path $fixture 'jnew.jar'
        if (Test-Path -LiteralPath $testJarPath) {
            $jarAttributes = [IO.File]::GetAttributes($testJarPath)
            if (($jarAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { Remove-Item -LiteralPath $testJarPath -Force }
        }
        $attributes = [IO.File]::GetAttributes($testRoot)
        if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing to remove a reparse-point test directory: $testRoot"
        }
        [IO.Directory]::Delete($testRoot, $true)
    }
}
