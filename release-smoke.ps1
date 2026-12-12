$ErrorActionPreference = 'Stop'
$jarPath = (Resolve-Path '.\jnew.jar').Path
$javaPath = (Get-Command java).Source
$root = Join-Path ([IO.Path]::GetTempPath()) ('jnew-release-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $root | Out-Null
$passed = 0

function Invoke-Jnew([string]$cwd, [string[]]$arguments) {
    Push-Location $cwd
    try {
        $output = & $script:javaPath -jar $script:jarPath @arguments 2>&1
        return [pscustomobject]@{ Code = $LASTEXITCODE; Text = ($output -join "`n") }
    } finally { Pop-Location }
}

function Assert-Case([string]$name, [bool]$condition, [string]$details = '') {
    if (-not $condition) { throw "FAIL: $name $details" }
    $script:passed++
    Write-Output "PASS: $name"
}

try {
    $r = Invoke-Jnew $root @('--version'); Assert-Case 'version' ($r.Code -eq 0 -and $r.Text.Contains('jnew 1.0.0'))
    $r = Invoke-Jnew $root @('-v'); Assert-Case 'version alias' ($r.Code -eq 0 -and $r.Text.Contains('jnew 1.0.0'))
    $r = Invoke-Jnew $root @('--help'); Assert-Case 'help' ($r.Code -eq 0 -and $r.Text.Contains('Usage:'))
    $r = Invoke-Jnew $root @(); Assert-Case 'help with no arguments' ($r.Code -eq 0 -and $r.Text.Contains('Usage:'))
    $launcherDir = "$root\launcher"; New-Item -ItemType Directory -Path $launcherDir | Out-Null
    Copy-Item "$PSScriptRoot\jnew.bat" "$launcherDir\jnew.bat"; Copy-Item $jarPath "$launcherDir\jnew.jar"
    $savedPath = $env:PATH
    try {
        $env:PATH = "$launcherDir;$savedPath"
        $launcher = & cmd.exe /c 'jnew.bat --version' 2>&1; $launcherCode = $LASTEXITCODE
    } finally { $env:PATH = $savedPath }
    Assert-Case 'Windows launcher through PATH' ($launcherCode -eq 0 -and ($launcher -join "`n").Contains('jnew 1.0.0'))
    $r = Invoke-Jnew $root @('list'); Assert-Case 'list' ($r.Code -eq 0 -and $r.Text.Contains('console'))
    $r = Invoke-Jnew $root @('new','console','-n','TestConsole'); Assert-Case 'new console' ($r.Code -eq 0 -and (Test-Path "$root\TestConsole\src\Main.java") -and (Test-Path "$root\TestConsole\README.md"))
    $console = "$root\TestConsole"
    $r = Invoke-Jnew $console @('build'); Assert-Case 'build console' ($r.Code -eq 0 -and (Test-Path "$console\build\Main.class") -and -not (Test-Path "$console\src\Main.class")) $r.Text
    $r = Invoke-Jnew $console @('run'); Assert-Case 'run console' ($r.Code -eq 0 -and $r.Text.Contains('Hello, World!')) $r.Text
    $r = Invoke-Jnew $root @('new','library','-n','TestLibrary'); Assert-Case 'new library' ($r.Code -eq 0 -and (Test-Path "$root\TestLibrary\src\TestLibrary.java"))
    $library = "$root\TestLibrary"
    $r = Invoke-Jnew $library @('build'); Assert-Case 'build library' ($r.Code -eq 0) $r.Text
    $r = Invoke-Jnew $library @('run'); Assert-Case 'library run error' ($r.Code -ne 0 -and $r.Text.Contains('No runnable main method')) $r.Text
    $r = Invoke-Jnew $root @('new','unknown','-n','InvalidProject'); Assert-Case 'unknown template' ($r.Code -ne 0 -and $r.Text.Contains('Unknown template'))
    $r = Invoke-Jnew $root @('new','console'); Assert-Case 'missing name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n',''); Assert-Case 'empty name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n','bad-name'); Assert-Case 'invalid name' ($r.Code -ne 0)
    $r = Invoke-Jnew $root @('new','console','-n','TestConsole'); Assert-Case 'existing directory' ($r.Code -ne 0 -and $r.Text.Contains('already exists'))
    $r = Invoke-Jnew $root @('unknown'); Assert-Case 'unknown command' ($r.Code -ne 0 -and $r.Text.Contains('Unknown command'))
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
    $r = Invoke-Jnew $console @('clean'); Assert-Case 'clean' ($r.Code -eq 0 -and -not (Test-Path "$console\build"))
    $r = Invoke-Jnew $root @('build','extra'); Assert-Case 'invalid options' ($r.Code -ne 0)
    $noCompiler = "$root\NoCompiler"; New-Item -ItemType Directory -Path "$noCompiler\src" -Force | Out-Null; Set-Content "$noCompiler\src\Main.java" 'class Main {}'
    & jlink --add-modules java.base --output "$root\runtime"
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the minimal runtime used by the missing-compiler check.' }
    $runtimeJava = "$root\runtime\bin\java.exe"
    $savedPath = $env:PATH
    try {
        $env:PATH = "$root\runtime\bin;$env:SystemRoot\System32"
        Push-Location $noCompiler
        try { $missingCompiler = & $runtimeJava -jar $jarPath build 2>&1; $missingCompilerCode = $LASTEXITCODE }
        finally { Pop-Location }
    } finally { $env:PATH = $savedPath }
    Assert-Case 'missing javac' ($missingCompilerCode -ne 0 -and ($missingCompiler -join "`n").Contains('javac')) ($missingCompiler -join "`n")
    Write-Output "RESULT: $passed checks passed"
} finally {
    if (Test-Path -LiteralPath $root) { Remove-Item -LiteralPath $root -Recurse -Force }
}
