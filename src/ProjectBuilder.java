import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class ProjectBuilder {
    private static final long COMPILER_GRACEFUL_TERMINATION_MILLIS = 1_000;
    private static final long COMPILER_FORCED_TERMINATION_MILLIS = 5_000;

    private ProjectBuilder() { }

    public static int build() {
        return build(Path.of("").toAbsolutePath().normalize());
    }

    static int build(Path projectRoot) {
        projectRoot = projectRoot.toAbsolutePath().normalize();
        Path sourceDir = projectRoot.resolve("src");
        Path buildDir = projectRoot.resolve("build");
        ProjectFileSafety.TreeSnapshot sourceTree;
        Process compiler = null;
        try {
            if (!Files.exists(sourceDir, LinkOption.NOFOLLOW_LINKS)) {
                return CommandParser.error("Source directory 'src' was not found.", "Create src and add at least one .java file.");
            }
            sourceTree = ProjectFileSafety.inspectTree(sourceDir, projectRoot, ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES);
        } catch (IOException | ArithmeticException | SecurityException e) {
            return CommandParser.error("Could not safely inspect source files: " + e.getMessage(), "Remove links, special files, or excess source data, then retry.");
        }

        List<Path> sources = new ArrayList<>();
        long totalSourceBytes = 0;
        for (Path file : sourceTree.files()) {
            if (!file.getFileName().toString().endsWith(".java")) continue;
            try {
                long size = Files.size(file);
                if (size > ProjectFileSafety.MAX_SOURCE_FILE_BYTES) {
                    return CommandParser.error("Source file exceeds the 16 MiB limit: " + sourceDir.relativize(file), null);
                }
                totalSourceBytes = Math.addExact(totalSourceBytes, size);
            } catch (IOException | ArithmeticException | SecurityException e) {
                return CommandParser.error("Could not inspect source file '" + file + "': " + e.getMessage(), null);
            }
            sources.add(file);
            if (sources.size() > ProjectFileSafety.MAX_SOURCE_FILES) {
                return CommandParser.error("Project exceeds the 10,000 Java source file limit.", "Split the project or remove generated sources before building.");
            }
        }
        if (sources.isEmpty()) {
            return CommandParser.error("No Java source files were found under 'src'.", "Add at least one .java file, then run 'jnew build' again.");
        }
        if (totalSourceBytes > ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES) {
            return CommandParser.error("Project sources exceed the 256 MiB total size limit.", "Reduce or split the source tree before building.");
        }

        ProjectFileSafety.TreeSnapshot existingBuild = null;
        try {
            if (Files.exists(buildDir, LinkOption.NOFOLLOW_LINKS)) {
                existingBuild = ProjectFileSafety.inspectTree(buildDir, projectRoot, ProjectFileSafety.MAX_BUILD_TREE_BYTES);
            }
        } catch (IOException | ArithmeticException | SecurityException e) {
            return CommandParser.error("Could not safely use the existing build directory: " + e.getMessage(), "Remove links, mount points, or special files from build before retrying.");
        }

        Path stagingRoot;
        try {
            stagingRoot = Files.createTempDirectory(projectRoot, ".jnew-build-");
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not create a private build staging directory: " + e.getMessage(), null);
        }
        Path stagedSources = stagingRoot.resolve("sources");
        Path staging = stagingRoot.resolve("classes");
        DependencyManager.StagedClassPath dependencyClassPath = null;
        boolean retainBuildStaging = false;

        try {
            try {
                dependencyClassPath = DependencyManager.classPathForBuild(projectRoot);
            } catch (IOException | SecurityException e) {
                return CommandParser.error("Could not verify project dependencies: " + e.getMessage(), null);
            }
            List<Path> dependencyJars = dependencyClassPath.paths();
            Files.createDirectory(stagedSources);
            Files.createDirectory(staging);
            List<Path> stagedSourceFiles = stageSources(sourceDir, sourceTree.files(), stagedSources);
            ProjectFileSafety.inspectTree(stagedSources, projectRoot, ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES);
            ProjectFileSafety.inspectTree(staging, projectRoot, ProjectFileSafety.MAX_BUILD_TREE_BYTES);
            List<String> command = new ArrayList<>();
            command.add(javaTool("javac"));
            command.add("-proc:none");
            command.add("--release");
            command.add("17");
            if (!dependencyJars.isEmpty()) {
                command.add("-classpath");
                command.add(DependencyManager.classPathString(staging, dependencyJars));
            }
            command.add("-d");
            command.add(staging.toString());
            for (Path source : stagedSourceFiles) command.add(source.toString());
            System.out.println("Building " + sources.size() + " Java source file(s)...");
            dependencyClassPath.verify();
            compiler = new ProcessBuilder(command).inheritIO().start();
            dependencyClassPath.trackProcess(compiler);
            if (!compiler.waitFor(10, java.util.concurrent.TimeUnit.MINUTES)) {
                ProjectRunner.ProcessTermination termination = stopProcess(compiler);
                retainBuildStaging = !termination.terminated();
                String message = termination.terminated()
                        ? "Compilation exceeded the 10-minute time limit."
                        : "Compilation exceeded the 10-minute time limit and javac could not be confirmed stopped; build staging will be retained at '"
                                + stagingRoot + "'.";
                return CommandParser.error(message, "Reduce the project size or complexity and try again.");
            }
            int result = compiler.exitValue();
            if (result != 0) {
                return CommandParser.error("Compilation failed (javac exit code " + result + ").", "Fix the compiler errors above and run 'jnew build' again.");
            }
            if (existingBuild != null) preserveNonClassFiles(existingBuild, staging);
            validateClassOutput(staging, projectRoot);
            publishBuild(projectRoot, staging, buildDir, existingBuild != null);
            System.out.println("Build succeeded. Classes are in 'build'.");
            return 0;
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            return CommandParser.error("Could not safely build the project: " + e.getMessage(), "Check permissions and remove conflicting build paths before retrying.");
        } catch (InterruptedException e) {
            ProjectRunner.ProcessTermination termination = compiler == null
                    ? new ProjectRunner.ProcessTermination(true, false) : stopProcess(compiler);
            retainBuildStaging = !termination.terminated();
            Thread.currentThread().interrupt();
            String message = termination.terminated()
                    ? "Build was interrupted."
                    : "Build was interrupted; javac could not be confirmed stopped, so build staging will be retained at '"
                            + stagingRoot + "'.";
            return CommandParser.error(message, null);
        } finally {
            if (dependencyClassPath != null) {
                try { dependencyClassPath.close(); }
                catch (IOException e) { System.err.println("Warning: could not remove staged dependency JARs: " + e.getMessage()); }
            }
            if (retainBuildStaging || compiler != null && compiler.isAlive()) {
                System.err.println("Warning: javac may still be using build staging; retained at '" + stagingRoot + "'.");
            } else {
                try { deleteTreeNoFollow(stagingRoot); }
                catch (IOException e) { System.err.println("Warning: could not remove build staging directory '" + stagingRoot + "': " + e.getMessage()); }
            }
        }
    }

    static long countSources(Path sourceDir) throws IOException {
        if (!Files.exists(sourceDir, LinkOption.NOFOLLOW_LINKS)) return 0;
        Path root = sourceDir.toAbsolutePath().normalize().getParent();
        ProjectFileSafety.TreeSnapshot tree = ProjectFileSafety.inspectTree(sourceDir, root, ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES);
        long count = 0;
        for (Path file : tree.files()) {
            if (file.getFileName().toString().endsWith(".java")) {
                if (Files.size(file) > ProjectFileSafety.MAX_SOURCE_FILE_BYTES) throw new IOException("Source file exceeds the 16 MiB limit: " + file);
                if (++count > ProjectFileSafety.MAX_SOURCE_FILES) throw new IOException("Source tree exceeds the 10,000 Java source file limit.");
            }
        }
        return count;
    }

    static boolean isCompilerAvailable() {
        Process probe = null;
        try {
            probe = new ProcessBuilder(javaTool("javac"), "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!probe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                return false;
            }
            return probe.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (SecurityException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (probe != null) probe.destroyForcibly();
            return false;
        }
    }

    static String javaTool(String name) {
        String executable = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win") ? name + ".exe" : name;
        Path bundled = Path.of(System.getProperty("java.home"), "bin", executable);
        return Files.isRegularFile(bundled) && Files.isExecutable(bundled) ? bundled.toString() : name;
    }

    static ProjectRunner.ProcessTermination stopProcess(Process process) {
        return stopProcess(process, COMPILER_GRACEFUL_TERMINATION_MILLIS, COMPILER_FORCED_TERMINATION_MILLIS);
    }

    static ProjectRunner.ProcessTermination stopProcess(Process process, long gracefulTimeoutMillis, long forcedTimeoutMillis) {
        ProjectRunner.ProcessTermination termination = ProjectRunner.terminateProcess(process, gracefulTimeoutMillis, forcedTimeoutMillis);
        if (termination.interrupted()) Thread.currentThread().interrupt();
        return termination;
    }

    private static void preserveNonClassFiles(ProjectFileSafety.TreeSnapshot oldBuild, Path staging) throws IOException {
        for (Path directory : oldBuild.directories()) {
            Path relative = oldBuild.root().relativize(directory);
            if (!relative.toString().isEmpty()) Files.createDirectories(staging.resolve(relative));
        }
        for (Path file : oldBuild.files()) {
            if (file.getFileName().toString().endsWith(".class")) continue;
            var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(file, attributes);
            if (!attributes.isRegularFile()) throw new IOException("Unexpected non-regular build file: " + file);
            Path target = staging.resolve(oldBuild.root().relativize(file));
            Files.createDirectories(target.getParent());
            Files.copy(file, target, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private static List<Path> stageSources(Path sourceRoot, List<Path> files, Path stagingRoot) throws IOException {
        List<Path> staged = new ArrayList<>();
        long totalBytes = 0;
        List<Path> orderedFiles = files.stream().sorted(Comparator.comparing(file ->
                sourceRoot.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/"))).toList();
        for (Path source : orderedFiles) {
            if (!source.getFileName().toString().endsWith(".java")) continue;
            var attributes = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(source, attributes);
            if (!attributes.isRegularFile() || attributes.size() > ProjectFileSafety.MAX_SOURCE_FILE_BYTES) {
                throw new IOException("Source changed or exceeded its limit while staging: " + source);
            }
            Path destination = stagingRoot.resolve(sourceRoot.relativize(source));
            Files.createDirectories(destination.getParent());
            long copiedBytes = 0;
            try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
                 OutputStream output = Files.newOutputStream(destination, java.nio.file.StandardOpenOption.CREATE_NEW,
                         java.nio.file.StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[8_192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    copiedBytes += read;
                    totalBytes += read;
                    if (copiedBytes > ProjectFileSafety.MAX_SOURCE_FILE_BYTES
                            || totalBytes > ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES) {
                        throw new IOException("Source changed or exceeded the input size limit while staging: " + source);
                    }
                    output.write(buffer, 0, read);
                }
            }
            var copiedAttributes = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(destination, copiedAttributes);
            if (!copiedAttributes.isRegularFile() || copiedAttributes.size() > ProjectFileSafety.MAX_SOURCE_FILE_BYTES) {
                throw new IOException("Could not safely stage source file: " + source);
            }
            staged.add(destination);
        }
        return staged;
    }

    private static void validateClassOutput(Path classes, Path projectRoot) throws IOException {
        ProjectFileSafety.TreeSnapshot output = ProjectFileSafety.inspectTree(classes, projectRoot, ProjectFileSafety.MAX_BUILD_TREE_BYTES);
        int count = 0;
        long bytes = 0;
        for (Path file : output.files()) {
            if (!file.getFileName().toString().endsWith(".class")) continue;
            long size = Files.size(file);
            if (++count > ProjectFileSafety.MAX_COMPILED_CLASSES || size > ProjectFileSafety.MAX_CLASS_FILE_BYTES
                    || size > ProjectFileSafety.MAX_TOTAL_CLASS_BYTES - bytes) {
                throw new IOException("Compiled output exceeds the configured class count or size limits.");
            }
            bytes += size;
        }
    }

    private static void publishBuild(Path projectRoot, Path staging, Path buildDir, boolean hadBuild) throws IOException {
        if (!hadBuild) {
            Files.move(staging, buildDir);
            return;
        }
        Path backup = projectRoot.resolve(".jnew-build-backup-" + UUID.randomUUID());
        Files.move(buildDir, backup);
        try {
            ProjectFileSafety.inspectTree(backup, projectRoot, ProjectFileSafety.MAX_BUILD_TREE_BYTES);
            Files.move(staging, buildDir);
        } catch (IOException e) {
            if (!Files.exists(buildDir, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.move(backup, buildDir); }
                catch (IOException restoreError) { e.addSuppressed(restoreError); }
            }
            throw e;
        }
        try {
            deleteTreeNoFollow(backup);
        } catch (IOException e) {
            System.err.println("Warning: build succeeded, but old build backup remains at '" + backup + "': " + e.getMessage());
        }
    }

    private static void deleteTreeNoFollow(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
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
}
