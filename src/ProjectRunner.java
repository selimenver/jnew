
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class ProjectRunner {
    private static final long GRACEFUL_TERMINATION_MILLIS = 1_000;
    private static final long FORCED_TERMINATION_MILLIS = 5_000;
    private static volatile Consumer<Process> processStartObserverForTests;

    private ProjectRunner() { }

    static void setProcessStartObserverForTests(Consumer<Process> observer) {
        processStartObserverForTests = observer;
    }

    public static int run(String requestedMain) {
        return run(Path.of("").toAbsolutePath().normalize(), requestedMain);
    }

    static int run(Path projectRoot, String requestedMain) {
        Path root = projectRoot.toAbsolutePath().normalize();
        int buildResult = ProjectBuilder.build(root);
        if (buildResult != 0) return buildResult;

        DependencyManager.StagedClassPath dependencyClassPath;
        try {
            dependencyClassPath = DependencyManager.classPathForBuild(root);
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not verify or stage project dependencies: " + e.getMessage(), null);
        }
        RunOutcome outcome;
        try {
            outcome = runBuiltProject(root, requestedMain, dependencyClassPath);
        } catch (RuntimeException | Error executionFailure) {
            try {
                dependencyClassPath.close();
            } catch (IOException | RuntimeException cleanupFailure) {
                executionFailure.addSuppressed(cleanupFailure);
                System.err.println("Error: Staged dependency cleanup also failed: "
                        + cleanupFailureMessage(cleanupFailure));
            }
            throw executionFailure;
        }

        Exception cleanupFailure = null;
        try {
            dependencyClassPath.close();
        } catch (IOException | RuntimeException e) {
            cleanupFailure = e;
        }
        if (cleanupFailure != null) {
            String cleanupMessage = cleanupFailureMessage(cleanupFailure);
            String resultDescription = outcome.interrupted()
                    ? " after interrupted execution"
                    : " after application exit code " + outcome.exitCode();
            System.err.println("Warning: Staged dependency cleanup also failed" + resultDescription + ": "
                    + cleanupMessage);
        }
        return outcome.exitCode();
    }

    private static String cleanupFailureMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) message = failure.toString();
        return CommandParser.safeDisplay(message);
    }

    private static RunOutcome runBuiltProject(Path root, String requestedMain,
                                              DependencyManager.StagedClassPath dependencyClassPath) {
        Path buildDir = root.resolve("build");
        List<Path> dependencyJars = dependencyClassPath.paths();
        String mainClass = requestedMain;
        if (mainClass == null) {
            try {
                mainClass = configuredMain(root.resolve("jnew.json"));
            } catch (IOException | SecurityException e) {
                return new RunOutcome(CommandParser.error("Could not read jnew.json: " + e.getMessage(), "Fix or remove the mainClass setting, then retry."), false);
            }
        }
        if (mainClass == null) {
            List<String> candidates;
            try {
                dependencyClassPath.verify();
                candidates = findMainClasses(buildDir, dependencyJars);
            } catch (IOException | ArithmeticException | SecurityException e) {
                return new RunOutcome(CommandParser.error("Could not inspect compiled classes: " + e.getMessage(), null), false);
            }
            if (candidates.isEmpty()) {
                return new RunOutcome(CommandParser.error("No runnable main method was found in the compiled project.", "Add public static void main(String[] args), or configure mainClass in jnew.json."), false);
            }
            if (candidates.size() > 1) {
                return new RunOutcome(CommandParser.error("More than one entry point was found: " + String.join(", ", candidates) + ".", "Choose one with 'jnew run --main <fully-qualified-class>' or set mainClass in jnew.json."), false);
            }
            mainClass = candidates.get(0);
        }

        Process process = null;
        try {
            dependencyClassPath.verify();
            if (!hasValidMain(buildDir, mainClass, dependencyJars)) {
                return new RunOutcome(CommandParser.error("Class '" + mainClass + "' was not found or does not have public static void main(String[] args).", "Choose a compiled class with a valid main method."), false);
            }
            System.out.println("Running " + mainClass + "...");
            dependencyClassPath.verify();
            process = new ProcessBuilder(ProjectBuilder.javaTool("java"), "-cp", DependencyManager.classPathString(buildDir, dependencyJars), mainClass)
                    .directory(root.toFile()).inheritIO().start();
            dependencyClassPath.trackProcess(process);
            Consumer<Process> observer = processStartObserverForTests;
            if (observer != null) observer.accept(process);
            return new RunOutcome(process.waitFor(), false);
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            return new RunOutcome(CommandParser.error("Could not start the Java application: " + e.getMessage(), "Install a JDK or Java runtime and make sure java is on PATH."), false);
        } catch (InterruptedException e) {
            boolean terminated = process == null;
            RuntimeException terminationFailure = null;
            try {
                if (process != null) {
                    terminated = terminateProcess(process, GRACEFUL_TERMINATION_MILLIS, FORCED_TERMINATION_MILLIS).terminated();
                }
            } catch (RuntimeException stopFailure) {
                terminationFailure = stopFailure;
            } finally {
                Thread.currentThread().interrupt();
            }
            String message = terminated
                    ? "Application execution was interrupted."
                    : "Application execution was interrupted; the JVM could not be confirmed stopped, so staged dependencies will be retained.";
            if (terminationFailure != null) message += " Termination failed: " + terminationFailure.getMessage();
            return new RunOutcome(CommandParser.error(message, null), true);
        }
    }

    static ProcessTermination terminateProcess(Process process, long gracefulTimeoutMillis, long forcedTimeoutMillis) {
        if (gracefulTimeoutMillis <= 0 || forcedTimeoutMillis <= 0) {
            throw new IllegalArgumentException("Process termination timeouts must be positive.");
        }
        if (!process.isAlive()) return new ProcessTermination(true, false);

        try { process.destroy(); }
        catch (RuntimeException ignored) { }
        WaitResult graceful = waitForExit(process, gracefulTimeoutMillis);
        if (graceful.exited()) return new ProcessTermination(true, graceful.interrupted());

        try { process.destroyForcibly(); }
        catch (RuntimeException ignored) { }
        WaitResult forced = waitForExit(process, forcedTimeoutMillis);
        return new ProcessTermination(forced.exited(), graceful.interrupted() || forced.interrupted());
    }

    private static WaitResult waitForExit(Process process, long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        boolean interrupted = false;
        while (process.isAlive()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return new WaitResult(!process.isAlive(), interrupted);
            try {
                if (process.waitFor(remaining, TimeUnit.NANOSECONDS)) return new WaitResult(true, interrupted);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        return new WaitResult(true, interrupted);
    }

    private record RunOutcome(int exitCode, boolean interrupted) { }
    private record WaitResult(boolean exited, boolean interrupted) { }
    static record ProcessTermination(boolean terminated, boolean interrupted) { }

    private static List<String> findMainClasses(Path buildDir, List<Path> dependencyJars) throws IOException {
        List<String> candidates = new ArrayList<>();
        int classCount = 0;
        long totalClassBytes = 0;
        ProjectFileSafety.TreeSnapshot tree = ProjectFileSafety.inspectTree(buildDir, buildDir.getParent(), ProjectFileSafety.MAX_BUILD_TREE_BYTES);
        try (URLClassLoader loader = new URLClassLoader(classPathUrls(buildDir, dependencyJars), ClassLoader.getPlatformClassLoader())) {
            for (Path file : tree.files()) {
                if (!file.getFileName().toString().endsWith(".class")) continue;
                if (++classCount > ProjectFileSafety.MAX_COMPILED_CLASSES) {
                    throw new IOException("Build contains more than " + ProjectFileSafety.MAX_COMPILED_CLASSES + " compiled class files.");
                }
                long classBytes = Files.size(file);
                if (classBytes > ProjectFileSafety.MAX_CLASS_FILE_BYTES
                        || classBytes > ProjectFileSafety.MAX_TOTAL_CLASS_BYTES - totalClassBytes) {
                    throw new IOException("Compiled classes exceed the configured size limit.");
                }
                totalClassBytes += classBytes;
                String name = buildDir.relativize(file).toString().replace(file.getFileSystem().getSeparator(), ".");
                name = name.substring(0, name.length() - ".class".length());
                if (hasValidMain(loader, name)) candidates.add(name);
            }
        }
        candidates.sort(String::compareTo);
        return candidates;
    }

    private static boolean hasValidMain(Path buildDir, String className, List<Path> dependencyJars) throws IOException {
        try (URLClassLoader loader = new URLClassLoader(classPathUrls(buildDir, dependencyJars), ClassLoader.getPlatformClassLoader())) {
            return hasValidMain(loader, className);
        }
    }

    private static URL[] classPathUrls(Path buildDir, List<Path> dependencyJars) throws IOException {
        List<URL> urls = new ArrayList<>();
        urls.add(buildDir.toUri().toURL());
        for (Path jar : dependencyJars) urls.add(jar.toUri().toURL());
        return urls.toArray(URL[]::new);
    }

    private static boolean hasValidMain(ClassLoader loader, String className) {
        if (className == null || className.isBlank()) return false;
        try {
            Class<?> type = Class.forName(className, false, loader);
            Method method = type.getMethod("main", String[].class);
            return method.getReturnType() == void.class
                    && Modifier.isPublic(method.getModifiers())
                    && Modifier.isStatic(method.getModifiers());
        } catch (ReflectiveOperationException | LinkageError | SecurityException e) {
            return false;
        }
    }

    private static String configuredMain(Path configPath) throws IOException {
        Map<String, Object> config = ProjectConfiguration.read(configPath);
        Object value = config.get("mainClass");
        if (value == null && !config.containsKey("mainClass")) return null;
        if (!(value instanceof String mainClass)) throw new IOException("mainClass must be a string.");
        return mainClass;
    }
}
