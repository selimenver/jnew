
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;

public final class ProjectGenerator {
    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super",
            "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null", "_", "var", "yield", "record", "sealed", "permits", "non-sealed",
            "module", "open", "opens", "exports", "requires", "transitive", "to", "uses", "provides", "with", "when"
    );

    private ProjectGenerator() { }

    public static void list() {
        System.out.println("Available templates:");
        System.out.println("  console  - Java application that prints Hello, World!");
        System.out.println("  library  - Reusable Java class with an example method");
    }

    public static int create(String template, String name) {
        return create(template, name, false);
    }

    public static int create(String template, String name, boolean initializeGit) {
        if (!template.equals("console") && !template.equals("library")) {
            return CommandParser.error("Unknown template '" + template + "'.", "Available templates: console, library.");
        }
        if (!isValidProjectName(name)) {
            return CommandParser.error("'" + name + "' is not a valid Java project name.", "Use a Java identifier (letters, digits, and underscores; do not start with a digit or use a keyword).");
        }
        Path parent = Path.of("").toAbsolutePath().normalize();
        Path root = parent.resolve(name);
        Path staging = null;
        try {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                return CommandParser.error("The path '" + root + "' already exists.", "Choose another project name; jnew does not overwrite existing files.");
            }
            if (initializeGit && !GitInitializer.isAvailable()) {
                return CommandParser.error("Git is unavailable, but --git was requested.", "Install Git and ensure git is on PATH, then retry.");
            }
            staging = Files.createTempDirectory(parent, ".jnew-project-");
            Files.createDirectory(staging.resolve("src"));
            if (template.equals("console")) writeConsole(staging);
            else writeLibrary(staging, name);
            writeNew(staging.resolve(".gitignore"), "build/\n*.class\n");
            writeNew(staging.resolve("README.md"), readme(name, template));
            if (initializeGit) {
                try {
                    GitInitializer.initialize(staging);
                } catch (IOException e) {
                    return CommandParser.error("Git initialization failed: " + e.getMessage(), "The project was not published; resolve the Git issue and retry.");
                }
            }
            // No REPLACE_EXISTING: if another process creates the destination, the move fails.
            Files.move(staging, root);
            System.out.println("Created " + template + " project '" + CommandParser.safeDisplay(name) + "'.");
            return 0;
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return CommandParser.error("The path '" + root + "' already exists.", "Choose another project name; jnew does not overwrite existing files.");
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not create project '" + name + "': " + e.getMessage(), "Check that the destination is writable and try again.");
        } finally {
            // If publication failed, clean only our random staging directory without following links.
            try {
                if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(staging);
            } catch (IOException | SecurityException e) {
                System.err.println("Warning: could not remove temporary project files: " + e.getMessage());
            }
        }
    }

    static boolean isValidProjectName(String name) {
        if (name == null || name.isEmpty() || JAVA_KEYWORDS.contains(name)) return false;
        int first = name.codePointAt(0);
        if (!Character.isJavaIdentifierStart(first)) return false;
        for (int i = Character.charCount(first); i < name.length();) {
            int codePoint = name.codePointAt(i);
            if (!Character.isJavaIdentifierPart(codePoint)) return false;
            i += Character.charCount(codePoint);
        }
        return true;
    }

    private static void writeConsole(Path root) throws IOException {
        writeNew(root.resolve("src").resolve("Main.java"), """
                public class Main {
                    public static void main(String[] args) {
                        System.out.println("Hello, World!");
                    }
                }
                """);
    }

    private static void writeLibrary(Path root, String name) throws IOException {
        writeNew(root.resolve("src").resolve(name + ".java"), """
                /** Example API for the %s library. */
                public final class %s {
                    private %s() { }

                    public static String hello() {
                        return "Hello from %s!";
                    }
                }
                """.formatted(name, name, name, name));
    }

    private static void writeNew(Path file, String contents) throws IOException {
        Files.writeString(file, contents, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static void deleteTreeNoFollow(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String readme(String name, String template) {
        String description = template.equals("console")
                ? "Run the application with `jnew run`. It prints `Hello, World!`."
                : "This library has no application entry point. Add it to another Java project's classpath, then call `" + name + ".hello()`.";
        return """
                # %s

                A Java %s project created with jnew.

                ## Build

                From this directory, run `jnew build` (or compile with `javac -d build src/*.java`).

                ## Run or use

                %s
                """.formatted(name, template, description);
    }
}
