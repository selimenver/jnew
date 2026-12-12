
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
        if (!template.equals("console") && !template.equals("library")) {
            return CommandParser.error("Unknown template '" + template + "'.", "Available templates: console, library.");
        }
        if (!isValidProjectName(name)) {
            return CommandParser.error("'" + name + "' is not a valid Java project name.", "Use a Java identifier (letters, digits, and underscores; do not start with a digit or use a keyword).");
        }
        Path root = Path.of(name);
        if (Files.exists(root)) {
            return CommandParser.error("The path '" + root + "' already exists.", "Choose another project name; jnew does not overwrite existing files.");
        }
        try {
            Files.createDirectory(root);
            Files.createDirectories(root.resolve("src"));
            if (template.equals("console")) writeConsole(root);
            else writeLibrary(root, name);
            Files.writeString(root.resolve(".gitignore"), "build/\n*.class\n");
            Files.writeString(root.resolve("README.md"), readme(name, template));
            System.out.println("Created " + template + " project '" + name + "'.");
            return 0;
        } catch (IOException e) {
            return CommandParser.error("Could not create project '" + name + "': " + e.getMessage(), "Check that the destination is writable and try again.");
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
        Files.writeString(root.resolve("src").resolve("Main.java"), """
                public class Main {
                    public static void main(String[] args) {
                        System.out.println("Hello, World!");
                    }
                }
                """);
    }

    private static void writeLibrary(Path root, String name) throws IOException {
        Files.writeString(root.resolve("src").resolve(name + ".java"), """
                /** Example API for the %s library. */
                public final class %s {
                    private %s() { }

                    public static String hello() {
                        return "Hello from %s!";
                    }
                }
                """.formatted(name, name, name, name));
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
