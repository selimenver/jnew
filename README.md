# jnew

`jnew` is a small Java command-line tool inspired by `dotnet new`. It creates starter projects, compiles Java source files, and runs applications.

## Requirements

- Java 17 or newer is required. `java` must be on `PATH` to use either launcher; `javac` must also be on `PATH` for `jnew build` and `jnew run`.

## Installation

### Windows

Place `jnew.jar` and `jnew.bat` in the same directory. Open **Environment Variables** from System Properties, select your user `Path`, choose **Edit**, and add the full directory containing both files. Open a new PowerShell or Command Prompt window and run `jnew --help`. The included `jnew.bat` launcher remains the Windows command entry point. You can also invoke the JAR directly with `java -jar jnew.jar`.

### Linux

Place the `jnew` shell launcher and `jnew.jar` together in a directory, for example `$HOME/.local/bin`. Make the launcher executable and run it:

```sh
chmod +x "$HOME/.local/bin/jnew"
"$HOME/.local/bin/jnew" --help
```

Add that directory to your `PATH` if it is not already there, then you can run `jnew --help` from any working directory. Keep `jnew` and `jnew.jar` side by side: the launcher locates the JAR relative to its own location, independent of the current directory. Java 17 or newer must be installed and available as `java` on `PATH`.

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

Run the Windows release smoke checks with `pwsh -NoProfile -File .\release-smoke.ps1`. On Linux, run the launcher checks with `sh ./linux-launcher-smoke.sh` (the script needs `mktemp`, `cp`, `cmp`, and `grep`).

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
