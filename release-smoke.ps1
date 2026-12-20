$ErrorActionPreference = 'Stop'
$jarPath = (Resolve-Path '.\jnew.jar').Path
$javaPath = (Get-Command java).Source
$versionSourcePath = Join-Path $PSScriptRoot 'src\CommandParser.java'
if (-not (Test-Path -LiteralPath $versionSourcePath -PathType Leaf)) { throw "Application version source is missing: $versionSourcePath" }
$versionSourceAttributes = [IO.File]::GetAttributes($versionSourcePath)
if (($versionSourceAttributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw "Refusing reparse-point version source: $versionSourcePath" }
$versionMatch = [regex]::Match([IO.File]::ReadAllText($versionSourcePath), '(?m)^\s*private\s+static\s+final\s+String\s+VERSION\s*=\s*"(?<version>[^"\r\n]+)"\s*;')
if (-not $versionMatch.Success) { throw "Could not read the declared application version from $versionSourcePath" }
$expectedVersion = 'jnew ' + $versionMatch.Groups['version'].Value
$tempParent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd([IO.Path]::DirectorySeparatorChar)
$root = Join-Path $tempParent ('jnew-release-' + [guid]::NewGuid().ToString('N'))
$ownerToken = [guid]::NewGuid().ToString('N')
if (Test-Path -LiteralPath $root) { throw 'Unexpected collision for the smoke-test temporary directory.' }
New-Item -ItemType Directory -Path $root -ErrorAction Stop | Out-Null
$ownerMarker = Join-Path $root '.jnew-smoke-owner'
$markerBytes = [Text.Encoding]::UTF8.GetBytes($ownerToken)
$markerStream = [IO.File]::Open($ownerMarker, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
try { $markerStream.Write($markerBytes, 0, $markerBytes.Length) } finally { $markerStream.Dispose() }
$passed = 0
$skipped = 0
$deferSmokeTreeCleanup = $false

function Remove-OwnedSmokeTree {
    if (-not (Test-Path -LiteralPath $script:root)) { return }
    if ($script:deferSmokeTreeCleanup) {
        Write-Warning "Leaving smoke-test tree in place because a child process may still be using it: $script:root"
        return
    }
    $full = [IO.Path]::GetFullPath($script:root)
    $parent = [IO.Directory]::GetParent($full).FullName.TrimEnd([IO.Path]::DirectorySeparatorChar)
    $validParent = $parent.Equals($script:tempParent, [StringComparison]::OrdinalIgnoreCase)
    $validName = [IO.Path]::GetFileName($full).StartsWith('jnew-release-', [StringComparison]::Ordinal)
    if (-not $validParent -or -not $validName) {
        throw "Refusing to remove an unexpected temp path: $full"
    }
    $attributes = [IO.File]::GetAttributes($full)
    if (($attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw 'Refusing to recursively remove a reparse-point temp root.' }
    $hasOwnerMarker = Test-Path -LiteralPath $script:ownerMarker -PathType Leaf
    $ownsDirectory = $false
    if ($hasOwnerMarker) {
        $markerAttributes = [IO.File]::GetAttributes($script:ownerMarker)
        if (($markerAttributes -band [IO.FileAttributes]::ReparsePoint) -eq 0) {
            $ownsDirectory = ([IO.File]::ReadAllText($script:ownerMarker) -ceq $script:ownerToken)
        }
    }
    if (-not $ownsDirectory) {
        throw 'Refusing to remove a temp directory not owned by this smoke-test run.'
    }
    $pending = [Collections.Generic.Stack[IO.DirectoryInfo]]::new()
    $pending.Push([IO.DirectoryInfo]::new($full))
    while ($pending.Count -gt 0) {
        $directory = $pending.Pop()
        foreach ($item in $directory.EnumerateFileSystemInfos()) {
            if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw "Refusing cleanup because a reparse point remains in the test tree: $($item.FullName)"
            }
            if (($item.Attributes -band [IO.FileAttributes]::Directory) -ne 0) { $pending.Push([IO.DirectoryInfo]$item) }
        }
    }
    [IO.Directory]::Delete($full, $true)
}

function Invoke-Jnew([string]$cwd, [string[]]$arguments) {
    Push-Location $cwd
    try {
        $result = Invoke-CapturedArgumentList $script:javaPath (@('-jar', $script:jarPath) + $arguments)
        return [pscustomobject]@{ Code = $result.Code; Text = $result.Text }
    } finally { Pop-Location }
}

function ConvertTo-WindowsCommandLineArgument([string]$argument) {
    $builder = [Text.StringBuilder]::new()
    [void]$builder.Append('"')
    $backslashes = 0
    foreach ($character in $argument.ToCharArray()) {
        if ($character -eq '\') {
            $backslashes++
            continue
        }
        if ($character -eq '"') {
            [void]$builder.Append(('\' * (($backslashes * 2) + 1)))
            [void]$builder.Append('"')
        } else {
            if ($backslashes -gt 0) { [void]$builder.Append(('\' * $backslashes)) }
            [void]$builder.Append($character)
        }
        $backslashes = 0
    }
    if ($backslashes -gt 0) { [void]$builder.Append(('\' * ($backslashes * 2))) }
    [void]$builder.Append('"')
    return $builder.ToString()
}

function Invoke-CapturedArgumentList([string]$executable, [string[]]$arguments) {
    $commandLine = ($arguments | ForEach-Object { ConvertTo-WindowsCommandLineArgument $_ }) -join ' '
    return Invoke-CapturedProcess $executable $commandLine
}

function Invoke-CapturedProcess([string]$executable, [string]$arguments) {
    $startInfo = [Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $executable
    $startInfo.Arguments = $arguments
    $startInfo.WorkingDirectory = (Get-Location).ProviderPath
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true

    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    try {
        if (-not $process.Start()) { throw "Could not start process: $executable" }
        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()
        $process.WaitForExit()
        $stdout = $stdoutTask.GetAwaiter().GetResult()
        $stderr = $stderrTask.GetAwaiter().GetResult()
        return [pscustomobject]@{
            Code = $process.ExitCode
            Stdout = $stdout
            Stderr = $stderr
            Text = $stdout + "`n" + $stderr
        }
    } finally { $process.Dispose() }
}

function Assert-Case([string]$name, [bool]$condition, [string]$details = '') {
    if (-not $condition) { throw "FAIL: $name $details" }
    $script:passed++
    Write-Output "PASS: $name"
}

try {
    $r = Invoke-Jnew $root @('--version'); Assert-Case 'version' ($r.Code -eq 0 -and $r.Text.Contains($script:expectedVersion)) $r.Text
    $modernJarResult = Invoke-CapturedArgumentList $javaPath @('-jar', $jarPath, '--version')
    Assert-Case 'Actual JAR runs on the selected Java 17+ runtime' ($modernJarResult.Code -eq 0 -and $modernJarResult.Text.Contains($script:expectedVersion)) $modernJarResult.Text
    $adoptiumRoot = Join-Path $env:ProgramFiles 'Eclipse Adoptium'
    $java8Executable = $null
    if (Test-Path -LiteralPath $adoptiumRoot) {
        $java8Home = Get-ChildItem -LiteralPath $adoptiumRoot -Directory | Where-Object Name -Like 'jre-8*' | Select-Object -First 1 -ExpandProperty FullName
        if ($java8Home) { $java8Executable = Join-Path $java8Home 'bin\java.exe' }
    }
    if ($java8Executable -and (Test-Path -LiteralPath $java8Executable -PathType Leaf)) {
        $java8Result = Invoke-CapturedArgumentList $java8Executable @('-jar', $jarPath, '--version')
        Assert-Case 'Actual JAR gives the Java 17+ diagnostic on Java 8' ($java8Result.Code -ne 0 -and $java8Result.Text.Contains('requires Java 17 or newer') -and $java8Result.Text.Contains('selected runtime is Java 8') -and -not $java8Result.Text.Contains('UnsupportedClassVersionError')) "exit=$($java8Result.Code)`nstdout:`n$($java8Result.Stdout)`nstderr:`n$($java8Result.Stderr)"
    } else {
        $skipped++; Write-Output 'SKIP: Actual JAR on Java 8 (Adoptium Java 8 runtime unavailable)'
    }
    $bootstrapFixture = Join-Path $root 'bootstrap-exception-fixture'
    $bootstrapFixtureClasses = Join-Path $bootstrapFixture 'classes'
    New-Item -ItemType Directory -Path $bootstrapFixtureClasses -Force | Out-Null
    Set-Content -LiteralPath (Join-Path $bootstrapFixture 'Main.java') 'public final class Main { public static void main(String[] args) { throw new IllegalStateException("bootstrap exception fixture"); } }' -Encoding ascii
    & javac --release 17 -d $bootstrapFixtureClasses (Join-Path $bootstrapFixture 'Main.java')
    if ($LASTEXITCODE -ne 0) { throw 'Could not compile the bootstrap exception fixture Main class.' }
    & javac --release 8 -d $bootstrapFixtureClasses (Join-Path $PSScriptRoot 'launcher-src\RuntimeCheck.java')
    if ($LASTEXITCODE -ne 0) { throw 'Could not compile RuntimeCheck for the exception fixture.' }
    $bootstrapFixtureJar = Join-Path $bootstrapFixture 'fixture.jar'
    & jar --create --file $bootstrapFixtureJar --manifest (Join-Path $PSScriptRoot 'MANIFEST.MF') -C $bootstrapFixtureClasses .
    if ($LASTEXITCODE -ne 0) { throw 'Could not package the bootstrap exception fixture.' }
    $fixtureResult = Invoke-CapturedArgumentList $javaPath @('-jar', $bootstrapFixtureJar)
    Assert-Case 'Bootstrap preserves Main application exceptions' ($fixtureResult.Code -ne 0 -and $fixtureResult.Text.Contains('IllegalStateException: bootstrap exception fixture') -and -not $fixtureResult.Text.Contains('jnew could not start its application')) $fixtureResult.Text
    $r = Invoke-Jnew $root @('-v'); Assert-Case 'version alias' ($r.Code -eq 0 -and $r.Text.Contains($script:expectedVersion)) $r.Text
    $r = Invoke-Jnew $root @('--help'); Assert-Case 'help' ($r.Code -eq 0 -and $r.Text.Contains('Usage:'))
    $r = Invoke-Jnew $root @(); Assert-Case 'help with no arguments' ($r.Code -eq 0 -and $r.Text.Contains('Usage:'))
    $r = Invoke-Jnew $root @('install','--help'); Assert-Case 'install command help' ($r.Code -eq 0 -and $r.Text.Contains('Usage: jnew install'))
    $r = Invoke-Jnew $root @('uninstall','--help'); Assert-Case 'uninstall command help' ($r.Code -eq 0 -and $r.Text.Contains('Usage: jnew uninstall'))
    $launcherDir = "$root\launcher"; New-Item -ItemType Directory -Path $launcherDir | Out-Null
    Copy-Item "$PSScriptRoot\jnew.bat" "$launcherDir\jnew.bat"; Copy-Item $jarPath "$launcherDir\jnew.jar"
    $launcherPath = Join-Path $launcherDir 'jnew.bat'
    $savedPath = $env:PATH
    $savedLauncherJavaHome = $env:JAVA_HOME
    try {
        $env:PATH = "$launcherDir;$savedPath"
        Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
        $launcher = & cmd.exe /c 'jnew.bat --version' 2>&1; $launcherCode = $LASTEXITCODE
    } finally {
        $env:PATH = $savedPath
        if ($null -eq $savedLauncherJavaHome) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue } else { $env:JAVA_HOME = $savedLauncherJavaHome }
    }
    Assert-Case 'Windows launcher through PATH' ($launcherCode -eq 0 -and ($launcher -join "`n").Contains($script:expectedVersion)) ($launcher -join "`n")

    $java25Home = $null
    $java8Home = $null
    if (Test-Path -LiteralPath $adoptiumRoot) {
        $java25Home = Get-ChildItem -LiteralPath $adoptiumRoot -Directory | Where-Object Name -Like 'jdk-25*' | Select-Object -First 1 -ExpandProperty FullName
        $java8Home = Get-ChildItem -LiteralPath $adoptiumRoot -Directory | Where-Object Name -Like 'jre-8*' | Select-Object -First 1 -ExpandProperty FullName
    }
    if ($java25Home -and $java8Home) {
        $savedJavaHome = $env:JAVA_HOME
        $savedPath = $env:PATH
        try {
            $env:JAVA_HOME = $java25Home
            $env:PATH = "$(Join-Path $java8Home 'bin');$savedPath"
            $launcher = & cmd.exe /d /c ('call "' + $launcherPath + '" --version') 2>&1; $launcherCode = $LASTEXITCODE
            Assert-Case 'JAVA_HOME Java 25 takes precedence over PATH Java 8' ($launcherCode -eq 0 -and ($launcher -join "`n").Contains($script:expectedVersion)) ($launcher -join "`n")

            $env:JAVA_HOME = Join-Path $root 'missing JAVA_HOME'
            $env:PATH = "$(Join-Path $java25Home 'bin');$savedPath"
            $launcher = & cmd.exe /d /c ('call "' + $launcherPath + '" --version') 2>&1; $launcherCode = $LASTEXITCODE
            Assert-Case 'Invalid JAVA_HOME falls back to Java on PATH' ($launcherCode -eq 0 -and ($launcher -join "`n").Contains($script:expectedVersion)) ($launcher -join "`n")

            Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue
            $env:PATH = "$(Join-Path $java25Home 'bin');$savedPath"
            $launcher = & cmd.exe /d /c ('call "' + $launcherPath + '" --version') 2>&1; $launcherCode = $LASTEXITCODE
            Assert-Case 'Missing JAVA_HOME falls back to Java on PATH' ($launcherCode -eq 0 -and ($launcher -join "`n").Contains($script:expectedVersion)) ($launcher -join "`n")

            $env:PATH = "$(Join-Path $java8Home 'bin');$savedPath"
            $launcherResult = Invoke-CapturedProcess 'cmd.exe' ('/d /c call "' + $launcherPath + '" --version')
            $launcher = $launcherResult.Text
            $launcherCode = $launcherResult.Code
            Assert-Case 'Older Java receives a clear Java 17 requirement diagnostic' ($launcherCode -ne 0 -and $launcher.Contains('requires Java 17 or newer') -and $launcher.Contains('selected runtime is Java 8')) $launcher

            $env:JAVA_HOME = $java25Home
            $forwardCommand = 'call "' + (Join-Path $launcherDir 'jnew.bat') + '" new console -n "bad name & echo JNEW_INJECTION"'
            $launcherResult = Invoke-CapturedProcess 'cmd.exe' ('/d /c ' + $forwardCommand)
            $launcherCode = $launcherResult.Code
            $forwardText = $launcherResult.Text
            $injectionLine = @($forwardText -split "`r?`n" | Where-Object { $_ -eq 'JNEW_INJECTION' }).Count -gt 0
            Assert-Case 'Launcher forwards spaced and special arguments without shell injection' ($launcherCode -ne 0 -and $forwardText.Contains("'bad name & echo JNEW_INJECTION'") -and -not $injectionLine) $forwardText

            $exitProject = Join-Path $root 'LauncherExitProject'
            $r = Invoke-Jnew $root @('new','console','-n','LauncherExitProject')
            if ($r.Code -ne 0) { throw "Could not prepare launcher exit-code test: $($r.Text)" }
            Set-Content -LiteralPath (Join-Path $exitProject 'src\Main.java') 'public class Main { public static void main(String[] args) { System.exit(23); } }' -Encoding ascii
            Push-Location $exitProject
            try {
                $launcherResult = Invoke-CapturedProcess 'cmd.exe' ('/d /c call "' + (Join-Path $launcherDir 'jnew.bat') + '" run')
                $launcher = $launcherResult.Text
                $launcherCode = $launcherResult.Code
            }
            finally { Pop-Location }
            Assert-Case 'Windows launcher propagates the Java application exit code' ($launcherCode -eq 23) $launcher

            $env:PATH = $env:SystemRoot + '\System32'
            $env:JAVA_HOME = Join-Path $root 'missing JAVA_HOME'
            $launcherResult = Invoke-CapturedProcess 'cmd.exe' ('/d /c call "' + $launcherPath + '" --version')
            $launcher = $launcherResult.Text
            $launcherCode = $launcherResult.Code
            Assert-Case 'Missing Java has an actionable launcher error' ($launcherCode -ne 0 -and $launcher.Contains('Java was not found') -and $launcher.Contains('JAVA_HOME')) $launcher
        } finally {
            if ($null -eq $savedJavaHome) { Remove-Item Env:JAVA_HOME -ErrorAction SilentlyContinue } else { $env:JAVA_HOME = $savedJavaHome }
            $env:PATH = $savedPath
        }
    } else {
        $skipped += 7
        Write-Output 'SKIP: Java 25/Java 8 launcher selection and forwarding checks (matching Adoptium runtimes unavailable)'
    }
    $r = Invoke-Jnew $root @('list'); Assert-Case 'list' ($r.Code -eq 0 -and $r.Text.Contains('console'))
    $r = Invoke-Jnew $root @('new','console','-n','TestConsole'); Assert-Case 'new console' ($r.Code -eq 0 -and (Test-Path "$root\TestConsole\src\Main.java") -and (Test-Path "$root\TestConsole\README.md"))
    $console = "$root\TestConsole"
    $r = Invoke-Jnew $console @('build'); Assert-Case 'build console' ($r.Code -eq 0 -and (Test-Path "$console\build\Main.class") -and -not (Test-Path "$console\src\Main.class")) $r.Text
    $r = Invoke-Jnew $console @('run'); Assert-Case 'run console' ($r.Code -eq 0 -and $r.Text.Contains('Hello, World!')) $r.Text
    $r = Invoke-Jnew $root @('new','library','-n','TestLibrary'); Assert-Case 'new library' ($r.Code -eq 0 -and (Test-Path "$root\TestLibrary\src\TestLibrary.java"))
    $library = "$root\TestLibrary"
    Assert-Case 'Git omitted by default' (-not (Test-Path "$console\.git") -and -not (Test-Path "$library\.git"))
    $r = Invoke-Jnew $library @('build'); Assert-Case 'build library' ($r.Code -eq 0) $r.Text
    $r = Invoke-Jnew $library @('run'); Assert-Case 'library run error' ($r.Code -ne 0 -and $r.Text.Contains('No runnable main method')) $r.Text

    $gitCommand = Get-Command git -ErrorAction SilentlyContinue
    if ($gitCommand) {
        $gitParent = Join-Path $root 'parent directory with spaces'
        New-Item -ItemType Directory -Path $gitParent | Out-Null
        $gitConsole = Join-Path $gitParent 'GitConsole'
        $oldGitDir = $env:GIT_DIR
        try {
            $env:GIT_DIR = Join-Path $root 'should-not-be-used-as-git-dir'
            $r = Invoke-Jnew $gitParent @('new','console','-n','GitConsole','--git')
        } finally { $env:GIT_DIR = $oldGitDir }
        $repoCheck = & git -C $gitConsole rev-parse --is-inside-work-tree 2>&1
        $repoCheckCode = $LASTEXITCODE
        Assert-Case 'console Git init in path containing spaces' ($r.Code -eq 0 -and $repoCheckCode -eq 0 -and ($repoCheck -join "`n").Trim() -eq 'true' -and (Test-Path "$gitConsole\.git")) $r.Text
        Assert-Case 'Git init stays inside staging destination' (-not (Test-Path (Join-Path $root 'should-not-be-used-as-git-dir')))
        $gitIgnore = Get-Content "$gitConsole\.gitignore" -Raw
        Assert-Case 'Git project ignore rules' ($gitIgnore.Contains('build/') -and $gitIgnore.Contains('*.class'))
        $ignored = & git -C $gitConsole check-ignore build\Main.class 2>&1
        Assert-Case 'generated build output ignored by Git' ($LASTEXITCODE -eq 0)
        $trackedStatus = & git -C $gitConsole status --short 2>&1
        Assert-Case 'Git init leaves files uncommitted' ($LASTEXITCODE -eq 0 -and ($trackedStatus -join "`n").Contains('??'))

        $gitLibrary = Join-Path $gitParent 'GitLibrary'
        $r = Invoke-Jnew $gitParent @('new','library','-n','GitLibrary','--git')
        $repoCheck = & git -C $gitLibrary rev-parse --is-inside-work-tree 2>&1
        Assert-Case 'library Git init' ($r.Code -eq 0 -and $LASTEXITCODE -eq 0 -and ($repoCheck -join "`n").Trim() -eq 'true') $r.Text

        $gitEnvNames = @('GIT_CONFIG_COUNT','GIT_CONFIG_KEY_0','GIT_CONFIG_VALUE_0')
        $savedGitConfig = @{}
        foreach ($key in $gitEnvNames) { $savedGitConfig[$key] = [Environment]::GetEnvironmentVariable($key, 'Process') }
        try {
            $env:GIT_CONFIG_COUNT = '1'
            $env:GIT_CONFIG_KEY_0 = 'init.defaultBranch'
            $env:GIT_CONFIG_VALUE_0 = 'invalid branch'
            $r = Invoke-Jnew $gitParent @('new','console','-n','GitFailure','--git')
        } finally {
            foreach ($key in $gitEnvNames) {
                if ($null -eq $savedGitConfig[$key]) { Remove-Item "Env:$key" -ErrorAction SilentlyContinue }
                else { Set-Item "Env:$key" $savedGitConfig[$key] }
            }
        }
        Assert-Case 'Git initialization failure aborts generation' ($r.Code -ne 0 -and $r.Text.Contains('Git initialization failed') -and -not (Test-Path (Join-Path $gitParent 'GitFailure')) -and @(Get-ChildItem -Force $gitParent -Directory -Filter '.jnew-project-*').Count -eq 0) $r.Text
    } else {
        $skipped++; Write-Output 'SKIP: successful Git initialization tests (Git unavailable)'
    }
    $r = Invoke-Jnew $root @('new','unknown','-n','InvalidProject'); Assert-Case 'unknown template' ($r.Code -ne 0 -and $r.Text.Contains('Unknown template'))
    $r = Invoke-Jnew $root @('new','console'); Assert-Case 'missing name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n',''); Assert-Case 'empty name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n','bad-name'); Assert-Case 'invalid name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n','TestConsole'); Assert-Case 'existing directory' ($r.Code -ne 0 -and $r.Text.Contains('already exists'))
    $protected = "$root\ProtectedProject"; New-Item -ItemType Directory -Path $protected | Out-Null; Set-Content "$protected\sentinel.txt" 'keep-me'
    $r = Invoke-Jnew $root @('new','console','-n','ProtectedProject'); Assert-Case 'existing project content preserved' ($r.Code -ne 0 -and (Get-Content "$protected\sentinel.txt" -Raw).Trim() -eq 'keep-me')
    $racing = [Collections.Generic.List[Diagnostics.Process]]::new(4)
    $raceStartInfo = [Diagnostics.ProcessStartInfo]::new()
    $raceStartInfo.FileName = $javaPath
    $raceStartInfo.Arguments = (@('-jar', $jarPath, 'new', 'console', '-n', 'RaceProject') | ForEach-Object { ConvertTo-WindowsCommandLineArgument $_ }) -join ' '
    $raceStartInfo.WorkingDirectory = $root
    $raceStartInfo.UseShellExecute = $false
    $raceFailure = $null
    $raceCleanupFailures = [Collections.Generic.List[string]]::new()
    try {
        for ($i = 0; $i -lt 4; $i++) {
            $process = [Diagnostics.Process]::new()
            try {
                $process.StartInfo = $raceStartInfo
                if (-not $process.Start()) { throw 'Could not start a concurrent project-creation process.' }
                $racing.Add($process)
            } catch {
                if (-not $racing.Contains($process)) { $process.Dispose() }
                throw
            }
        }
        foreach ($process in $racing) {
            if (-not $process.WaitForExit(60000)) {
                throw "Concurrent project-creation process $($process.Id) exceeded the 60-second timeout."
            }
            $process.Refresh()
        }
        $raceExitCodes = @($racing | ForEach-Object { $_.ExitCode })
        $successes = @($raceExitCodes | Where-Object { $_ -eq 0 }).Count
        $raceProjectExists = Test-Path "$root\RaceProject\src\Main.java"
        $raceStagingCount = @(Get-ChildItem -Force $root -Directory -Filter '.jnew-project-*').Count
        Assert-Case 'concurrent project creation has one winner' ($successes -eq 1 -and $raceProjectExists -and $raceStagingCount -eq 0) "exitCodes=$($raceExitCodes -join ',') projectExists=$raceProjectExists stagingCount=$raceStagingCount"
    } catch {
        $raceFailure = $_
    } finally {
        foreach ($process in $racing) {
            $processId = -1
            $processExited = $false
            $killFailure = $null
            $waitFailure = $null
            try {
                $processId = $process.Id
                try { $processExited = $process.WaitForExit(30000) }
                catch { $waitFailure = $_.Exception.Message }
                if (-not $processExited) {
                    try { $process.Kill() } catch { $killFailure = $_.Exception.Message }
                    try { $processExited = $process.WaitForExit(10000) }
                    catch { $waitFailure = $_.Exception.Message }
                    if (-not $processExited) {
                        $script:deferSmokeTreeCleanup = $true
                        $failure = "Process cleanup failed for PID ${processId}: it did not exit within 10 seconds after termination was requested; leaving the smoke-test tree at $($script:root)."
                        if ($killFailure) { $failure += " Termination request failed: $killFailure." }
                        if ($waitFailure) { $failure += " Exit status could not be confirmed: $waitFailure." }
                        $raceCleanupFailures.Add($failure)
                    }
                }
            } catch {
                $script:deferSmokeTreeCleanup = $true
                $processIdText = if ($processId -ge 0) { [string]$processId } else { 'unknown' }
                $raceCleanupFailures.Add("Process cleanup failed for PID ${processIdText}; exit status could not be confirmed, so the smoke-test tree will be left at $($script:root): $($_.Exception.Message)")
            } finally {
                if ($processExited) {
                    try { $process.Dispose() } catch { $raceCleanupFailures.Add("Process disposal failed for PID ${processId}: $($_.Exception.Message)") }
                } else {
                    $script:deferSmokeTreeCleanup = $true
                }
            }
        }
    }
    if ($raceFailure -and $raceCleanupFailures.Count -gt 0) {
        throw "Concurrent project-creation test failed: $($raceFailure.ToString()). Cleanup failures: $($raceCleanupFailures -join '; ')"
    }
    if ($raceFailure) { throw $raceFailure }
    if ($raceCleanupFailures.Count -gt 0) { throw "Concurrent project-creation cleanup failed: $($raceCleanupFailures -join '; ')" }
    $r = Invoke-Jnew $root @('unknown'); Assert-Case 'unknown command' ($r.Code -ne 0 -and $r.Text.Contains('Unknown command'))
    $terminalArgument = ([string][char]27) + '[2J'
    $r = Invoke-Jnew $root @($terminalArgument); Assert-Case 'terminal controls escaped in errors' ($r.Code -ne 0 -and -not $r.Text.Contains([char]27) -and $r.Text.Contains('\u001B'))
    $r = Invoke-Jnew $root @('build'); Assert-Case 'missing src' ($r.Code -ne 0 -and $r.Text.Contains('not found'))
    $empty = "$root\Empty"; New-Item -ItemType Directory -Path "$empty\src" -Force | Out-Null
    $r = Invoke-Jnew $empty @('build'); Assert-Case 'empty src' ($r.Code -ne 0 -and $r.Text.Contains('No Java source'))
    $broken = "$root\Broken"; New-Item -ItemType Directory -Path "$broken\src" -Force | Out-Null; Set-Content "$broken\src\Oops.java" 'public class Oops { syntax error }'
    $r = Invoke-Jnew $broken @('build'); Assert-Case 'compilation failure' ($r.Code -ne 0 -and $r.Text.Contains('error'))
    $multi = "$root\Multi"; New-Item -ItemType Directory -Path "$multi\src\pkg" -Force | Out-Null
    Set-Content "$multi\src\A.java" 'public class A { public static void main(String[] args) { System.out.println("A"); } }'
    Set-Content "$multi\src\pkg\B.java" 'package pkg; public class B { public static void main(String[] args) { System.out.println("B"); } }'
    $r = Invoke-Jnew $multi @('run'); Assert-Case 'ambiguous entry points' ($r.Code -ne 0 -and $r.Text.Contains('More than one entry point')) $r.Text
    $r = Invoke-Jnew $multi @('run','--main','pkg.B'); Assert-Case 'selected fully qualified entry point' ($r.Code -eq 0 -and $r.Text.Contains("`nB")) $r.Text
    Set-Content "$multi\jnew.json" '{ "mainClass": "A" }'
    $r = Invoke-Jnew $multi @('run','--main','pkg.B'); Assert-Case 'explicit option overrides config' ($r.Code -eq 0 -and $r.Text.Contains("`nB")) $r.Text
    Set-Content "$multi\jnew.json" '{ "mainClass": "pkg.B" }'
    $r = Invoke-Jnew $multi @('run'); Assert-Case 'configured entry point' ($r.Code -eq 0 -and $r.Text.Contains("`nB")) $r.Text
    $r = Invoke-Jnew $multi @('run','--main','Missing'); Assert-Case 'invalid selected class' ($r.Code -ne 0 -and $r.Text.Contains('was not found'))
    $exitApp = "$root\ExitApp"; New-Item -ItemType Directory -Path "$exitApp\src" -Force | Out-Null; Set-Content "$exitApp\src\Main.java" 'public class Main { public static void main(String[] args) { System.exit(7); } }'
    $r = Invoke-Jnew $exitApp @('run'); Assert-Case 'application exit code' ($r.Code -eq 7) "actual=$($r.Code)"
    $r = Invoke-Jnew $console @('info'); Assert-Case 'info' ($r.Code -eq 0 -and $r.Text.Contains('Project: TestConsole') -and $r.Text.Contains('Java sources: 1'))
    $compiledConsoleClasses = @(Get-ChildItem -LiteralPath "$console\build" -Filter '*.class' -File -Recurse)
    Assert-Case 'compiled class exists before clean' ($compiledConsoleClasses.Count -gt 0)
    $r = Invoke-Jnew $console @('clean')
    $remainingConsoleClasses = if (Test-Path -LiteralPath "$console\build" -PathType Container) {
        @(Get-ChildItem -LiteralPath "$console\build" -Filter '*.class' -File -Recurse)
    } else { @() }
    Assert-Case 'clean removes compiled classes' ($r.Code -eq 0 -and $remainingConsoleClasses.Count -eq 0) $r.Text
    $cleanData = "$root\CleanData"; New-Item -ItemType Directory -Path "$cleanData\build\nested" -Force | Out-Null
    Set-Content "$cleanData\build\nested\Generated.class" 'class-bytes'; Set-Content "$cleanData\build\keep.txt" 'keep-me'
    $r = Invoke-Jnew $cleanData @('clean'); Assert-Case 'clean preserves non-class content' ($r.Code -eq 0 -and (Test-Path "$cleanData\build\keep.txt") -and -not (Test-Path "$cleanData\build\nested\Generated.class"))
    $r = Invoke-Jnew $root @('build','extra'); Assert-Case 'invalid options' ($r.Code -ne 0)
    $noCompiler = "$root\NoCompiler"; New-Item -ItemType Directory -Path "$noCompiler\src" -Force | Out-Null; Set-Content "$noCompiler\src\Main.java" 'class Main {}'
    & jlink --add-modules 'java.base,java.xml' --output "$root\runtime"
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the minimal runtime used by the missing-compiler check.' }
    $runtimeJava = "$root\runtime\bin\java.exe"
    $runtimeModules = & $runtimeJava --list-modules 2>&1
    $runtimeModulesCode = $LASTEXITCODE
    $runtimeModulesText = $runtimeModules -join "`n"
    Assert-Case 'missing-compiler runtime includes java.xml' ($runtimeModulesCode -eq 0 -and $runtimeModulesText -match '(?m)^java\.xml@') $runtimeModulesText
    Assert-Case 'missing-compiler runtime excludes jdk.compiler' ($runtimeModulesCode -eq 0 -and $runtimeModulesText -notmatch '(?m)^jdk\.compiler(?:@|$)') $runtimeModulesText
    Assert-Case 'missing-compiler runtime has no javac executable' (-not (Test-Path -LiteralPath "$root\runtime\bin\javac.exe"))
    $savedPath = $env:PATH
    try {
        $env:PATH = "$root\runtime\bin;$env:SystemRoot\System32"
        $runtimeJavacCommand = Get-Command javac -CommandType Application -ErrorAction SilentlyContinue
        Assert-Case 'javac is unavailable on reduced runtime PATH' ($null -eq $runtimeJavacCommand)
        Push-Location $noCompiler
        try { $missingCompilerResult = Invoke-CapturedArgumentList $runtimeJava @('-jar', $jarPath, 'build') }
        finally { Pop-Location }
    } finally { $env:PATH = $savedPath }
    Assert-Case 'missing javac diagnostic' ($missingCompilerResult.Code -ne 0 -and $missingCompilerResult.Text.Contains('Could not safely build the project') -and $missingCompilerResult.Text.Contains('javac') -and -not $missingCompilerResult.Text.Contains('NoClassDefFoundError') -and -not $missingCompilerResult.Text.Contains('ClassNotFoundException')) $missingCompilerResult.Text
    $savedPath = $env:PATH
    try {
        $env:PATH = "$root\runtime\bin;$env:SystemRoot\System32"
        $r = Invoke-Jnew $root @('new','console','-n','GitUnavailable','--git')
    } finally { $env:PATH = $savedPath }
    Assert-Case 'requested Git unavailable fails without publishing project' ($r.Code -ne 0 -and $r.Text.Contains('Git is unavailable') -and -not (Test-Path "$root\GitUnavailable")) $r.Text
    $savedPath = $env:PATH
    try {
        $env:PATH = "$root\runtime\bin;$env:SystemRoot\System32"
        $r = Invoke-Jnew $root @('new','console','-n','GitStillOptional')
    } finally { $env:PATH = $savedPath }
    Assert-Case 'Git unavailable does not affect default generation' ($r.Code -eq 0 -and -not (Test-Path "$root\GitStillOptional\.git")) $r.Text
    $largeSource = "$root\LargeSource"; New-Item -ItemType Directory -Path "$largeSource\src" -Force | Out-Null
    $largeFile = [IO.File]::OpenWrite("$largeSource\src\Large.java"); try { $largeFile.SetLength(16MB + 1) } finally { $largeFile.Dispose() }
    $r = Invoke-Jnew $largeSource @('build'); Assert-Case 'source size limit' ($r.Code -ne 0 -and $r.Text.Contains('16 MiB'))
    $configProject = "$root\ConfigProject"; New-Item -ItemType Directory -Path "$configProject\src" -Force | Out-Null
    Set-Content "$configProject\src\Main.java" 'public class Main { public static void main(String[] args) { System.out.println("config-ok"); } }'
    Set-Content "$configProject\jnew.json" '{ "mainClass": "Main" trailing }'
    $r = Invoke-Jnew $configProject @('run'); Assert-Case 'malformed configuration rejected' ($r.Code -ne 0 -and $r.Text.Contains('Invalid jnew.json')) $r.Text
    Set-Content "$configProject\jnew.json" '{ "mainClass": "Main", "mainClass": "Main" }'
    $r = Invoke-Jnew $configProject @('run'); Assert-Case 'duplicate configuration key rejected' ($r.Code -ne 0 -and $r.Text.Contains('duplicate object key')) $r.Text
    $fullwidthDigits = -join @([char]0xFF11, [char]0xFF12, [char]0xFF13, [char]0xFF14)
    [IO.File]::WriteAllText((Join-Path $configProject 'jnew.json'), ('{ "mainClass": "\u' + $fullwidthDigits + '" }'), [Text.UTF8Encoding]::new($false))
    $r = Invoke-Jnew $configProject @('run'); Assert-Case 'invalid JSON unicode escape rejected' ($r.Code -ne 0 -and $r.Text.Contains('invalid unicode escape')) $r.Text
    Set-Content "$configProject\jnew.json" '{ "description": "\"mainClass\": \"Missing\"" }'
    $r = Invoke-Jnew $configProject @('run'); Assert-Case 'nested config text is not interpreted' ($r.Code -eq 0 -and $r.Text.Contains('config-ok')) $r.Text
    Set-Content "$configProject\jnew.json" (' ' * 65537)
    $r = Invoke-Jnew $configProject @('run'); Assert-Case 'configuration size limit' ($r.Code -ne 0 -and $r.Text.Contains('64 KiB'))
    $processorProject = "$root\ProcessorProject"; New-Item -ItemType Directory -Path "$processorProject\src","$processorProject\META-INF\services","$processorProject\processor-src" -Force | Out-Null
    Set-Content "$processorProject\processor-src\MarkerProcessor.java" @'
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
public class MarkerProcessor extends AbstractProcessor {
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        try { Files.writeString(Path.of("processor-ran"), "yes"); } catch (Exception e) { throw new RuntimeException(e); }
        return false;
    }
    public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
    public Set<String> getSupportedAnnotationTypes() { return Set.of("*"); }
}
'@
    Set-Content "$processorProject\META-INF\services\javax.annotation.processing.Processor" 'MarkerProcessor'
    Set-Content "$processorProject\src\Main.java" 'public class Main { }'
    Push-Location $processorProject
    try { & javac -proc:none -d . processor-src\MarkerProcessor.java; if ($LASTEXITCODE -ne 0) { throw 'Could not compile the smoke-test annotation processor.' } }
    finally { Pop-Location }
    $oldJavacOptions = $env:JDK_JAVAC_OPTIONS
    try {
        $env:JDK_JAVAC_OPTIONS = '-processor MarkerProcessor'
        $r = Invoke-Jnew $processorProject @('build')
    } finally { $env:JDK_JAVAC_OPTIONS = $oldJavacOptions }
    Assert-Case 'annotation processors disabled during build' ($r.Code -eq 0 -and -not (Test-Path "$processorProject\processor-ran")) $r.Text

    if ($env:OS -eq 'Windows_NT') {
        $outside = "$root\outside"; New-Item -ItemType Directory -Path "$outside","$root\LinkProject\src\pkg","$root\LinkProject\build" -Force | Out-Null
        Set-Content "$outside\Main.class" 'outside-sentinel'
        Set-Content "$root\LinkProject\src\pkg\Main.java" 'package pkg; public class Main { public static void main(String[] args) {} }'
        $junction = "$root\LinkProject\build\pkg"
        $mklink = & cmd.exe /c "mklink /J `"$junction`" `"$outside`"" 2>&1
        if ($LASTEXITCODE -eq 0) {
            $r = Invoke-Jnew "$root\LinkProject" @('build'); Assert-Case 'builder rejects nested junction' ($r.Code -ne 0 -and (Get-Content "$outside\Main.class" -Raw).Trim() -eq 'outside-sentinel') $r.Text
            $r = Invoke-Jnew "$root\LinkProject" @('clean'); Assert-Case 'clean rejects nested junction' ($r.Code -ne 0 -and (Get-Content "$outside\Main.class" -Raw).Trim() -eq 'outside-sentinel') $r.Text
            [IO.Directory]::Delete($junction, $false)
        } else {
            $skipped++; Write-Output 'SKIP: nested junction regression (junction creation unavailable)'
        }
        New-Item -ItemType Directory -Path "$outside\source" -Force | Out-Null
        Set-Content "$outside\source\External.java" 'public class External { }'
        $sourceLinkProject = "$root\SourceLinkProject"; New-Item -ItemType Directory -Path "$sourceLinkProject\src" -Force | Out-Null
        $sourceJunction = "$sourceLinkProject\src\external"
        $sourceLink = & cmd.exe /c "mklink /J `"$sourceJunction`" `"$outside\source`"" 2>&1
        if ($LASTEXITCODE -eq 0) {
            $r = Invoke-Jnew $sourceLinkProject @('build'); Assert-Case 'builder rejects source junction' ($r.Code -ne 0 -and -not (Test-Path "$sourceLinkProject\build")) $r.Text
            [IO.Directory]::Delete($sourceJunction, $false)
        } else {
            $skipped++; Write-Output 'SKIP: source junction regression (junction creation unavailable)'
        }
    } else {
        $skipped++; Write-Output 'SKIP: Windows reparse-point regression on non-Windows host'
    }
    Write-Output "RESULT: $passed checks passed; $skipped skipped"
} finally {
    Remove-OwnedSmokeTree
}
