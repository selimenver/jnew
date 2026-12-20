import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ProjectBuilder {
    private static final long COMPILER_GRACEFUL_TERMINATION_MILLIS = 1_000;
    private static final long COMPILER_FORCED_TERMINATION_MILLIS = 5_000;
    private static final String MANAGED_RESOURCES_FILE = ".jnew-managed-resources";
    private static final String MANAGED_RESOURCES_HEADER = "jnew-managed-resources-v1\n";
    private static final long MAX_MANAGED_RESOURCES_FILE_BYTES = 16L * 1024 * 1024;
    private static final int MAX_COMPILER_OUTPUT_BYTES = 1024 * 1024;
    private static final Pattern COMPILER_DIAGNOSTIC = Pattern.compile(
            "^(.+\\.java):(\\d+)(?::(\\d+))?:\\s+(error|warning):\\s+(.+)$");
    private static final Pattern MISSING_JTE_PACKAGE = Pattern.compile(
            "package (gg\\.jte(?:\\.[\\w$]+)*) does not exist");
    private static final Pattern MISSING_CLASS = Pattern.compile("(?m)^\\s*symbol:\\s+class\\s+([\\w$]+)\\s*$");
    private static final Pattern JTE_IMPORT = Pattern.compile(
            "(?m)^\\s*import\\s+(?:static\\s+)?gg\\.jte(?:\\.[\\w$]+)*\\.([A-Za-z_$][\\w$]*)\\s*;");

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
        Map<String, String> previousManagedResources = Map.of();
        try {
            if (Files.exists(buildDir, LinkOption.NOFOLLOW_LINKS)) {
                existingBuild = ProjectFileSafety.inspectTree(buildDir, projectRoot, ProjectFileSafety.MAX_BUILD_TREE_BYTES);
                previousManagedResources = readManagedResources(existingBuild);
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
        CompilerOutputCapture compilerOutput = null;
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
            compiler = new ProcessBuilder(command).redirectErrorStream(true).start();
            compilerOutput = new CompilerOutputCapture(compiler);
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
            String compilerText = compilerOutput.finish();
            if (result != 0) {
                if (reportMissingJteDependency(compilerText, stagedSourceFiles)) return 2;
                if (!compilerText.isBlank()) System.err.print(compilerText);
                return CommandParser.error("Compilation failed (javac exit code " + result + ").", "Fix the compiler errors above and run 'jnew build' again.");
            }
            if (!compilerText.isBlank()) System.out.print(compilerText);
            if (existingBuild != null) preserveNonClassFiles(existingBuild, staging, previousManagedResources);
            Map<String, String> managedResources = stageResources(sourceDir, sourceTree.files(), staging);
            writeManagedResources(staging, managedResources);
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
                catch (IOException e) { System.err.println("Warning: staged dependency cleanup failed: " + e.getMessage()); }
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

    private static void preserveNonClassFiles(ProjectFileSafety.TreeSnapshot oldBuild, Path staging,
                                              Map<String, String> managedResources) throws IOException {
        for (Path directory : oldBuild.directories()) {
            Path relative = oldBuild.root().relativize(directory);
            if (!relative.toString().isEmpty()) Files.createDirectories(staging.resolve(relative));
        }
        for (Path file : oldBuild.files()) {
            if (file.getFileName().toString().endsWith(".class")) continue;
            Path relative = oldBuild.root().relativize(file);
            String relativeName = managedResourceName(relative);
            if (relativeName.equals(MANAGED_RESOURCES_FILE)) continue;
            var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(file, attributes);
            if (!attributes.isRegularFile()) throw new IOException("Unexpected non-regular build file: " + file);
            String previousHash = managedResources.get(relativeName);
            if (previousHash != null && previousHash.equals(sha256(file))) continue;
            Path target = staging.resolve(relative);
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

    private static Map<String, String> stageResources(Path sourceRoot, List<Path> files, Path outputRoot) throws IOException {
        long totalBytes = 0;
        Map<String, String> managedResources = new TreeMap<>();
        List<Path> orderedFiles = files.stream().sorted(Comparator.comparing(file ->
                sourceRoot.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/"))).toList();
        for (Path source : orderedFiles) {
            String fileName = source.getFileName().toString();
            if (fileName.endsWith(".java")) continue;
            if (fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".class")) {
                throw new IOException("Source resources must not provide compiled class files: " + source);
            }
            var attributes = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(source, attributes);
            if (!attributes.isRegularFile() || attributes.size() > ProjectFileSafety.MAX_SOURCE_FILE_BYTES) {
                throw new IOException("Source resource changed or exceeded its limit while staging: " + source);
            }
            Path relative = sourceRoot.relativize(source);
            String relativeName = managedResourceName(relative);
            if (relativeName.equals(MANAGED_RESOURCES_FILE)) {
                throw new IOException("Source resources may not use the reserved build metadata path: " + source);
            }
            Path destination = outputRoot.resolve(relative).normalize();
            if (!destination.startsWith(outputRoot)) throw new IOException("Source resource escapes the build output directory: " + source);
            Files.createDirectories(destination.getParent());
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                var existing = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                ProjectFileSafety.rejectSpecial(destination, existing);
                if (!existing.isRegularFile()) throw new IOException("Source resource conflicts with build output: " + destination);
            }
            long copiedBytes = 0;
            try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
                 OutputStream output = Files.newOutputStream(destination, java.nio.file.StandardOpenOption.CREATE,
                         java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[8_192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    copiedBytes += read;
                    totalBytes += read;
                    if (copiedBytes > ProjectFileSafety.MAX_SOURCE_FILE_BYTES
                            || totalBytes > ProjectFileSafety.MAX_TOTAL_SOURCE_BYTES) {
                        throw new IOException("Source resources exceeded the input size limit while staging: " + source);
                    }
                    output.write(buffer, 0, read);
                }
            }
            var copied = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(destination, copied);
            if (!copied.isRegularFile() || copied.size() != copiedBytes) {
                throw new IOException("Could not safely stage source resource: " + source);
            }
            managedResources.put(relativeName, sha256(destination));
        }
        return managedResources;
    }

    private static Map<String, String> readManagedResources(ProjectFileSafety.TreeSnapshot build) throws IOException {
        Path manifest = build.root().resolve(MANAGED_RESOURCES_FILE);
        if (!Files.exists(manifest, LinkOption.NOFOLLOW_LINKS)) return Map.of();
        var attributes = Files.readAttributes(manifest, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(manifest, attributes);
        if (!attributes.isRegularFile() || attributes.size() > MAX_MANAGED_RESOURCES_FILE_BYTES) {
            throw new IOException("Managed-resource metadata is not a bounded regular file: " + manifest);
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(manifest, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) MAX_MANAGED_RESOURCES_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_MANAGED_RESOURCES_FILE_BYTES) {
            throw new IOException("Managed-resource metadata exceeds its size limit: " + manifest);
        }
        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Managed-resource metadata is not valid UTF-8: " + manifest, e);
        }
        if (!text.startsWith(MANAGED_RESOURCES_HEADER) || !text.endsWith("\n")) {
            throw new IOException("Managed-resource metadata has an invalid format: " + manifest);
        }
        Map<String, String> resources = new TreeMap<>();
        String previousName = null;
        String entriesText = text.length() == MANAGED_RESOURCES_HEADER.length()
                ? "" : text.substring(MANAGED_RESOURCES_HEADER.length(), text.length() - 1);
        String[] lines = entriesText.isEmpty() ? new String[0] : entriesText.split("\n", -1);
        if (lines.length > ProjectFileSafety.MAX_TREE_ENTRIES) {
            throw new IOException("Managed-resource metadata contains too many entries: " + manifest);
        }
        for (String line : lines) {
            int separator = line.indexOf(':');
            if (separator <= 0 || !line.substring(0, separator).matches("[A-Za-z0-9_-]+")
                    || !line.substring(separator + 1).matches("[0-9a-f]{64}")) {
                throw new IOException("Managed-resource metadata contains an invalid entry: " + manifest);
            }
            final String decodedName;
            try {
                byte[] nameBytes = Base64.getUrlDecoder().decode(line.substring(0, separator));
                decodedName = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(nameBytes)).toString();
                if (!Base64.getUrlEncoder().withoutPadding().encodeToString(nameBytes).equals(line.substring(0, separator))) {
                    throw new IllegalArgumentException("Non-canonical managed-resource path encoding.");
                }
            } catch (IllegalArgumentException | CharacterCodingException e) {
                throw new IOException("Managed-resource metadata contains an invalid path: " + manifest, e);
            }
            Path relative;
            try {
                relative = Path.of(decodedName);
            } catch (RuntimeException e) {
                throw new IOException("Managed-resource metadata contains an invalid path: " + manifest, e);
            }
            if (relative.isAbsolute() || relative.getNameCount() == 0
                    || !managedResourceName(relative).equals(decodedName)
                    || decodedName.equals(MANAGED_RESOURCES_FILE)
                    || previousName != null && previousName.compareTo(decodedName) >= 0) {
                throw new IOException("Managed-resource metadata contains an unsafe or duplicate path: " + manifest);
            }
            previousName = decodedName;
            resources.put(decodedName, line.substring(separator + 1));
        }
        return Map.copyOf(resources);
    }

    private static void writeManagedResources(Path outputRoot, Map<String, String> resources) throws IOException {
        StringBuilder text = new StringBuilder(MANAGED_RESOURCES_HEADER);
        for (Map.Entry<String, String> entry : new TreeMap<>(resources).entrySet()) {
            String encodedName = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8));
            int entryLength = encodedName.length() + 1 + entry.getValue().length() + 1;
            if (text.length() > MAX_MANAGED_RESOURCES_FILE_BYTES - entryLength) {
                throw new IOException("Managed-resource metadata exceeds its size limit.");
            }
            text.append(encodedName).append(':').append(entry.getValue()).append('\n');
        }
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_MANAGED_RESOURCES_FILE_BYTES) {
            throw new IOException("Managed-resource metadata exceeds its size limit.");
        }
        Path manifest = outputRoot.resolve(MANAGED_RESOURCES_FILE);
        Files.write(manifest, bytes, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
        var attributes = Files.readAttributes(manifest, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(manifest, attributes);
        if (!attributes.isRegularFile() || attributes.size() != bytes.length) {
            throw new IOException("Could not safely write managed-resource metadata: " + manifest);
        }
    }

    private static String managedResourceName(Path relative) throws IOException {
        if (relative.isAbsolute() || relative.getNameCount() == 0) {
            throw new IOException("Managed resource path must be relative: " + relative);
        }
        for (Path part : relative) {
            String name = part.toString();
            if (name.isEmpty() || name.equals(".") || name.equals("..")) {
                throw new IOException("Managed resource path is not normalized: " + relative);
            }
        }
        return relative.toString().replace(relative.getFileSystem().getSeparator(), "/");
    }

    private static String sha256(Path file) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable while tracking build resources.", e);
        }
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8_192];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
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

    private static boolean reportMissingJteDependency(String compilerText, List<Path> sources) {
        List<String> blocks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        StringBuilder prefix = new StringBuilder();
        for (String line : compilerText.split("\\R", -1)) {
            if (COMPILER_DIAGNOSTIC.matcher(line).matches()) {
                if (current.length() > 0) blocks.add(current.toString());
                current.setLength(0);
                current.append(line).append(System.lineSeparator());
            } else if (current.length() == 0) {
                prefix.append(line).append(System.lineSeparator());
            } else {
                current.append(line).append(System.lineSeparator());
            }
        }
        if (current.length() > 0) blocks.add(current.toString());

        boolean missingJtePackage = blocks.stream().anyMatch(ProjectBuilder::isMissingJtePackageDiagnostic);
        if (!missingJtePackage) return false;

        TreeSet<String> locations = new TreeSet<>();
        List<String> remaining = new ArrayList<>();
        Map<Path, Set<String>> importedTypes = new HashMap<>();
        for (String block : blocks) {
            String header = block.lines().findFirst().orElse("");
            Matcher diagnostic = COMPILER_DIAGNOSTIC.matcher(header);
            if (!diagnostic.matches() || !diagnostic.group(4).equals("error")) {
                remaining.add(block);
                continue;
            }
            String description = diagnostic.group(5);
            boolean missingJte = isMissingJtePackage(description);
            if (!missingJte && description.equals("cannot find symbol")) {
                Matcher missingClass = MISSING_CLASS.matcher(block);
                Path source = findDiagnosticSource(diagnostic.group(1), sources);
                if (source != null && missingClass.find()) {
                    Set<String> imports = importedTypes.computeIfAbsent(source, ProjectBuilder::readJteImports);
                    missingJte = imports.contains(missingClass.group(1));
                }
            }
            if (missingJte) {
                String location = Path.of(diagnostic.group(1)).getFileName() + ":" + diagnostic.group(2);
                if (diagnostic.group(3) != null) location += ":" + diagnostic.group(3);
                locations.add(location);
            } else {
                remaining.add(block);
            }
        }

        if (locations.isEmpty()) return false;
        System.err.println("Build failed.");
        System.err.println();
        System.err.println("Missing dependencies:");
        System.err.println("  - gg.jte (JTE)");
        System.err.println("    referenced at " + String.join(", ", locations));
        System.err.println();
        System.err.println("Run 'jnew restore' to resolve dependencies.");
        String otherDiagnostics = prefix + String.join("", remaining);
        if (!otherDiagnostics.isBlank()) {
            System.err.println();
            System.err.println("Other compiler diagnostics:");
            System.err.print(otherDiagnostics);
        }
        return true;
    }

    private static boolean isMissingJtePackageDiagnostic(String block) {
        String header = block.lines().findFirst().orElse("");
        Matcher diagnostic = COMPILER_DIAGNOSTIC.matcher(header);
        return diagnostic.matches() && diagnostic.group(4).equals("error")
                && isMissingJtePackage(diagnostic.group(5));
    }

    private static boolean isMissingJtePackage(String description) {
        Matcher missingPackage = MISSING_JTE_PACKAGE.matcher(description);
        return missingPackage.matches() && Set.of("gg.jte", "gg.jte.output", "gg.jte.resolve")
                .contains(missingPackage.group(1));
    }

    private static Path findDiagnosticSource(String diagnosticPath, List<Path> sources) {
        try {
            Path requested = Path.of(diagnosticPath).toAbsolutePath().normalize();
            for (Path source : sources) {
                Path normalized = source.toAbsolutePath().normalize();
                if (normalized.equals(requested)
                        || System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                        && normalized.toString().equalsIgnoreCase(requested.toString())) return source;
            }
        } catch (RuntimeException ignored) {
            // Unrecognized javac paths remain visible in the original diagnostics.
        }
        return null;
    }

    private static Set<String> readJteImports(Path source) {
        try {
            Matcher matcher = JTE_IMPORT.matcher(Files.readString(source, StandardCharsets.UTF_8));
            java.util.Set<String> imports = new java.util.HashSet<>();
            while (matcher.find()) imports.add(matcher.group(1));
            return imports;
        } catch (IOException e) {
            return java.util.Set.of();
        }
    }

    private static final class CompilerOutputCapture {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final Thread reader;
        private volatile IOException failure;
        private volatile boolean truncated;

        private CompilerOutputCapture(Process process) {
            reader = new Thread(() -> capture(process), "jnew-javac-output");
            reader.setDaemon(true);
            reader.start();
        }

        private void capture(Process process) {
            try (InputStream input = process.getInputStream()) {
                byte[] buffer = new byte[8_192];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    int remaining = MAX_COMPILER_OUTPUT_BYTES - output.size();
                    if (remaining > 0) output.write(buffer, 0, Math.min(remaining, read));
                    if (read > remaining) truncated = true;
                }
            } catch (IOException e) {
                failure = e;
            }
        }

        private String finish() throws IOException, InterruptedException {
            reader.join(5_000);
            if (reader.isAlive()) throw new IOException("Timed out while reading javac diagnostics.");
            if (failure != null) throw failure;
            String text = output.toString(Charset.defaultCharset());
            if (truncated) text += System.lineSeparator() + "[javac output truncated at 1 MiB]";
            return text;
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
