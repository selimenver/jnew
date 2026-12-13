# jnew

`jnew` is a small Java command-line tool inspired by `dotnet new`. It creates starter projects, compiles Java source files, and runs applications.

## Requirements

- Java 17 or newer is required. `java` must be on `PATH` to use either launcher; `javac` must also be on `PATH` for `jnew build` and `jnew run`.
- Supported operating systems: Windows and Linux.

## Installation

### Windows

For a first-time install, extract `jnew-windows.zip`, open the extracted `jnew-windows` folder, and double-click `install.bat`. It installs to `%LOCALAPPDATA%\jnew`, asks before adding that directory to the current user's PATH, and never changes the system PATH. Open a new terminal after installation. `uninstall.bat` removes only unchanged files recorded as jnew-owned and removes the PATH entry only if the installer added it; it asks for confirmation and leaves unrelated files in place. Use the matching Windows release's `uninstall.bat` or JAR to uninstall; payload hashes are checked against that release. Windows installation can upgrade an older owned install, but a newer uninstaller will refuse an older payload rather than weaken that check.

You can also run `java -jar jnew.jar install` or `java -jar jnew.jar uninstall` from a directory containing `jnew.jar` and `jnew.bat`. These commands use the same per-user location and ownership checks.

For manual installation, place `jnew.jar` and `jnew.bat` in one directory and add that directory to your user PATH through Windows Environment Variables. The included batch launcher remains the Windows command entry point. You can invoke the JAR directly with `java -jar jnew.jar`.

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
| `jnew new console -n MyApp --git` | Create a console application and initialize an empty Git repository. |
| `jnew new library -n MyLibrary --git` | Create a library and initialize an empty Git repository. |
| `jnew build` | Compile Java files recursively from `src` into `build`. |
| `jnew run` | Build and run the single detected entry point. |
| `jnew run --main example.app.Main` | Build and run the selected fully qualified class. |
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

## Generated projects

Each generated project contains `src`, `.gitignore`, and `README.md`. Console projects print `Hello, World!`. Library projects contain an example public class and `hello()` method. Project names must be valid Java identifiers. jnew will not overwrite an existing path.

The optional `--git` flag requires Git to be installed and available on `PATH`. jnew initializes the repository in the generated project; it does not stage files or create a commit. If Git is unavailable or initialization fails, generation fails and the incomplete project is discarded.

Build and run commands operate on the current working directory. A typical console project looks like:

```text
MyApp/
├── src/
│   └── Main.java
├── .gitignore
└── README.md
```

## Build jnew from source

From the repository root on Windows, in PowerShell:

```powershell
New-Item -ItemType Directory -Force build | Out-Null
javac --release 17 -d build src\*.java
jar --create --file jnew.jar --manifest MANIFEST.MF -C build .
java -jar jnew.jar --version
```

On Linux, from the repository root:

```sh
mkdir -p build
javac --release 17 -d build src/*.java
jar --create --file jnew.jar --manifest MANIFEST.MF -C build .
chmod +x jnew
./jnew --version
```

To smoke-test the generated application:

```powershell
java -jar .\jnew.jar new console -n SmokeApp
Push-Location SmokeApp
try { java -jar ..\jnew.jar build; java -jar ..\jnew.jar run }
finally { Pop-Location }
```

Run the Windows release smoke checks with `pwsh -NoProfile -File .\release-smoke.ps1`, followed by the current-user installer checks with `pwsh -NoProfile -File .\installer-smoke.ps1` (they temporarily replace registry PATH and ownership-hash values with isolated test values, then restore the originals). On Linux, run `sh ./linux-launcher-smoke.sh` and `sh ./linux-installer-smoke.sh`; the checks use standard shell utilities including `mktemp`, `cp`, `cmp`, `grep`, `sha256sum`, and `tar`. Current Linux smoke verification for this source tree has been performed in Ubuntu under WSL; a native Linux host run is not claimed here.

## Release packaging

On Windows, run `pwsh -NoProfile -File .\package-release.ps1` to create `dist/jnew-windows.zip`. It contains the JAR, batch launcher, standalone batch installers, and their PowerShell helper. On Linux, run `sh ./package-linux.sh` to create `dist/jnew-linux.tar.gz`; the script sets executable permissions and verifies them in the archive. In WSL, run it from a Linux filesystem checkout (such as `~/src/jnew`) because DrvFs mounts may not preserve POSIX permission bits. Both archives keep the matching launcher and JAR together.

## Troubleshooting and safety

- Installers do not require Java to copy files. Install Java 17 or newer before running jnew; install a JDK if you also need `build` or `run`.
- If `jnew` is not recognized after installation, open a new terminal. On Linux, verify `~/.local/bin` is in PATH. On Windows, rerun installation and confirm the user PATH prompt, or add `%LOCALAPPDATA%\jnew` to the user PATH manually.
- Installers refuse to overwrite files they cannot verify as jnew-owned. If an installed file was edited, the uninstaller preserves it; review the error and remove the file manually only if you recognize it.
- Windows PATH changes re-read and compare the registry value before writing. The registry interface available to this Java tool has no atomic compare-and-swap, so a separate edit in the very small interval between comparison and write can still race. Failed installs do not roll PATH back; check the current user PATH and remove the jnew entry manually if it remains.
- Uninstall moves verified files into quarantine and checks them again before deletion. Java's portable filesystem APIs cannot make the final validation and delete conditional on the same file identity, so concurrent changes to the installation directory can still race; avoid editing it while install or uninstall is running.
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
