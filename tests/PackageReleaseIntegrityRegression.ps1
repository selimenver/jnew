$ErrorActionPreference = 'Stop'
$repository = Split-Path -Parent $PSScriptRoot
$jdkCandidatePaths = [Collections.Generic.List[string]]::new()
$javaHomeCompiler = $null
if ($env:JAVA_HOME) {
    $javaHomeCompiler = Join-Path $env:JAVA_HOME 'bin\javac.exe'
    if (Test-Path -LiteralPath $javaHomeCompiler -PathType Leaf) { $jdkCandidatePaths.Add($javaHomeCompiler) }
}
$pathCompilers = @(Get-Command javac -All -CommandType Application -ErrorAction SilentlyContinue)
foreach ($pathCompiler in $pathCompilers) { $jdkCandidatePaths.Add($pathCompiler.Source) }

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

$jdkCandidates = @(
    foreach ($candidate in ($jdkCandidatePaths | Select-Object -Unique)) {
        try { $version = Get-CompilerVersionOutput $candidate } catch { continue }
        $match = [regex]::Match($version, '(?m)\bjavac\s+(\d+)')
        if ($match.Success -and [int]$match.Groups[1].Value -ge 17) {
            $isJavaHome = $javaHomeCompiler -and [string]::Equals(
                [IO.Path]::GetFullPath($candidate),
                [IO.Path]::GetFullPath($javaHomeCompiler),
                [StringComparison]::OrdinalIgnoreCase)
            [pscustomobject]@{
                Path = $candidate
                Major = [int]$match.Groups[1].Value
                IsJavaHome = [bool]$isJavaHome
            }
        }
    }
)
if ($jdkCandidates.Count -eq 0) { throw 'A JDK 17 or newer is required for packaging regressions.' }
$jdkCommand = ($jdkCandidates | Sort-Object @{ Expression = 'Major'; Descending = $true }, @{ Expression = 'IsJavaHome'; Descending = $true } | Select-Object -First 1).Path
$jdkBin = Split-Path -Parent $jdkCommand
$jarCommand = Join-Path $jdkBin 'jar.exe'
$javaCommand = Join-Path $jdkBin 'java.exe'
$testRoot = Join-Path ([IO.Path]::GetTempPath()) ('jnew package regression-' + [guid]::NewGuid().ToString('N'))
$fixture = Join-Path $testRoot 'repo'
$passed = 0
$skipped = 0
$packageInjectionVariables = @(
    'JnewPackageReplaceInput', 'JnewPackageRootJar', 'JnewPackageReplacementJar',
    'JnewPackageMutateStagedJar', 'JnewPackageStageMutationApplied')
$originalPackageInjectionState = @{}
foreach ($name in $packageInjectionVariables) {
    $existingVariable = Get-Variable -Scope Global -Name $name -ErrorAction SilentlyContinue
    $originalPackageInjectionState[$name] = if ($null -eq $existingVariable) {
        [pscustomobject]@{ Exists = $false; Value = $null }
    } else {
        [pscustomobject]@{ Exists = $true; Value = $existingVariable.Value }
    }
}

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
    $zip = [IO.Compression.ZipFile]::OpenRead((Join-Path $fixture 'dist\jnew-windows.zip'))
    try { $archiveEntries = @($zip.Entries | ForEach-Object FullName | Sort-Object -CaseSensitive) } finally { $zip.Dispose() }
    $expectedArchiveEntries = @('jnew-windows/install.bat', 'jnew-windows/jnew.bat', 'jnew-windows/jnew.jar',
        'jnew-windows/uninstall.bat', 'jnew-windows/windows-installer.ps1') | Sort-Object -CaseSensitive
    Assert-PackageCase 'Windows archive contains only standard forward-slash package entries' `
        (-not (Compare-Object -ReferenceObject $expectedArchiveEntries -DifferenceObject $archiveEntries -CaseSensitive))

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
    $packageScriptPath = Join-Path $fixture 'package-release.ps1'
    $originalPackageScript = [IO.File]::ReadAllBytes($packageScriptPath)
    $packageScriptText = [Text.Encoding]::UTF8.GetString($originalPackageScript)
    $archiveCall = '    New-WindowsPackageArchive $windowsStage $temporaryArchive $expectedStagedNames'
    $archiveCallCount = [regex]::Matches($packageScriptText, [regex]::Escape($archiveCall)).Count
    if ($archiveCallCount -ne 1) {
        throw "Expected exactly one package archive creation call before source-replacement hook insertion, found $archiveCallCount; fixture script was not modified."
    }
    $archiveHook = @(
        '    if ($global:JnewPackageReplaceInput) {'
        '        [IO.File]::Copy($global:JnewPackageReplacementJar, $global:JnewPackageRootJar, $true)'
        '        $global:JnewPackageReplaceInput = $false'
        '    }'
        $archiveCall
    ) -join "`r`n"
    [IO.File]::WriteAllText($packageScriptPath, $packageScriptText.Replace($archiveCall, $archiveHook), [Text.UTF8Encoding]::new($false))
    try {
        & (Join-Path $fixture 'package-release.ps1')
    } finally {
        [IO.File]::WriteAllBytes($packageScriptPath, $originalPackageScript)
        $global:JnewPackageReplaceInput = $false
        [IO.File]::Copy($baselineJar, (Join-Path $fixture 'jnew.jar'), $true)
    }
    $zip = [IO.Compression.ZipFile]::OpenRead((Join-Path $fixture 'dist\jnew-windows.zip'))
    try {
        $entry = $zip.GetEntry('jnew-windows/jnew.jar')
        $entryStream = $entry.Open()
        try {
            $digest = [Security.Cryptography.SHA256]::Create()
            try { $archivedHash = [BitConverter]::ToString($digest.ComputeHash($entryStream)).Replace('-', '') } finally { $digest.Dispose() }
        } finally { $entryStream.Dispose() }
    } finally { $zip.Dispose() }
    $expectedHash = (Get-FileHash -LiteralPath $baselineJar -Algorithm SHA256).Hash
    Assert-PackageCase 'Replacing the source JAR after validation leaves the verified staged JAR in the archive' `
        ($archivedHash -ceq $expectedHash)
    $baselineArchiveHash = Get-ArchiveHash

    $distPath = Join-Path $fixture 'dist'
    $distEntriesBeforeStagedMutation = @(Get-ChildItem -LiteralPath $distPath -Force | ForEach-Object Name | Sort-Object -CaseSensitive)
    $global:JnewPackageMutateStagedJar = $true
    $global:JnewPackageStageMutationApplied = $false
    $packageScriptText = [Text.Encoding]::UTF8.GetString([IO.File]::ReadAllBytes($packageScriptPath))
    $archiveCallCount = [regex]::Matches($packageScriptText, [regex]::Escape($archiveCall)).Count
    if ($archiveCallCount -ne 1) {
        throw "Expected exactly one package archive creation call before staged-JAR hook insertion, found $archiveCallCount; fixture script was not modified."
    }
    $stageArchiveHook = @(
        '    if ($global:JnewPackageMutateStagedJar) {'
        '        [IO.File]::WriteAllText((Join-Path $windowsStage ''jnew.jar''), ''modified staged payload'', [Text.Encoding]::ASCII)'
        '        $global:JnewPackageStageMutationApplied = $true'
        '        $global:JnewPackageMutateStagedJar = $false'
        '    }'
        $archiveCall
    ) -join "`r`n"
    [IO.File]::WriteAllText($packageScriptPath, $packageScriptText.Replace($archiveCall, $stageArchiveHook), [Text.UTF8Encoding]::new($false))
    $stagedMutationFailure = $null
    try {
        try { & (Join-Path $fixture 'package-release.ps1') | Out-Null } catch { $stagedMutationFailure = $_ }
    } finally {
        try { [IO.File]::WriteAllBytes($packageScriptPath, $originalPackageScript) } finally {
            $stagedMutationApplied = $global:JnewPackageStageMutationApplied
            $global:JnewPackageMutateStagedJar = $false
            $global:JnewPackageStageMutationApplied = $false
        }
    }
    Assert-PackageCase 'Replacing the staged JAR after its initial verification is detected' `
        ($stagedMutationApplied -and $null -ne $stagedMutationFailure -and
            $stagedMutationFailure.Exception.Message.Contains('JAR artifact verification failed'))
    $distEntriesAfterStagedMutation = @(Get-ChildItem -LiteralPath $distPath -Force | ForEach-Object Name | Sort-Object -CaseSensitive)
    Assert-PackageCase 'Staged JAR tampering neither publishes an invalid archive nor leaves temporary package files' `
        ((Get-ArchiveHash) -ceq $baselineArchiveHash -and
            -not (Compare-Object -ReferenceObject $distEntriesBeforeStagedMutation -DifferenceObject $distEntriesAfterStagedMutation -CaseSensitive) -and
            @(Get-ChildItem -LiteralPath $distPath -Directory -Filter '.windows-stage-*').Count -eq 0)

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
    foreach ($name in $packageInjectionVariables) {
        $state = $originalPackageInjectionState[$name]
        if ($state.Exists) { Set-Variable -Scope Global -Name $name -Value $state.Value }
        else { Remove-Variable -Scope Global -Name $name -ErrorAction SilentlyContinue }
    }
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
