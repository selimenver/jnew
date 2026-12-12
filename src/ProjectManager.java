import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;

public final class ProjectManager {
    private ProjectManager() { }

    public static int clean() {
        Path buildDir = Path.of("build").toAbsolutePath().normalize();
        try {
            if (!Files.exists(buildDir, LinkOption.NOFOLLOW_LINKS)) {
                System.out.println("Nothing to clean; 'build' does not exist.");
                return 0;
            }
            if (!Files.isDirectory(buildDir, LinkOption.NOFOLLOW_LINKS)) {
                return CommandParser.error("The build path exists but is not a directory.", "Move or rename that file, then retry clean.");
            }
            ProjectFileSafety.TreeSnapshot tree = ProjectFileSafety.inspectTree(buildDir, buildDir.getParent(), ProjectFileSafety.MAX_BUILD_TREE_BYTES);
            for (Path file : tree.files()) {
                if (file.getFileName().toString().endsWith(".class")) {
                    BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    ProjectFileSafety.rejectSpecial(file, attributes);
                    if (!attributes.isRegularFile()) throw new IOException("Not a regular class file: " + file);
                    Files.delete(file);
                }
            }
            ArrayList<Path> directories = new ArrayList<>(tree.directories());
            directories.sort(Comparator.comparingInt(Path::getNameCount).reversed());
            for (Path directory : directories) {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var children = Files.newDirectoryStream(directory)) {
                    if (!children.iterator().hasNext()) Files.delete(directory);
                }
            }
            System.out.println("Removed generated class files; preserved non-class files and non-empty directories.");
            return 0;
        } catch (IOException | ArithmeticException | SecurityException e) {
            return CommandParser.error("Could not clean build output: " + e.getMessage(), "Check file permissions and retry.");
        }
    }

    public static int info() {
        Path current = Path.of("").toAbsolutePath().normalize();
        Path source = current.resolve("src");
        long count;
        try {
            count = ProjectBuilder.countSources(source);
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not inspect source directory: " + e.getMessage(), null);
        }
        String projectName = current.getFileName() == null ? current.toString() : current.getFileName().toString();
        boolean console = false;
        if (count > 0) {
            try {
                ProjectFileSafety.TreeSnapshot tree = ProjectFileSafety.inspectTree(source, current, ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES);
                for (Path file : tree.files()) {
                    if (file.getFileName().toString().endsWith(".java") && containsMainSignature(file)) {
                        console = true;
                        break;
                    }
                }
            } catch (IOException | SecurityException e) {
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
            byte[] bytes;
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes((int) ProjectFileSafety.MAX_INFO_SOURCE_BYTES + 1);
            }
            if (bytes.length > ProjectFileSafety.MAX_INFO_SOURCE_BYTES) return false;
            String source = new String(bytes, StandardCharsets.UTF_8);
            return source.matches("(?s).*\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s*\\[\\s*\\]\\s*\\w*\\s*\\).*" )
                    || source.matches("(?s).*\\bpublic\\s+static\\s+void\\s+main\\s*\\(\\s*String\\s*\\.\\s*\\.\\s*\\.\\s*\\w*\\s*\\).*" );
        } catch (IOException | SecurityException e) {
            return false;
        }
    }
}
