import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

public final class ProjectManager {
    private ProjectManager() { }

    public static int clean() {
        Path buildDir = Path.of("build").toAbsolutePath().normalize();
        if (!Files.exists(buildDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            System.out.println("Nothing to clean; 'build' does not exist.");
            return 0;
        }
        if (!Files.isDirectory(buildDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return CommandParser.error("The build path exists but is not a directory.", "Move or rename that file, then retry clean.");
        }
        if (Files.isSymbolicLink(buildDir) || !buildDir.getParent().equals(Path.of("").toAbsolutePath().normalize())) {
            return CommandParser.error("Refusing to clean an unsafe build path.", "Run clean from the project directory and ensure build is a regular directory.");
        }
        try {
            Files.walkFileTree(buildDir, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.delete(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            System.out.println("Removed generated build output.");
            return 0;
        } catch (IOException e) {
            return CommandParser.error("Could not clean build output: " + e.getMessage(), "Check file permissions and retry.");
        }
    }

    public static int info() {
        Path current = Path.of("").toAbsolutePath().normalize();
        Path source = current.resolve("src");
        long count;
        try {
            count = ProjectBuilder.countSources(source);
        } catch (IOException e) {
            return CommandParser.error("Could not inspect source directory: " + e.getMessage(), null);
        }
        String projectName = current.getFileName() == null ? current.toString() : current.getFileName().toString();
        boolean console = false;
        if (Files.isDirectory(source)) {
            try (var files = Files.walk(source)) {
                console = files.filter(Files::isRegularFile).filter(file -> file.toString().endsWith(".java"))
                        .anyMatch(ProjectManager::containsMainSignature);
            } catch (IOException e) {
                return CommandParser.error("Could not inspect Java sources: " + e.getMessage(), null);
            }
        }
        boolean compilerAvailable = ProjectBuilder.isCompilerAvailable();
        boolean buildable = count > 0 && compilerAvailable;
        System.out.println("Project: " + projectName);
        System.out.println("Type: " + (count == 0 ? "unknown" : console ? "console/application" : "library (or application without a detectable main method)"));
        System.out.println("Java sources: " + count);
        System.out.println("Build directory: " + current.resolve("build"));
        System.out.println("Appears buildable: " + (buildable ? "yes" : "no"));
        if (count > 0 && !compilerAvailable) System.out.println("Reason: javac was not found on PATH.");
        return 0;
    }

    private static boolean containsMainSignature(Path file) {
        try {
            String source = Files.readString(file);
            return source.matches("(?s).*\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s*\\[\\s*\\]\\s*\\w*\\s*\\).*" )
                    || source.matches("(?s).*\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s*\\.\\s*\\.\\s*\\.\\s*\\w*\\s*\\).*" );
        } catch (IOException e) {
            return false;
        }
    }
}
