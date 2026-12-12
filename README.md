# jnew

`jnew` is a small Java command-line tool inspired by `dotnet new`. It creates starter projects, compiles Java source files, and runs applications.

## Requirements

- JDK 17 or newer for `jnew build` and `jnew run` (`java` and `javac` must be on `PATH`).
- Windows users can call the included `jnew.bat` launcher from PowerShell or Command Prompt.

## Installation

Place `jnew.jar` and `jnew.bat` in the same directory. On Windows, open **Environment Variables** from System Properties, select your user `Path`, choose **Edit**, and add the full directory containing both files. Open a new terminal and run `jnew --help`. You can also invoke the JAR directly with `java -jar jnew.jar`.

## Commands

| Command | Description |
| --- | --- |
| `jnew --help` or `jnew -h` | Show help; help is also shown when no arguments are supplied. |
| `jnew --version` or `jnew -v` | Show the jnew version. |
| `jnew list` | List the available templates. |
| `jnew new console -n MyApp` | Create a console application. |
| `jnew new library -n MyLibrary` | Create a reusable Java library. |
| `jnew build` | Compile Java files recursively from `src` into `build`. |
| `jnew run` | Build and run the single detected entry point. |
| `jnew run --main example.app.Main` | Build and run the selected fully qualified class. |
| `jnew clean` | Remove the current project's generated `build` directory. |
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

Build and run commands operate on the current working directory. A typical console project looks like:

```text
MyApp/
├── src/
│   └── Main.java
├── .gitignore
└── README.md
```

## Build jnew from source

From the repository root in PowerShell:

```powershell
New-Item -ItemType Directory -Force build | Out-Null
javac --release 17 -d build src\*.java
jar --create --file jnew.jar --manifest MANIFEST.MF -C build .
java -jar jnew.jar --version
```

To smoke-test the generated application:

```powershell
java -jar .\jnew.jar new console -n SmokeApp
Push-Location SmokeApp
try { java -jar ..\jnew.jar build; java -jar ..\jnew.jar run }
finally { Pop-Location }
```

Run the release smoke checks with `pwsh -NoProfile -File .\release-smoke.ps1`.

## The Purpose
Java is a very capable language but has also acquired a reputation for being very verbose (often requiring excessive code to perform relatively simple tasks).
Whilst recent versions of Java have introduced some great features to assist in producing well structured and less verbose code, I believe there are further opportunities to enhance the Java developer experience without relying on our IDE.
To address these opportunities I created jnew, which i inspired from .NET's 'dotnet new' utility.

## License

This project is distributed under the MIT License. See [LICENSE](LICENSE).
