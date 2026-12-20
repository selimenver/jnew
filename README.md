# jnew

`jnew` is a small Java command-line tool inspired by `dotnet new`. It creates starter projects, compiles Java source files, and runs applications.

## Requirements

- Java 17 or newer is required. On Windows, the launcher prefers `JAVA_HOME\bin\java.exe` when present and otherwise uses `java.exe` from PATH. The Linux launcher uses `java` from PATH. `javac` must also be on PATH for `jnew build` and `jnew run`.
- Supported operating systems: Windows and Linux.

## Installation

### Windows

For a first-time install, extract `jnew-windows.zip`, open the extracted `jnew-windows` folder, and double-click `install.bat`. It installs to `%LOCALAPPDATA%\jnew`, asks before adding that directory to the current user's PATH, and never changes the system PATH. Open a new terminal after installation. `uninstall.bat` removes only unchanged files recorded as jnew-owned and removes the PATH entry only if the installer added it; it asks for confirmation and leaves unrelated files in place. Use the matching Windows release's `uninstall.bat` or JAR to uninstall; payload hashes are checked against that release. Windows installation can upgrade an older owned install, but a newer uninstaller will refuse an older payload rather than weaken that check.

You can also run `java -jar jnew.jar install` or `java -jar jnew.jar uninstall` from a directory containing `jnew.jar` and `jnew.bat`. These commands use the same per-user location and ownership checks.

For manual installation, place `jnew.jar` and `jnew.bat` in one directory and add that directory to your user PATH through Windows Environment Variables. The batch launcher checks `JAVA_HOME` first, then PATH, and gives a Java 17+ diagnostic if the selected runtime is older. The JAR manifest starts a small Java 8-compatible bootstrap that checks the runtime before loading the Java 17 application classes, so direct `java -jar jnew.jar` also gives a clear diagnostic on Java 8.

### Linux

For a first-time install, extract `jnew-linux.tar.gz`, enter the included `jnew-linux` directory, then run the standalone installer:

```sh
cd jnew-linux
chmod +x install.sh
./install.sh
```

The installer places `jnew` and `jnew.jar` in `~/.local/bin`, makes the launcher executable, and does not edit shell startup files. If the directory is absent from PATH, it prints a line to add manually. For POSIX shells add it to `~/.profile`; Bash users may prefer `~/.bashrc`, and Zsh users `~/.zshrc`. Open a new terminal after changing the shell configuration. Run `./uninstall.sh` from the matching release bundle to remove unchanged jnew-owned files after confirmation. Linux uninstall commands verify installed files against the currently bundled release, so keep the matching release archive if you may need to uninstall an older installation.

You can also invoke `java -jar jnew.jar install` or `java -jar jnew.jar uninstall`; these commands use `~/.local/bin`. The standalone scripts can copy and remove files without Java, but Java 17 or newer is needed to run jnew.

For manual Linux installation, place the `jnew` launcher and `jnew.jar` together in a directory such as `~/.local/bin`, then run `chmod +x ~/.local/bin/jnew`. The launcher finds the JAR relative to itself, regardless of the current working directory.

Example Linux commands:

```sh
jnew --version
jnew new console -n MyApp
cd MyApp
jnew build
jnew run
```

## Commands

| Command | Description |
| --- | --- |
| `jnew --help` or `jnew -h` | Show help; help is also shown when no arguments are supplied. |
| `jnew --version` or `jnew -v` | Show the jnew version. |
| `jnew list` | List the available templates. |
| `jnew new console -n MyApp` | Create a console application. |
| `jnew new library -n MyLibrary` | Create a reusable Java library. |
| `jnew new web -n MyWebsite` | Create a loopback Vaadin website with an interactive counter. |
| `jnew new console -n MyApp --git` | Create a console application and initialize an empty Git repository. |
| `jnew new library -n MyLibrary --git` | Create a library and initialize an empty Git repository. |
| `jnew new web -n MyWebsite --git` | Create a web project and initialize an empty Git repository. |
| `jnew build` | Compile Java files recursively from `src` into `build`. |
| `jnew run` | Build and run the single detected entry point. |
| `jnew run --main example.app.Main` | Build and run the selected fully qualified class. |
| `jnew add com.vaadin:vaadin-core-internal:24.10.15` | Add a fixed-version dependency, resolve its runtime dependencies, and restore the JARs. |
| `jnew remove com.vaadin:vaadin-core-internal` | Remove a declared dependency and its now-unused lock entries. |
| `jnew deps list` | List dependencies declared in `jnew.json`. |
| `jnew restore` | Restore and verify dependencies, using `jnew.lock` when it matches the configuration. |
| `jnew clean` | Remove regular `.class` files under `build`, preserving other files. |
| `jnew info` | Show project name, type estimate, source count, build path, and buildability. |
| `jnew install` | Install jnew for the current user. |
| `jnew uninstall` | Remove jnew-owned installed files after confirmation. |

`jnew run` chooses an entry point in this order: `--main`, `mainClass` in `jnew.json`, then automatic detection of compiled classes. For example:

```json
{
  "mainClass": "example.app.Main"
}
```

If automatic detection finds multiple valid entry points, specify one with `--main` or configure it in `jnew.json`. A library without an entry point builds normally but cannot be run directly.

## Dependency management

jnew resolves Java dependencies itself using Java standard-library APIs; it does not invoke Maven, Gradle, or another build tool. Maven Central is used only as the default artifact repository. Dependencies use fixed versions in `jnew.json`:

```json
{
  "name": "MyWebApp",
  "mainClass": "Main",
  "dependencies": {
    "com.vaadin:vaadin-core-internal": "24.10.15",
    "com.vaadin:vaadin-dev-bundle": "24.10.15",
    "com.vaadin:flow-push": "24.10.19",
    "org.apache.tomcat.embed:tomcat-embed-core": "10.1.63",
    "org.apache.tomcat.embed:tomcat-embed-websocket": "10.1.63",
    "org.slf4j:slf4j-api": "2.0.19"
  }
}
```

The generated web template uses Vaadin Flow 24.10.15 (Java 17 compatible; its Flow server modules are 24.10.19) with embedded Tomcat 10.1.63 (Jakarta Servlet 6.0), Tomcat's WebSocket module, Flow Push, and SLF4J 2.0.19. Vaadin's pinned `vaadin-dev-bundle` supplies the precompiled built-in component frontend; the generated `frontend/index.html` references that bundle. Its script filenames are version-specific, so update the index shell and its regression checks together when upgrading the bundle. No Node.js, npm, Bun, Maven, or Gradle installation or frontend preparation command is needed. The server binds to `127.0.0.1`; an available port is selected by default, or set `PORT` / pass a port as the first application argument.

`jnew.lock` records each direct dependency's resolved artifact closure and SHA-256 hashes. `jnew restore` uses a matching lockfile to restore missing JARs without re-resolving versions; if the declared dependencies changed, it resolves their POMs and writes a new lockfile. Downloaded files are checked against repository `.sha256` files when available, and their computed hashes are recorded in the lockfile and local cache. Cached JARs are reused only after their recorded or repository-provided hash matches. These SHA-256 checks verify JAR bytes against the lockfile; the lockfile itself is not cryptographically signed or independently tamper-proof. Review `jnew.lock` changes and commit the file to version control so its contents can be audited and protected by the repository's normal review process.

JARs are stored per user under `%LOCALAPPDATA%\jnew\cache` on Windows, `$XDG_CACHE_HOME/jnew` when configured on Linux, or `~/.cache/jnew` otherwise. POSIX cache directories are created owner-only; group/world-writable cache directories and unsafe writable ancestors are rejected. On Windows, jnew checks each cache directory and ancestor with Java's `AclFileAttributeView`, including inherited entries, and rejects grants that allow untrusted principals to create or modify files, delete entries, or change permissions or ownership. It also checks directory owners and rejects reparse points; if ACL inspection or principal trust cannot be established, cache use fails closed with an error. The current user, `SYSTEM`, `BUILTIN\Administrators`, and `TrustedInstaller` are trusted by this ACL policy, so a local administrator is outside the protection boundary. Cache publication is serialized across jnew processes with a protected cache-wide lock file; publication uses `SecureDirectoryStream` when the filesystem provider supports it, with a path-based fallback otherwise. That fallback cannot bind writes to a checked directory handle, so same-user processes that modify the cache concurrently remain outside the race-free guarantee.

Before compilation or execution, locked JARs are copied to a temporary directory under the validated private cache and the staged copies are SHA-256 checked. jnew rechecks those staged bytes immediately before `javac`, entry-point inspection, and JVM launch rather than continuing to rely on mutable artifact-cache paths. Compiler and application child processes are tracked; interruption or timeout requests graceful termination, escalates to forced termination after a bounded wait, and confirms exit before staging cleanup. If exit cannot be confirmed, staged dependencies are retained and their paths are reported. Staging cleanup uses handle-relative deletion through `SecureDirectoryStream` where supported. Providers without safe handle-relative cleanup fail closed: jnew leaves the staging directory and its contents in place and reports the retained path rather than deleting through path-based checks. Cleanup also requires a reliable filesystem `fileKey`; if the provider does not expose one, jnew refuses cleanup and retains the staging directory instead of treating creation time as identity. After reviewing the reported path, retained temporary dependency files may require manual cleanup. Java's path-based classpaths and `ProcessBuilder` do not bind use to a verified file handle: a concurrent process running as the same user may still replace a staged file in the small interval after verification, and portable Java APIs cannot eliminate that race. Handle-relative cleanup avoids following a replaced staging link, but portable APIs cannot make final directory-name removal conditional on a file key; a same-user race can still interfere with cleanup. Avoid concurrently changing the cache while building or running. Paths containing the platform classpath separator are rejected because `javac` and `java` interpret them as multiple entries. `jnew build` and `jnew run` never silently download dependencies: they require a matching lockfile and verified cached JARs. If a required JAR is missing or invalid, the command explains that `jnew restore` is required; restore reports a network error when Maven Central cannot be reached.

Each restore is limited to 1 GiB of response-body downloads, 2,048 HTTP requests (including checksums and parent POMs), five minutes elapsed time, and 1 GiB of newly written JAR and cache-checksum data. Repeated parent POMs are reused within the restore. POMs are limited to 4 MiB, 4 MiB of text, 50,000 XML elements, 128 nested elements, and 64 attributes per element (an XML provider may enforce stricter limits). A JAR is limited to 256 MiB compressed, 60,000 entries, a 32 MiB ZIP central directory, 4,096 characters per entry name, 128 MiB expanded per entry, and 512 MiB expanded in total; ZIP64 is not supported. Restore and each staged classpath also have a 1 GiB aggregate expanded-data limit. If a limit is exceeded, restore stops and does not publish a new lockfile; already verified cache entries may remain available.

Dependency JARs with a non-empty manifest `Class-Path` attribute are rejected so they cannot add artifacts outside the verified lockfile classpath.

Project configuration and lockfile writes stage complete content and use `ATOMIC_MOVE` when supported. On filesystems that do not support atomic moves, jnew falls back to a normal path-based move; Java does not guarantee that fallback is atomic, so avoid concurrent changes to project configuration during writes.

Dependency staging cleanup deletes JAR entries relative to an open `SecureDirectoryStream` where available. The standard Windows Java filesystem provider does not expose this capability, so jnew deliberately retains staged dependency files and reports the reason and exact directory rather than falling back to unsafe path-based deletion. This is a security fallback, not a dependency, compilation, or execution failure: builds can succeed with a cleanup warning, and runs preserve the application's actual exit code while reporting cleanup failures separately. Previously retained staging directories are never removed automatically; review the reported path before manual cleanup. Java cannot bind removal of the staging directory name itself to the verified identity on every provider; a same-user process able to modify the private cache can race that final name removal, which may fail or remove an empty replacement directory, but cleanup is non-recursive and does not delete files within a replacement directory.

The POM resolver intentionally supports a small subset: explicit fixed-version JAR dependencies in compile/runtime scope, parent dependency/property inheritance, fixed-version imported BOMs, local POM properties (including `${project.version}`), optional dependencies, and exact or wildcard Maven exclusions. Managed versions are applied only from validated fixed-version entries; unresolved properties, unsupported managed type/scope metadata, activated Maven profiles, and ambiguous BOM versions fail closed when consumed. Exclusions apply to transitive descendants, not to the dependency that declares the exclusion. The resolver rejects duplicate or unknown dependency fields, unsupported scopes and dependency types, mismatched artifact coordinates, duplicate dependency entries, unresolved compile/runtime versions, and transitive version conflicts. An explicit direct dependency pin takes precedence over transitive versions of that coordinate; without such a pin, conflicting versions are rejected instead of guessed. Parent POM coordinates and cycles are checked. Relocation, version ranges, classifiers, system scope/path, plugins, and non-JAR artifact types are not implemented. POMs requiring unsupported features fail with an explanation instead of silently omitting dependencies. JAR names, duplicate entries, declared and actual expanded sizes, and entry CRCs are checked before a JAR is cached or staged. Projects with no dependencies continue to build and run without a lockfile.

## Generated projects

Builds record source-managed resources and their content hashes. On rebuild, an unchanged output whose source was deleted or renamed is omitted; modified managed outputs with no current source and untracked user-created files are preserved, while current source content wins at matching paths. Existing `build` directories created before this metadata was introduced have no reliable resource provenance, so jnew preserves their non-class files rather than guessing; review and remove stale resources from those legacy builds manually if needed.

Each generated project contains `src`, `.gitignore`, and `README.md`; web projects also contain a precompiled Vaadin frontend index shell under `frontend/`. Console projects print `Hello, World!`. Library projects contain an example public class and `hello()` method. Web projects use a Java `@Route` view, direct embedded Tomcat, a server-side counter, and a Vaadin button event listener. The bootstrap binds only to `127.0.0.1` and selects an available port by default; set `PORT` or pass a port argument to select one explicitly. Run `jnew restore` before `jnew build` or `jnew run` to lock and verify Vaadin, frontend-bundle, and container artifacts. Tomcat exposes the verified JARs' `META-INF/resources` for Flow Push and serves the precompiled bundle without invoking a frontend package manager. Project names must be valid Java identifiers. jnew will not overwrite an existing path.

The optional `--git` flag requires Git to be installed and available on `PATH`. jnew initializes the repository in the generated project; it does not stage files or create a commit. If Git is unavailable or initialization fails, generation fails and the incomplete project is discarded.

To create and run a web project with no frontend package manager installed:

```powershell
jnew new web -n MyWebsite
Push-Location MyWebsite
try {
    jnew restore
    jnew build
    jnew run
} finally { Pop-Location }
```

Build and run commands operate on the current working directory. A typical console project looks like:

```text
MyApp/
├── src/
│   └── Main.java
├── .gitignore
└── README.md
```

## Build jnew from source

Use the production-only build script from the repository root. Each script stages sources into a new unique directory under the ignored `build/` directory, compiles the application with `--release 17` and the bootstrap with `--release 8`, and copies non-Java files under `src/` as production resources. The build verifies every JAR entry against the clean class/resource output and the release manifest before atomically publishing `jnew.jar`; existing build output is never reused. Symlinked/reparse source paths are rejected.

```powershell
pwsh -NoProfile -File .\build-release.ps1
java -jar jnew.jar --version
```

On Linux, from the repository root:

```sh
sh ./build-release.sh
chmod +x jnew
./jnew --version
```

Run the dependency manager regression checks with a JDK 17 or newer. The default suite uses a local in-process repository and does not require network access; optional `real-central-jte` and `real-central-vaadin` modes verify the JTE and Vaadin/Tomcat graphs against Maven Central. The Vaadin mode also starts the generated probe with Node/npm/Bun removed from `PATH`:

```powershell
New-Item -ItemType Directory -Force .\build\dependency-test-classes | Out-Null
$sources = @((Get-ChildItem .\src -Filter *.java -File).FullName) + @((Get-ChildItem .\tests -Filter *.java -File).FullName)
& "$env:JAVA_HOME\bin\javac.exe" --release 17 -Xlint:all -d .\build\dependency-test-classes $sources
& "$env:JAVA_HOME\bin\java.exe" -cp .\build\dependency-test-classes DependencyManagementRegressionChecks
& "$env:JAVA_HOME\bin\java.exe" -cp .\build\dependency-test-classes DependencyManagementRegressionChecks real-central-jte
& "$env:JAVA_HOME\bin\java.exe" -cp .\build\dependency-test-classes DependencyManagementRegressionChecks real-central-vaadin
& "$env:JAVA_HOME\bin\java.exe" -cp .\build\dependency-test-classes WebTemplateRegressionChecks
```

On Linux, use the matching JDK commands:

```sh
mkdir -p build/dependency-test-classes
javac --release 17 -Xlint:all -d build/dependency-test-classes src/*.java tests/*.java
java -cp build/dependency-test-classes DependencyManagementRegressionChecks
java -cp build/dependency-test-classes DependencyManagementRegressionChecks real-central-jte
java -cp build/dependency-test-classes DependencyManagementRegressionChecks real-central-vaadin
java -cp build/dependency-test-classes WebTemplateRegressionChecks
```

`WebTemplateRegressionChecks` generates both web variants, restores and locks the Vaadin/Tomcat frontend graph from Maven Central, compiles and runs a generated site with an isolated PATH lacking Node/npm/Bun, and checks root/bundle/Flow Push responses, port diagnostics, and child cleanup using ephemeral ports. When Chrome, Chromium, or Edge is available (or selected with `JNEW_BROWSER`), the suite also uses a temporary headless browser profile to click the Vaadin button and verify the displayed server-side count; it reports an explicit skip if no supported browser is installed. It also checks the existing console and library templates and Git initialization without staging or commits.

Do not package a JAR created by manually archiving an existing `build/` directory: it may contain stale classes or test output. The default release packaging workflows independently compile into fresh temporary output and compare the complete entry set and every JAR entry's SHA-256 against that output. Linux prebuilt mode instead checks the supplied JAR's expected SHA-256, complete production class inventory, manifest, and resource contents against a fresh local production build; it then stages the no-follow copy and rechecks its hash and inventory in the final archive. Test classes, missing entries, duplicate or unsafe entries, and unexpected resources fail closed in either mode.

To smoke-test the generated application:

```powershell
java -jar .\jnew.jar new console -n SmokeApp
Push-Location SmokeApp
try { java -jar ..\jnew.jar build; java -jar ..\jnew.jar run }
finally { Pop-Location }
```

Run the Windows release smoke checks with `pwsh -NoProfile -File .\release-smoke.ps1`, followed by the current-user installer checks with `pwsh -NoProfile -File .\installer-smoke.ps1` (they temporarily replace registry PATH and ownership-hash values with isolated test values, then restore the originals). On Linux, run `sh ./linux-launcher-smoke.sh` and `sh ./linux-installer-smoke.sh`; the checks use standard shell utilities including `mktemp`, `cp`, `cmp`, `grep`, `sha256sum`, and `tar`. Current Linux smoke verification for this source tree has been performed in Ubuntu under WSL; a native Linux host run is not claimed here.

## Release packaging

Build `jnew.jar` once, then run `pwsh -NoProfile -File .\package-release.ps1` on Windows and `sh ./package-linux.sh` on Linux. The default Linux workflow freshly compiles production sources and requires the supplied JAR's complete contents to match; use the same JDK distribution and version as the original build. Different JDK versions can emit different class bytes even with `--release 17`, so a mismatch is rejected.

To package the exact Windows-built production JAR on Linux without recompiling its bytecode, copy that JAR to the Linux checkout and supply its SHA-256 from the trusted Windows build:

```powershell
(Get-FileHash .\jnew.jar -Algorithm SHA256).Hash
```

```sh
sh ./package-linux.sh --prebuilt-jar ../jnew.jar --sha256 "$JNEW_JAR_SHA256"
```

Set `JNEW_JAR_SHA256` to the hash obtained from Windows and transfer both the JAR and hash over a trusted channel. Prebuilt mode still compiles locally to check the complete production class inventory, rejects test classes, verifies the release manifest and all resources, and checks the supplied hash. It copies the no-follow staged JAR into the archive and verifies the hash and inventory again before publishing. The hash is an integrity pin, not a signature; trust depends on obtaining the expected value independently.

Each archive embeds the staged, verified JAR and rechecks its contents before publication. Windows rejects reparse-point inputs and output paths; Linux rejects symlinked release inputs and a symlinked `dist/` directory, and creates/publishes the archive from within the checked output directory. Failed validation leaves an existing valid archive untouched. The Windows archive contains the JAR, batch launcher, standalone batch installers, and their PowerShell helper. The Linux script sets executable permissions and verifies them in the archive. In WSL, package from a Linux filesystem checkout (such as `~/src/jnew`) because DrvFs mounts may not preserve POSIX permission bits.

The package scripts use path-based filesystem operations for staging and publication; they reject existing symlink/reparse paths and verify the embedded JAR after archive creation, but cannot provide atomic protection against a hostile process that concurrently swaps parent directories during those operations. Avoid concurrent changes to the checkout or `dist/` while packaging.

Run the standalone packaging regressions with `pwsh -NoProfile -File .\tests\PackageReleaseIntegrityRegression.ps1` on Windows and `sh ./tests/package-artifact-integrity-regression.sh` on Linux. They mutate real staged JARs, test prebuilt-JAR hash and path validation plus staging replacement, verify failed packages preserve existing archives, and test unsafe path rejection without running installers.

## Troubleshooting and safety

- Installers do not require Java to copy files. Install Java 17 or newer before running jnew; install a JDK if you also need `build` or `run`.
- If `jnew` is not recognized after installation, open a new terminal. On Linux, verify `~/.local/bin` is in PATH. On Windows, rerun installation and confirm the user PATH prompt, or add `%LOCALAPPDATA%\jnew` to the user PATH manually.
- Installers refuse to overwrite files they cannot verify as jnew-owned. If an installed file was edited, the uninstaller preserves it; review the error and remove the file manually only if you recognize it.
- Windows PATH changes re-read and compare the registry value before writing. The registry interface available to this Java tool has no atomic compare-and-swap, so a separate edit in the very small interval between comparison and write can still race. Failed installs do not roll PATH back; check the current user PATH and remove the jnew entry manually if it remains.
- Uninstall moves verified files into quarantine and checks them again before deletion. Java's portable filesystem APIs cannot make the final validation and delete conditional on the same file identity, so concurrent changes to the installation directory can still race; avoid editing it while install or uninstall is running.
- Windows transaction cleanup pins each artifact through a handle, verifies its volume/file identity and hash, then requests deletion through that same handle while denying concurrent write/delete sharing. It checks for a single hard link both when registering and immediately before deletion. If identity is unavailable or validation/deletion fails, the artifact is retained and reported. File identity is first captured after an artifact is created by existing path-based operations such as `File.Replace`; a replacement in that creation-to-registration interval cannot be distinguished if it has identical contents. A concurrent hard-link creation after the final link-count check is also not atomic with deletion. The later verify-to-delete path-replacement window is protected by handle sharing and deletion by handle.
- The Windows installer and registry cannot publish the marker and ownership hash as one atomic cross-store operation. Normal install and uninstall therefore continue to fail closed when those records disagree; abrupt termination can leave verified recovery artifacts and require the deliberate recovery procedure below. Rollback failures retain available evidence rather than treating a marker by itself as ownership proof.
- For an interrupted Windows transaction, use `recover` only with the matching official release bundle and SHA-256 values obtained independently from a trusted publisher channel. From that bundle directory, run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\windows-installer.ps1 -Action recover -ExpectedJarSha256 <trusted-jar-sha256> -ExpectedLauncherSha256 <trusted-launcher-sha256>`. The operation verifies the source and installed JAR and launcher against both pins, validates the installation path and directory entries, and only repairs the marker/registry pairing (or restores a missing payload from the pinned bundle); it never removes files or edits PATH. It does not trust marker hashes or `PathAdded` to authorize recovery; a well-formed but mismatching marker is preserved as a transaction backup and rebuilt only after both payloads match the independent pins. Rebuilt metadata records `PathAdded=false`; review the user PATH manually. Recovery preserves recognized transaction backups and refuses malformed marker records, modified payloads, reparse points, and unexpected entries without changing ownership state.
- Recovery cannot safely roll forward or roll back a transaction whose present JAR and launcher do not both match the same independently pinned release, or where the directory contains unexpected entries. Do not delete the retained files to force recovery; preserve them and have a human compare them with trusted release artifacts. Recovery is explicit and repeatable, not automatic, and cannot make the registry and filesystem transaction atomic against power loss.
- Linux installation refuses to replace files from a different jnew build; uninstall the existing copy before installing a different release.
- Linux installers do not edit shell configuration automatically. Add the printed PATH line to the startup file for your shell, then start a new shell.

## The Purpose

Java is a very capable language but has also acquired a reputation for being very verbose (often requiring excessive code to perform relatively simple tasks).

Whilst recent versions of Java have introduced some great features to assist in producing well structured and less verbose code, I believe there are further opportunities to enhance the Java developer experience without relying on our IDE.

To address these opportunities I created jnew, which i inspired from .NET's 'dotnet new' utility.

## Security behavior and limits

Project creation writes into a new staging directory, creates files without replacing existing files, and publishes the completed directory only if the destination is still free. Error output escapes terminal control characters.

Build and project inspection reject symbolic links, provider-reported filesystem reparse points, special files, and directories that cross a detectable filesystem boundary. Tree walks are limited to 50,000 entries; source input is limited to 10,000 Java files, 16 MiB per source file, and 256 MiB total. Compiled output is limited to 20,000 classes, 16 MiB per class, and 512 MiB total. Compilation has a 10-minute limit, and configuration is limited to 64 KiB. `jnew build` disables Java annotation processing and compiles a staged source snapshot. `jnew clean` removes regular `.class` files and empty directories; it preserves other files.

The `jnew.json` configuration is validated as JSON, rejects duplicate object keys and invalid `mainClass` values, and is bounded in size and nesting depth.

Java's portable filesystem APIs cannot identify every platform-specific reparse point or same-volume mount. On Windows, junction detection depends on the JDK filesystem provider reporting a link or `isOther` attribute; a same-volume mount reported as an ordinary directory may not be distinguishable. Avoid running build or clean on untrusted trees when the filesystem provider cannot report those boundaries. `jnew run` deliberately executes the selected application's code and is not a sandbox.

## License

This project is distributed under the MIT License. See [LICENSE](LICENSE).
