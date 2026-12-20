$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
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
if ($validCompilers.Count -eq 0) { throw 'A JDK 17 or newer javac is required; no compatible compiler was found on PATH or in JAVA_HOME.' }
$javacCommand = ($validCompilers | Sort-Object Major -Descending | Select-Object -First 1).Path
$jarCommand = Join-Path (Split-Path -Parent $javacCommand) 'jar.exe'
$javaCommand = Join-Path (Split-Path -Parent $javacCommand) 'java.exe'
if (-not (Test-Path -LiteralPath $jarCommand -PathType Leaf)) { throw "The selected JDK is missing its jar tool: $jarCommand" }
if (-not (Test-Path -LiteralPath $javaCommand -PathType Leaf)) { throw "The selected JDK is missing its java tool: $javaCommand" }

function Assert-NoReparsePath([string]$Path, [switch]$MustExist) {
    $full = [IO.Path]::GetFullPath($Path)
    $current = [IO.Path]::GetPathRoot($full)
    if (([IO.File]::GetAttributes($current) -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing reparse-point path root: $current"
    }
    $parts = @($full.Substring($current.Length).Split([IO.Path]::DirectorySeparatorChar, [StringSplitOptions]::RemoveEmptyEntries))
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

$root = [IO.Path]::GetFullPath($root)
Assert-NoReparsePath $root -MustExist
$buildRoot = Join-Path $root 'build'
if (Test-Path -LiteralPath $buildRoot) {
    $buildAttributes = [IO.File]::GetAttributes($buildRoot)
    if (($buildAttributes -band [IO.FileAttributes]::Directory) -eq 0 -or ($buildAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing an unsafe build directory: $buildRoot"
    }
} else {
    [IO.Directory]::CreateDirectory($buildRoot) | Out-Null
}
Assert-NoReparsePath $buildRoot -MustExist

$stageRoot = Join-Path $buildRoot ('.release-stage-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $stageRoot 'classes'
$verifierClasses = Join-Path $stageRoot 'verifier-classes'
$productionSourcesDir = Join-Path $stageRoot 'production-sources'
$candidateJar = Join-Path $stageRoot 'jnew.jar'
$publishedBackup = Join-Path $stageRoot 'previous-jnew.jar'
$preserveStage = $false
$stageCreated = $false

try {
    New-Item -ItemType Directory -Path $stageRoot -ErrorAction Stop | Out-Null
    $stageCreated = $true
    foreach ($directory in @($classes, $verifierClasses, $productionSourcesDir)) {
        New-Item -ItemType Directory -Path $directory -ErrorAction Stop | Out-Null
    }
    Assert-NoReparsePath $stageRoot -MustExist
    $sourceDirectory = Join-Path $root 'src'
    $launcherDirectory = Join-Path $root 'launcher-src'
    $toolsDirectory = Join-Path $root 'tools'
    $verifierSource = Join-Path $root 'tools\JarArtifactVerifier.java'
    $manifestPath = Join-Path $root 'MANIFEST.MF'
    foreach ($path in @($sourceDirectory, $launcherDirectory, $toolsDirectory, $verifierSource, $manifestPath)) {
        if (-not (Test-Path -LiteralPath $path)) { throw "Required production input is missing: $path" }
        if (([IO.File]::GetAttributes($path) -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse-point production input: $path" }
    }
    if (([IO.File]::GetAttributes($sourceDirectory) -band [IO.FileAttributes]::Directory) -eq 0 -or
        ([IO.File]::GetAttributes($launcherDirectory) -band [IO.FileAttributes]::Directory) -eq 0) {
        throw 'Production source roots must be regular directories.'
    }
    $sourceTree = @(Get-ChildItem -LiteralPath $sourceDirectory -Force -Recurse)
    foreach ($item in $sourceTree) {
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse point in production source tree: $($item.FullName)" }
    }
    & $javacCommand -Xlint:all -d $verifierClasses $verifierSource
    if ($LASTEXITCODE -ne 0) { throw "JAR verifier compilation failed with exit code $LASTEXITCODE." }
    if (@($sourceTree | Where-Object { -not $_.PSIsContainer -and $_.Extension -ceq '.java' -and
        $_.DirectoryName -cne $sourceDirectory }).Count -gt 0) {
        throw 'Nested Java source files are not part of the production source layout.'
    }
    $productionSources = @(Get-ChildItem -LiteralPath $sourceDirectory -Filter '*.java' -File | Sort-Object Name)
    if ($productionSources.Count -eq 0) { throw 'No production Java sources were found.' }
    foreach ($source in $productionSources) {
        $relative = $source.FullName.Substring($sourceDirectory.Length + 1)
        $stagedSource = Join-Path $productionSourcesDir $relative
        [IO.Directory]::CreateDirectory((Split-Path -Parent $stagedSource)) | Out-Null
        & $javaCommand -cp $verifierClasses JarArtifactVerifier copy-no-follow $source.FullName $stagedSource
        if ($LASTEXITCODE -ne 0) { throw "Could not safely stage production source: $($source.FullName)" }
    }
    $runtimeCheckSource = Join-Path $launcherDirectory 'RuntimeCheck.java'
    $stagedRuntimeCheck = Join-Path $stageRoot 'RuntimeCheck.java'
    $stagedManifest = Join-Path $stageRoot 'MANIFEST.MF'
    & $javaCommand -cp $verifierClasses JarArtifactVerifier copy-no-follow $runtimeCheckSource $stagedRuntimeCheck
    if ($LASTEXITCODE -ne 0) { throw 'Could not safely stage RuntimeCheck.java.' }
    & $javaCommand -cp $verifierClasses JarArtifactVerifier copy-no-follow $manifestPath $stagedManifest
    if ($LASTEXITCODE -ne 0) { throw 'Could not safely stage MANIFEST.MF.' }
    $resourceFiles = @($sourceTree | Where-Object { -not $_.PSIsContainer -and $_.Extension -cne '.java' } |
        Sort-Object FullName)
    foreach ($resource in $resourceFiles) {
        $relative = $resource.FullName.Substring($sourceDirectory.Length + 1)
        $destination = Join-Path $classes $relative
        [IO.Directory]::CreateDirectory((Split-Path -Parent $destination)) | Out-Null
        & $javaCommand -cp $verifierClasses JarArtifactVerifier copy-no-follow $resource.FullName $destination
        if ($LASTEXITCODE -ne 0) { throw "Could not safely stage production resource: $($resource.FullName)" }
    }

    $stagedSources = @(Get-ChildItem -LiteralPath $productionSourcesDir -Filter '*.java' -File -Recurse |
        Sort-Object FullName | ForEach-Object FullName)
    & $javacCommand --release 17 -Xlint:all -d $classes @stagedSources
    if ($LASTEXITCODE -ne 0) { throw "Production compilation failed with exit code $LASTEXITCODE." }
    & $javacCommand --release 8 -Xlint:all -cp $classes -d $classes $stagedRuntimeCheck
    if ($LASTEXITCODE -ne 0) { throw "RuntimeCheck compilation failed with exit code $LASTEXITCODE." }

    $expectedClasses = @(Get-ChildItem -LiteralPath $classes -Filter '*.class' -File -Recurse |
        ForEach-Object { $_.FullName.Substring($classes.Length + 1).Replace('\', '/') } |
        Sort-Object -CaseSensitive)
    if ($expectedClasses.Count -eq 0 -or ($expectedClasses | Where-Object { $_ -match '(^|/)(tests?/|.*RegressionChecks.*\.class$)' })) {
        throw 'The clean production output is empty or contains regression-test classes.'
    }

    & $jarCommand --create --file $candidateJar --manifest $stagedManifest -C $classes .
    if ($LASTEXITCODE -ne 0) { throw "JAR creation failed with exit code $LASTEXITCODE." }
    & $javaCommand -cp $verifierClasses JarArtifactVerifier verify-output $candidateJar $classes $stagedManifest
    if ($LASTEXITCODE -ne 0) { throw "Complete JAR content verification failed with exit code $LASTEXITCODE." }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($candidateJar)
    try {
        $actualClasses = @($archive.Entries | Where-Object { $_.FullName.EndsWith('.class', [StringComparison]::Ordinal) } |
            ForEach-Object FullName | Sort-Object -CaseSensitive)
        if (Compare-Object -ReferenceObject $expectedClasses -DifferenceObject $actualClasses -CaseSensitive) {
            throw 'The candidate JAR class inventory does not match the clean production output.'
        }
        if ($actualClasses -contains 'InstallationCommandRegressionChecks.class') {
            throw 'The candidate JAR contains regression-test classes.'
        }
        $manifestEntry = $archive.GetEntry('META-INF/MANIFEST.MF')
        if ($null -eq $manifestEntry) { throw 'The candidate JAR has no manifest.' }
        $reader = [IO.StreamReader]::new($manifestEntry.Open())
        try { $manifestText = $reader.ReadToEnd() } finally { $reader.Dispose() }
        if ($manifestText -notmatch '(?m)^Main-Class: RuntimeCheck\r?$') {
            throw 'The candidate JAR must declare Main-Class: RuntimeCheck.'
        }
    } finally {
        $archive.Dispose()
    }

    $jarPath = Join-Path $root 'jnew.jar'
    $candidateHash = (Get-FileHash -LiteralPath $candidateJar -Algorithm SHA256).Hash
    if (Test-Path -LiteralPath $jarPath) {
        $jarAttributes = [IO.File]::GetAttributes($jarPath)
        if (($jarAttributes -band [IO.FileAttributes]::Directory) -ne 0 -or ($jarAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
            throw "Refusing an unsafe JAR target: $jarPath"
        }
        [IO.File]::Replace($candidateJar, $jarPath, $publishedBackup)
        if ((Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash -cne $candidateHash) {
            try {
                [IO.File]::Replace($publishedBackup, $jarPath, (Join-Path $stageRoot 'rejected-jnew.jar'))
            } catch {
                $preserveStage = $true
                throw "Published JAR verification failed; previous JAR retained at $publishedBackup. $($_.Exception.Message)"
            }
            throw 'Published JAR verification failed; the previous JAR was restored.'
        }
        [IO.File]::Delete($publishedBackup)
    } else {
        [IO.File]::Move($candidateJar, $jarPath)
    }
    Write-Output "Built production-only JAR: $jarPath"
    Write-Output "Production class count: $($expectedClasses.Count)"
} finally {
    if (-not $preserveStage -and $stageCreated -and [IO.Directory]::Exists($stageRoot)) {
        try {
            Assert-NoReparsePath $stageRoot -MustExist
            $unsafeItem = Get-ChildItem -LiteralPath $stageRoot -Force -Recurse |
                Where-Object { ($_.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 } | Select-Object -First 1
            if ($unsafeItem) { throw "Refusing cleanup because a reparse point appeared: $($unsafeItem.FullName)" }
            [IO.Directory]::Delete($stageRoot, $true)
        } catch {
            [Console]::Error.WriteLine("Preserved build staging directory: $stageRoot ($($_.Exception.Message))")
        }
    } elseif ($preserveStage) {
        [Console]::Error.WriteLine("Preserved build recovery directory: $stageRoot")
    }
}
