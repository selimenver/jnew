
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

public final class ProjectBuilder {
    private ProjectBuilder() { }

    public static int build() {
        Path sourceDir = Path.of("src").toAbsolutePath().normalize();
        Path buildDir = Path.of("build").toAbsolutePath().normalize();
        if (!Files.isDirectory(sourceDir)) {
            return CommandParser.error("Source directory 'src' was not found.", "Create src and add at least one .java file.");
        }
        if (Files.isSymbolicLink(buildDir)) {
            return CommandParser.error("Build path 'build' is a symbolic link.", "Choose a regular build directory to keep generated output contained.");
        }

        List<Path> sources = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(sourceDir)) {
            paths.filter(Files::isRegularFile).filter(path -> path.getFileName().toString().endsWith(".java")).forEach(sources::add);
        } catch (IOException e) {
            return CommandParser.error("Could not read source files: " + e.getMessage(), null);
        }
        if (sources.isEmpty()) {
            return CommandParser.error("No Java source files were found under 'src'.", "Add at least one .java file, then run 'jnew build' again.");
        }

        try {
            Files.createDirectories(buildDir);
            removeClassFiles(buildDir);
            List<String> command = new ArrayList<>();
            command.add("javac");
            command.add("--release");
            command.add("17");
            command.add("-d");
            command.add(buildDir.toString());
            for (Path source : sources) command.add(source.toString());
            System.out.println("Building " + sources.size() + " Java source file(s)...");
            int result = new ProcessBuilder(command).inheritIO().start().waitFor();
            if (result == 0) {
                System.out.println("Build succeeded. Classes are in 'build'.");
                return 0;
            }
            return CommandParser.error("Compilation failed (javac exit code " + result + ").", "Fix the compiler errors above and run 'jnew build' again.");
        } catch (IOException e) {
            String hint = e.getMessage() != null && e.getMessage().toLowerCase().contains("createprocess")
                    ? "Install a JDK 17 or newer and make sure javac is on PATH."
                    : "Make sure javac is executable and on PATH, and that a JDK 17 or newer is installed.";
            return CommandParser.error("Could not run the Java compiler: " + e.getMessage(), hint);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CommandParser.error("Build was interrupted.", null);
        }
    }

    static long countSources(Path sourceDir) throws IOException {
        if (!Files.isDirectory(sourceDir)) return 0;
        try (Stream<Path> paths = Files.walk(sourceDir)) {
            return paths.filter(Files::isRegularFile).filter(path -> path.getFileName().toString().endsWith(".java")).count();
        }
    }

    static boolean isCompilerAvailable() {
        try {
            return new ProcessBuilder("javac", "-version").redirectErrorStream(true).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void removeClassFiles(Path buildDir) throws IOException {
        Files.walkFileTree(buildDir, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (file.getFileName().toString().endsWith(".class")) Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
