import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Focused Windows installer regression checks run by installer-smoke.ps1. */
public final class InstallationCommandRegressionChecks {
    private InstallationCommandRegressionChecks() { }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child-sleep")) {
            Thread.sleep(20_000);
            return;
        }
        if (args.length > 0 && args[0].equals("child-output")) {
            System.out.print("x".repeat(200_000));
            return;
        }
        if (args.length > 0 && args[0].equals("child-fail")) {
            System.out.print("expected child failure");
            System.exit(7);
        }
        if (args.length < 3) throw new IllegalArgumentException("Expected repository, target, and JAR paths.");

        int missingHomeResult = InstallationCommand.uninstallLinux(null);
        int blankHomeResult = InstallationCommand.uninstallLinux("  ");
        int invalidHomeResult = InstallationCommand.uninstallLinux("\u0000invalid-home");
        if (missingHomeResult == 0 || blankHomeResult == 0 || invalidHomeResult == 0) {
            throw new AssertionError("uninstallLinux accepted missing, blank, or invalid user.home");
        }

        Path source = Path.of(args[0]).toAbsolutePath().normalize();
        Path target = Path.of(args[1]).toAbsolutePath().normalize();
        Path jar = Path.of(args[2]).toAbsolutePath().normalize();
        checkConcurrentPathEditor(target);
        checkConcurrentLifecycle(jar, target.resolveSibling("concurrent lifecycle local"));
        checkRegistryPathValues();
        checkPathDuplicates(target);
        checkPathVariables(target);
        checkRecordParsing(target);
        checkOwnershipHashWriteRollback(source, target.resolveSibling("hash failure"));
        checkPartialUninstallRecovery(source, target.resolveSibling("partial uninstall"));
        checkProcessBounds();
    }

    private static void checkRegistryPathValues() throws Exception {
        WindowsPath.Editor editor = new WindowsPath.Editor();
        WindowsPath.Value original = editor.read();
        try {
            WindowsPath.Value stringValue = new WindowsPath.Value("REG_SZ", "C:\\one;C:\\two");
            editor.write(stringValue);
            if (!editor.read().sameAs(stringValue)) throw new AssertionError("REG_SZ PATH type or text was not preserved.");

            WindowsPath.Value expandableValue = new WindowsPath.Value("REG_EXPAND_SZ", "%LOCALAPPDATA%\\jnew;%JNEW_UNKNOWN_ROOT%\\bin");
            editor.write(expandableValue);
            if (!editor.read().sameAs(expandableValue)) throw new AssertionError("REG_EXPAND_SZ PATH variables were expanded or its type changed.");

            WindowsPath.Value unicodeValue = new WindowsPath.Value("REG_SZ", "C:\\Users\\测试用户\\工具;D:\\café\\bin;KeepUnicode");
            editor.write(unicodeValue);
            if (!editor.read().sameAs(unicodeValue)) throw new AssertionError("Unicode PATH entries or their order were not preserved.");

            WindowsPath.Value emptyValue = new WindowsPath.Value("REG_SZ", "");
            editor.write(emptyValue);
            if (!editor.read().sameAs(emptyValue)) throw new AssertionError("An empty REG_SZ PATH value was not distinguished from a missing value.");

            String systemRoot = System.getenv("SystemRoot");
            if (systemRoot == null || systemRoot.isBlank()) throw new AssertionError("SystemRoot unavailable for isolated missing-PATH check.");
            Path reg = Path.of(systemRoot, "System32", "reg.exe");
            WindowsPath.ProcessResult deleted = WindowsPath.run(List.of(reg.toString(), "delete", "HKCU\\Environment", "/v", "Path", "/f"));
            if (deleted.exitCode() != 0) throw new AssertionError("Could not remove the synthetic PATH value for the missing-value test: " + deleted.output());
            WindowsPath.Value missingValue = editor.read();
            if (!missingValue.type().equals("REG_EXPAND_SZ") || !missingValue.data().isEmpty()) {
                throw new AssertionError("A missing PATH value did not return the documented empty REG_EXPAND_SZ default.");
            }

            String longPathText = "C:\\long-path-entry;".repeat(1_600);
            WindowsPath.Value longPath = new WindowsPath.Value("REG_SZ", longPathText);
            editor.write(longPath);
            if (!editor.read().sameAs(longPath)) throw new AssertionError("A long PATH value was truncated or changed.");
        } finally {
            editor.write(original);
        }
    }

    private static void checkConcurrentLifecycle(Path jar, Path localAppData) throws Exception {
        WindowsPath.Editor editor = new WindowsPath.Editor();
        WindowsPath.Value original = editor.read();
        WindowsPath.Value baseline = new WindowsPath.Value("REG_SZ", "LifecycleKeepA;LifecycleKeepB");
        Path installed = localAppData.resolve("jnew");
        editor.write(baseline);
        try {
            Process install = startCli(jar, localAppData, "install");
            String installPrompt = waitForPrompt(install);
            WindowsPath.Value duringInstall = new WindowsPath.Value(baseline.type(), baseline.data() + ";ConcurrentDuringInstall");
            editor.write(duringInstall);
            answerAndWait(install, "y\n");
            WindowsPath.Value afterInstall = editor.read();
            if (!afterInstall.data().equals(duringInstall.data() + ";" + installed)
                    || !Files.exists(installed.resolve("jnew.jar")) || !installPrompt.contains("Add ")) {
                throw new AssertionError("Installation did not preserve a concurrent PATH edit: " + afterInstall.data());
            }

            Process uninstall = startCli(jar, localAppData, "uninstall");
            String uninstallPrompt = waitForPrompt(uninstall);
            WindowsPath.Value duringUninstall = new WindowsPath.Value(afterInstall.type(), afterInstall.data() + ";ConcurrentDuringUninstall");
            editor.write(duringUninstall);
            answerAndWait(uninstall, "y\n");
            WindowsPath.Value afterUninstall = editor.read();
            if (!afterUninstall.data().equals(duringInstall.data() + ";ConcurrentDuringUninstall")
                    || Files.exists(installed.resolve("jnew.jar")) || !uninstallPrompt.contains("Remove jnew")) {
                throw new AssertionError("Uninstallation did not preserve a concurrent PATH edit: " + afterUninstall.data());
            }
        } finally {
            editor.write(original);
        }
    }

    private static Process startCli(Path jar, Path localAppData, String command) throws IOException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java.exe");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-jar", jar.toString(), command).redirectErrorStream(true);
        builder.environment().put("LOCALAPPDATA", localAppData.toString());
        return builder.start();
    }

    private static String waitForPrompt(Process process) throws Exception {
        CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
            StringBuilder text = new StringBuilder();
            try {
                InputStream stream = process.getInputStream();
                int character;
                while ((character = stream.read()) != -1) {
                    text.append((char) (character & 0xff));
                    if (text.indexOf("[y/N]") >= 0) return text.toString();
                    if (text.length() > 32_768) throw new IOException("CLI output exceeded the lifecycle test limit.");
                }
                return text.toString();
            } catch (IOException e) { throw new java.util.concurrent.CompletionException(e); }
        });
        try {
            String prompt = output.get(25, TimeUnit.SECONDS);
            if (!prompt.contains("[y/N]")) throw new AssertionError("CLI exited before its confirmation prompt: " + prompt);
            return prompt;
        } catch (Exception e) {
            process.destroyForcibly();
            throw e;
        }
    }

    private static void answerAndWait(Process process, String answer) throws Exception {
        process.getOutputStream().write(answer.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().flush();
        process.getOutputStream().close();
        if (!process.waitFor(25, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Lifecycle CLI did not finish after confirmation.");
        }
        byte[] remainder = process.getInputStream().readNBytes(32_768);
        if (process.exitValue() != 0) throw new AssertionError("Lifecycle CLI failed: " + new String(remainder, StandardCharsets.UTF_8));
    }

    private static void checkConcurrentPathEditor(Path target) throws Exception {
        WindowsPath.Editor editor = new WindowsPath.Editor();
        WindowsPath.Value original = editor.read();
        WindowsPath.Value expected = original.append(target);
        WindowsPath.Value concurrent = new WindowsPath.Value(expected.type(), expected.data() + ";IndependentEntry");
        try {
            editor.write(concurrent);
            if (editor.writeIfUnchanged(expected, expected.without(target))) {
                throw new AssertionError("PATH update overwrote an independently changed registry value.");
            }
            if (!editor.read().sameAs(concurrent)) throw new AssertionError("Concurrent PATH value was not preserved.");
        } finally {
            editor.write(original);
        }

        String targetText = target.toString();
        WindowsPath.Value duplicates = new WindowsPath.Value(original.type(), original.data() + ";" + targetText
                + ";" + targetText.toUpperCase(Locale.ROOT) + "\\;KeepUnrelated");
        try {
            editor.write(duplicates);
            if (!editor.remove(target)) throw new AssertionError("PATH removal did not find its target entries.");
            String expectedAfterRemoval = original.data() + ";KeepUnrelated";
            if (!editor.read().data().equals(expectedAfterRemoval)) throw new AssertionError("PATH removal did not preserve unrelated entries and order.");
        } finally {
            editor.write(original);
        }
    }

    private static void checkPathDuplicates(Path target) {
        String root = target.toString();
        String duplicateUpper = root.toUpperCase(Locale.ROOT) + "\\";
        String duplicateForward = root.replace('\\', '/') + "/";
        WindowsPath.Value value = new WindowsPath.Value("REG_SZ",
                "KeepFirst;" + root + ";" + duplicateUpper + ";KeepSecond;" + duplicateForward + ";KeepThird");
        WindowsPath.Value result = value.without(target);
        if (!result.data().equals("KeepFirst;KeepSecond;KeepThird") || result.contains(target)) {
            throw new AssertionError("PATH removal did not remove all equivalent duplicates while preserving other entries: " + result.data());
        }
        if (new WindowsPath.Value("REG_SZ", " " + root).contains(target)
                || new WindowsPath.Value("REG_SZ", root + " ").contains(target)) {
            throw new AssertionError("Whitespace-distinct PATH entries were treated as the installation directory.");
        }
    }

    private static void checkPathVariables(Path target) {
        WindowsPath.Value value = new WindowsPath.Value("REG_EXPAND_SZ",
                "%LOCALAPPDATA%\\jnew;%JNEW_DIFFERENT_ROOT%\\jnew;KeepMe");
        if (value.contains(target) || value.without(target).data().equals("KeepMe")) {
            throw new AssertionError("Unresolved registry variables were expanded using the process environment.");
        }
        WindowsPath.Value distinct = new WindowsPath.Value("REG_EXPAND_SZ", "%ROOT_A%\\tools;%ROOT_B%\\tools");
        if (distinct.contains(Path.of("%ROOT_A%\\tools")) && distinct.without(Path.of("%ROOT_A%\\tools")).data().contains("%ROOT_B%")) {
            return;
        }
        throw new AssertionError("Distinct unresolved variable paths were treated as equivalent.");
    }

    private static void checkRecordParsing(Path target) throws Exception {
        Files.createDirectories(target);
        Path marker = target.resolve(".jnew-install");
        String good = "JNEW_INSTALL_V1\njnew.bat\n" + "a".repeat(64) + "\n" + "b".repeat(64) + "\ntrue\n";
        Files.writeString(marker, good, StandardCharsets.UTF_8);
        if (!InstallationCommand.readRecord(target).launcherName().equals("jnew.bat")) throw new AssertionError("Valid ownership record was rejected.");
        Files.writeString(marker, good.replace("\n", "\r\n"), StandardCharsets.UTF_8);
        if (!InstallationCommand.readRecord(target).launcherName().equals("jnew.bat")) throw new AssertionError("Windows CRLF ownership record was rejected.");
        for (String malformed : List.of(
                good + "extra\n",
                good.replace("jnew.bat", "../other.bat"),
                good.substring(0, good.length() - 1),
                good.replace("true\n", "true\nextra\n"),
                good.replaceFirst("\n", "\r\n"),
                good.replace("a".repeat(64), "g".repeat(64)),
                good.replace("true\n", "maybe\n"))) {
            Files.writeString(marker, malformed, StandardCharsets.UTF_8);
            try {
                InstallationCommand.readRecord(target);
                throw new AssertionError("Malformed ownership record was accepted: " + malformed);
            } catch (IOException expected) { /* expected */ }
        }
        Files.delete(marker);
        Files.delete(target);
    }

    private static void checkOwnershipHashWriteRollback(Path source, Path target) throws Exception {
        Files.createDirectories(target);
        WindowsPath.Editor failingEditor = new WindowsPath.Editor() {
            @Override String readOwnershipHash() { return null; }
            @Override void writeOwnershipHash(String hash) throws IOException { throw new IOException("injected registry write failure"); }
            @Override void clearOwnershipHash() { }
        };
        try {
            InstallationCommand.installFiles(source, target, "jnew.bat", false, failingEditor);
            throw new AssertionError("Injected ownership hash write failure was ignored.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("injected registry write failure")) throw expected;
        }
        for (String name : List.of("jnew.jar", "jnew.bat", ".jnew-install")) {
            if (Files.exists(target.resolve(name))) throw new AssertionError("Ownership hash failure left an uninstall-blocking file: " + name);
        }
        Files.delete(target);
    }

    private static void checkPartialUninstallRecovery(Path source, Path target) throws Exception {
        Files.createDirectories(target);
        Path jar = Files.copy(source.resolve("jnew.jar"), target.resolve("jnew.jar"));
        Path launcher = Files.copy(source.resolve("jnew.bat"), target.resolve("jnew.bat"));
        String record = "JNEW_INSTALL_V1\njnew.bat\n" + sha256(jar) + "\n" + sha256(launcher) + "\nfalse\n";
        Files.writeString(target.resolve(".jnew-install"), record, StandardCharsets.UTF_8);
        AtomicInteger deletes = new AtomicInteger();
        try {
            InstallationCommand.removeFiles(target, "jnew.bat", source, false, (owned, name) -> {
                if (deletes.incrementAndGet() == 2) throw new IOException("injected quarantine delete failure");
                InstallationCommand.deleteQuarantine(owned, name);
            });
            throw new AssertionError("Injected partial uninstall failure was ignored.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("partway through deletion")
                    || !expected.getMessage().contains("Remaining original or quarantine files")) throw expected;
        }
        if (Files.exists(jar) || !Files.exists(launcher) || !Files.exists(target.resolve(".jnew-install"))) {
            throw new AssertionError("Partial uninstall did not preserve remaining recoverable files.");
        }
        try (var files = Files.list(target)) {
            for (Path path : files.toList()) Files.delete(path);
        }
        Files.delete(target);
    }

    private static void checkProcessBounds() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        List<String> base = List.of(java, "-cp", System.getProperty("java.class.path"), InstallationCommandRegressionChecks.class.getName());
        WindowsPath.ProcessResult output = WindowsPath.run(append(base, "child-output"), Duration.ofSeconds(5), 1_024);
        if (output.output().length() > 1_100 || !output.output().contains("truncated")) throw new AssertionError("Process output was not bounded.");
        WindowsPath.ProcessResult failure = WindowsPath.run(append(base, "child-fail"), Duration.ofSeconds(5), 1_024);
        if (failure.exitCode() != 7 || !failure.output().contains("expected child failure")) throw new AssertionError("Process failure details were not preserved.");
        long start = System.nanoTime();
        try {
            WindowsPath.run(append(base, "child-sleep"), Duration.ofMillis(300), 1_024);
            throw new AssertionError("A timed-out child process was not stopped.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("timed out") || Duration.ofNanos(System.nanoTime() - start).toSeconds() > 5) throw expected;
        }
        AtomicBoolean interruptedRestored = new AtomicBoolean();
        Thread interruptedRun = new Thread(() -> {
            try { WindowsPath.run(append(base, "child-sleep"), Duration.ofSeconds(10), 1_024); }
            catch (IOException expected) { interruptedRestored.set(Thread.currentThread().isInterrupted()); }
        }, "jnew-interruption-regression");
        interruptedRun.start();
        Thread.sleep(300);
        interruptedRun.interrupt();
        interruptedRun.join(5_000);
        if (interruptedRun.isAlive() || !interruptedRestored.get()) throw new AssertionError("Interrupted registry process did not terminate or restore interruption status.");
    }

    private static List<String> append(List<String> command, String argument) {
        java.util.ArrayList<String> result = new java.util.ArrayList<>(command);
        result.add(argument);
        return result;
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
