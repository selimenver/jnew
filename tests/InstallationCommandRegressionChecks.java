import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystemException;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/** Focused Windows installer regression checks run by installer-smoke.ps1. */
public final class InstallationCommandRegressionChecks {
    private InstallationCommandRegressionChecks() { }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("symlink-regressions")) {
            if (args.length != 3) throw new IllegalArgumentException("Expected source and test-root paths.");
            checkTransactionSymlinkSubstitution(Path.of(args[1]), Path.of(args[2]));
            return;
        }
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
        checkJarReplacementTransactions(source, target.resolveSibling("jar replacement transactions"));
        checkTransactionSymlinkSubstitution(source, target.resolveSibling("symlink transaction checks"));
        checkMissingOwnershipHashRefused(source, target.resolveSibling("missing ownership hash"));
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
        MemoryOwnershipEditor failingEditor = new MemoryOwnershipEditor() {
            @Override void writeOwnershipHash(String hash) throws IOException {
                this.ownershipHash = hash;
                throw new IOException("injected registry write failure after applying value");
            }
        };
        try {
            InstallationCommand.installFiles(source, target, "jnew.bat", false, failingEditor);
            throw new AssertionError("Injected ownership hash write failure was ignored.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("injected registry write failure after applying value")) throw expected;
        }
        for (String name : List.of("jnew.jar", "jnew.bat", ".jnew-install")) {
            if (Files.exists(target.resolve(name))) throw new AssertionError("Ownership hash failure left an uninstall-blocking file: " + name);
        }
        if (failingEditor.ownershipHash != null) throw new AssertionError("A partially applied registry ownership update was not rolled back.");
        Files.delete(target);
    }

    private static void checkMissingOwnershipHashRefused(Path source, Path target) throws Exception {
        Files.createDirectories(target);
        MemoryOwnershipEditor editor = new MemoryOwnershipEditor();
        InstallationCommand.installFiles(source, target, "jnew.bat", false, editor);
        String originalJarHash = sha256(target.resolve("jnew.jar"));
        String originalLauncherHash = sha256(target.resolve("jnew.bat"));
        String originalMarkerHash = sha256(target.resolve(".jnew-install"));
        editor.ownershipHash = null;
        try {
            InstallationCommand.installFiles(source, target, "jnew.bat", false, editor);
            throw new AssertionError("A matching installed payload authenticated its missing Windows registry ownership hash.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("ownership record")) throw expected;
        }
        if (!sha256(target.resolve("jnew.jar")).equals(originalJarHash)
                || !sha256(target.resolve("jnew.bat")).equals(originalLauncherHash)
                || !sha256(target.resolve(".jnew-install")).equals(originalMarkerHash)
                || editor.ownershipHash != null) {
            throw new AssertionError("Refusing self-authentication changed installed files or recreated the missing registry hash.");
        }
        deleteTestTree(target);
    }

    private static void checkJarReplacementTransactions(Path source, Path root) throws Exception {
        Files.createDirectories(root);
        Path oldSource = root.resolve("previous release source");
        Files.createDirectories(oldSource);
        writeFixtureJar(oldSource.resolve("jnew.jar"), "previous-payload");
        Files.copy(source.resolve("jnew.bat"), oldSource.resolve("jnew.bat"));
        Path newSource = root.resolve("new source with spaces");
        Files.createDirectories(newSource);
        writeFixtureJar(newSource.resolve("jnew.jar"), "replacement-payload");
        Files.copy(source.resolve("jnew.bat"), newSource.resolve("jnew.bat"));
        try {
            Path successfulTarget = root.resolve("successful install");
            Files.createDirectories(successfulTarget);
            MemoryOwnershipEditor successfulEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, successfulTarget, "jnew.bat", false, successfulEditor);
            String originalJarHash = sha256(successfulTarget.resolve("jnew.jar"));
            String originalMarkerHash = sha256(successfulTarget.resolve(".jnew-install"));

            Path backupMismatchTarget = root.resolve("backup mismatch");
            Files.createDirectories(backupMismatchTarget);
            MemoryOwnershipEditor backupMismatchEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, backupMismatchTarget, "jnew.bat", false, backupMismatchEditor);
            String backupMismatchOriginal = sha256(backupMismatchTarget.resolve("jnew.jar"));
            ByteArrayOutputStream backupMismatchWarning = new ByteArrayOutputStream();
            PrintStream originalErr = System.err;
            try {
                System.setErr(new PrintStream(backupMismatchWarning, true, StandardCharsets.UTF_8));
                InstallationCommand.installFiles(newSource, backupMismatchTarget, "jnew.bat", false, backupMismatchEditor,
                        (staged, destination) -> Files.move(staged, destination), new InstallationCommand.InstallCheckpoint() {
                            @Override public void afterBackupCopy(Path backup) throws java.io.IOException {
                                if (backup.getFileName().toString().startsWith(".jnew-jar-backup-")) {
                                    Files.writeString(backup, "corrupt backup");
                                }
                            }
                        });
                throw new AssertionError("A changed backup was accepted.");
            } catch (java.io.IOException expected) {
                if (!expected.getMessage().contains("rollback backup")) throw expected;
            } finally {
                System.setErr(originalErr);
            }
            if (!sha256(backupMismatchTarget.resolve("jnew.jar")).equals(backupMismatchOriginal)
                    || !"previous-payload".equals(readFixtureJar(backupMismatchTarget.resolve("jnew.jar")))) {
                throw new AssertionError("Backup mismatch changed the installed JAR before publication.");
            }
            Path corruptBackup = assertHasBackup(backupMismatchTarget, "jnew-jar-backup-");
            if (!Files.readString(corruptBackup).equals("corrupt backup")
                    || !backupMismatchWarning.toString(StandardCharsets.UTF_8).contains(corruptBackup.toString())) {
                throw new AssertionError("Changed backup was deleted or its exact recovery path was not reported: "
                        + corruptBackup + "; warning=" + backupMismatchWarning.toString(StandardCharsets.UTF_8));
            }

            Path changedBeforePublishTarget = root.resolve("changed before publish");
            Files.createDirectories(changedBeforePublishTarget);
            MemoryOwnershipEditor changedBeforePublishEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, changedBeforePublishTarget, "jnew.bat", false, changedBeforePublishEditor);
            try {
                InstallationCommand.installFiles(newSource, changedBeforePublishTarget, "jnew.bat", false, changedBeforePublishEditor,
                        (staged, destination) -> Files.move(staged, destination), new InstallationCommand.InstallCheckpoint() {
                            @Override public void beforePublish(Path destination) throws java.io.IOException {
                                if (destination.getFileName().toString().equals("jnew.jar")) {
                                    Files.writeString(destination, "user modification");
                                    throw new java.io.IOException("injected last-moment destination modification");
                                }
                            }
                        });
                throw new AssertionError("A destination modified before publication was overwritten.");
            } catch (java.io.IOException expected) {
                if (!expected.getMessage().contains("injected last-moment")) throw expected;
            }
            if (!Files.readString(changedBeforePublishTarget.resolve("jnew.jar")).equals("user modification")) {
                throw new AssertionError("Recovery overwrote a destination modified immediately before publish.");
            }
            assertHasBackup(changedBeforePublishTarget, "jnew-jar-backup-");

            Path displacedTarget = root.resolve("failed mismatched displacement restore");
            Files.createDirectories(displacedTarget);
            MemoryOwnershipEditor displacedEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, displacedTarget, "jnew.bat", false, displacedEditor);
            AtomicInteger displacementCount = new AtomicInteger();
            IOException displacementFailure;
            try {
                InstallationCommand.installFiles(newSource, displacedTarget, "jnew.bat", false, displacedEditor,
                        (staged, destination) -> Files.move(staged, destination), new InstallationCommand.InstallCheckpoint() {
                            @Override public void afterDisplacement(Path destination, Path displaced) throws java.io.IOException {
                                if (destination.getFileName().toString().equals("jnew.jar") && displacementCount.getAndIncrement() == 0) {
                                    Files.writeString(displaced, "unexpected displaced content");
                                    Files.writeString(destination, "concurrent destination occupant");
                                }
                            }
                        });
                throw new AssertionError("A mismatched displaced file was accepted.");
            } catch (IOException expected) {
                displacementFailure = expected;
            }
            Path preservedDisplaced = assertHasBackup(displacedTarget, "jnew-jar-publish-backup-");
            Path preservedVerifiedBackup = assertHasBackup(displacedTarget, "jnew-jar-backup-");
            if (!Files.readString(preservedDisplaced).equals("unexpected displaced content")
                    || !Files.readString(displacedTarget.resolve("jnew.jar")).equals("concurrent destination occupant")
                    || !"previous-payload".equals(readFixtureJar(preservedVerifiedBackup))
                    || !InstallationCommand.describeInstallFailure(displacementFailure).contains(preservedDisplaced.toString())) {
                throw new AssertionError("Failed displaced-file restoration did not preserve and report every recovery copy.");
            }
            for (String prefix : List.of(".jnew-launcher-backup-", ".jnew-record-backup-")) {
                assertHasNamedPrefix(displacedTarget, prefix);
            }
            assertHasStage(displacedTarget, ".jnew-jar-");
            assertHasStage(displacedTarget, ".jnew-launcher-");
            assertHasStage(displacedTarget, ".jnew-record-");

            Path moveThenThrowTarget = root.resolve("move then throw");
            Files.createDirectories(moveThenThrowTarget);
            MemoryOwnershipEditor moveThenThrowEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, moveThenThrowTarget, "jnew.bat", false, moveThenThrowEditor);
            AtomicInteger movedThenFailed = new AtomicInteger();
            InstallationCommand.installFiles(newSource, moveThenThrowTarget, "jnew.bat", false, moveThenThrowEditor,
                    (staged, destination) -> {
                        if (staged.getFileName().toString().startsWith(".jnew-jar-")) {
                            Files.move(staged, destination);
                            movedThenFailed.incrementAndGet();
                            throw new FileSystemException(staged.toString(), destination.toString(), "injected exception after publication");
                        }
                        Files.move(staged, destination);
                    });
            if (movedThenFailed.get() != 1 || !"replacement-payload".equals(readFixtureJar(moveThenThrowTarget.resolve("jnew.jar")))
                    || !moveThenThrowEditor.ownershipHash.equals(sha256(moveThenThrowTarget.resolve(".jnew-install")))) {
                throw new AssertionError("A move that completed before throwing was not reconciled as a successful publish.");
            }

            Path cleanupReplacementTarget = root.resolve("artifact replaced before cleanup");
            Files.createDirectories(cleanupReplacementTarget);
            MemoryOwnershipEditor cleanupReplacementEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, cleanupReplacementTarget, "jnew.bat", false, cleanupReplacementEditor);
            ByteArrayOutputStream cleanupWarning = new ByteArrayOutputStream();
            PrintStream cleanupOriginalErr = System.err;
            try {
                System.setErr(new PrintStream(cleanupWarning, true, StandardCharsets.UTF_8));
                InstallationCommand.installFiles(newSource, cleanupReplacementTarget, "jnew.bat", false, cleanupReplacementEditor,
                        (staged, destination) -> Files.move(staged, destination), new InstallationCommand.InstallCheckpoint() {
                            @Override public void afterCommit(Path[] transactionPaths) throws java.io.IOException {
                                for (Path artifact : transactionPaths) {
                                    String name = artifact.getFileName().toString();
                                    if (name.startsWith(".jnew-jar-backup-") || name.startsWith(".jnew-jar-publish-backup-")) {
                                        Files.delete(artifact);
                                        Files.writeString(artifact, "replacement at transaction path");
                                    }
                                }
                            }
                        });
            } finally {
                System.setErr(cleanupOriginalErr);
            }
            Path replacedBackup = assertHasBackup(cleanupReplacementTarget, "jnew-jar-backup-");
            Path replacedQuarantine = assertHasBackup(cleanupReplacementTarget, "jnew-jar-publish-backup-");
            String cleanupDetails = cleanupWarning.toString(StandardCharsets.UTF_8);
            if (!Files.readString(replacedBackup).equals("replacement at transaction path")
                    || !Files.readString(replacedQuarantine).equals("replacement at transaction path")
                    || !cleanupDetails.contains(replacedBackup.toString()) || !cleanupDetails.contains(replacedQuarantine.toString())
                    || !"replacement-payload".equals(readFixtureJar(cleanupReplacementTarget.resolve("jnew.jar")))) {
                throw new AssertionError("Cleanup deleted or failed to report transaction-path replacements.");
            }

            Path consumedStageTarget = root.resolve("consumed staged file");
            Files.createDirectories(consumedStageTarget);
            MemoryOwnershipEditor consumedStageEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, consumedStageTarget, "jnew.bat", false, consumedStageEditor);
            String consumedOldHash = sha256(consumedStageTarget.resolve("jnew.jar"));
            try {
                InstallationCommand.installFiles(newSource, consumedStageTarget, "jnew.bat", false, consumedStageEditor,
                        (staged, destination) -> {
                            if (staged.getFileName().toString().startsWith(".jnew-jar-")) {
                                Files.delete(staged);
                                Files.writeString(destination, "uncertain consumed-stage state");
                                throw new FileSystemException(staged.toString(), destination.toString(), "injected consumed-stage failure");
                            }
                                Files.move(staged, destination);
                        });
                throw new AssertionError("A failed move with consumed staged file was accepted.");
            } catch (java.io.IOException expected) {
                if (!InstallationCommand.describeInstallFailure(expected).contains("recovery is uncertain")) {
                    // The detailed recovery warning is emitted to stderr; retain the causal move error here.
                    if (expected.getSuppressed().length == 0) throw expected;
                }
            }
            if (!Files.readString(consumedStageTarget.resolve("jnew.jar")).equals("uncertain consumed-stage state")) {
                throw new AssertionError("Recovery overwrote an unknown destination after the staged file was consumed.");
            }
            Path consumedBackup = assertHasBackup(consumedStageTarget, "jnew-jar-backup-");
            if (!sha256(consumedBackup).equals(consumedOldHash)) throw new AssertionError("Consumed-stage failure did not retain the verified old JAR backup.");
            AtomicInteger transientAttempts = new AtomicInteger();
            InstallationCommand.FileReplaceOperation transientOnce = (staged, destination) -> {
                if (staged.getFileName().toString().startsWith(".jnew-jar-")
                        && destination.getFileName().toString().equals("jnew.jar")
                        && transientAttempts.getAndIncrement() == 0) {
                    throw new FileSystemException(staged.toString(), destination.toString(), "simulated transient sharing failure");
                }
                Files.move(staged, destination);
            };
            InstallationCommand.installFiles(newSource, successfulTarget, "jnew.bat", false, successfulEditor, transientOnce);
            InstallationCommand.InstallRecord successfulRecord = InstallationCommand.readRecord(successfulTarget);
            String installedJarHash = sha256(successfulTarget.resolve("jnew.jar"));
            String installedMarkerHash = sha256(successfulTarget.resolve(".jnew-install"));
            if (transientAttempts.get() != 2 || installedJarHash.equals(originalJarHash)
                    || !successfulRecord.jarHash().equals(installedJarHash)
                    || !successfulEditor.ownershipHash.equals(installedMarkerHash)
                    || installedMarkerHash.equals(originalMarkerHash)
                    || !"replacement-payload".equals(readFixtureJar(successfulTarget.resolve("jnew.jar")))) {
                throw new AssertionError("Transient JAR replacement did not complete with a consistent ownership record.");
            }

            Path exhaustedTarget = root.resolve("exhausted retries");
            Files.createDirectories(exhaustedTarget);
            MemoryOwnershipEditor exhaustedEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, exhaustedTarget, "jnew.bat", false, exhaustedEditor);
            String exhaustedJarHash = sha256(exhaustedTarget.resolve("jnew.jar"));
            String exhaustedMarkerHash = sha256(exhaustedTarget.resolve(".jnew-install"));
            String exhaustedLauncherHash = sha256(exhaustedTarget.resolve("jnew.bat"));
            String exhaustedOwnershipHash = exhaustedEditor.ownershipHash;
            AtomicInteger exhaustedAttempts = new AtomicInteger();
            InstallationCommand.FileReplaceOperation alwaysTransient = (staged, destination) -> {
                if (staged.getFileName().toString().startsWith(".jnew-jar-")
                        && destination.getFileName().toString().equals("jnew.jar")) {
                    exhaustedAttempts.incrementAndGet();
                    throw new FileSystemException(staged.toString(), destination.toString(), "simulated persistent sharing failure");
                }
                Files.move(staged, destination);
            };
            IOException exhaustedFailure;
            try {
                InstallationCommand.installFiles(newSource, exhaustedTarget, "jnew.bat", false, exhaustedEditor, alwaysTransient);
                throw new AssertionError("Persistent replacement failures were ignored.");
            } catch (IOException expected) {
                exhaustedFailure = expected;
            }
            if (exhaustedAttempts.get() != 3
                    || !sha256(exhaustedTarget.resolve("jnew.jar")).equals(exhaustedJarHash)
                    || !"previous-payload".equals(readFixtureJar(exhaustedTarget.resolve("jnew.jar")))
                    || !sha256(exhaustedTarget.resolve("jnew.bat")).equals(exhaustedLauncherHash)
                    || !sha256(exhaustedTarget.resolve(".jnew-install")).equals(exhaustedMarkerHash)
                    || !exhaustedEditor.ownershipHash.equals(exhaustedOwnershipHash)
                    || !InstallationCommand.describeInstallFailure(exhaustedFailure).contains("simulated persistent sharing failure")) {
                throw new AssertionError("Exhausted replacement retries did not preserve the original owned installation and diagnostics.");
            }
            try (var files = Files.list(exhaustedTarget)) {
                if (files.anyMatch(path -> isTransactionFile(path.getFileName().toString()))) {
                    throw new AssertionError("A fully recovered retry failure left unnecessary transaction files.");
                }
            }

            Path uncertainTarget = root.resolve("uncertain state");
            Files.createDirectories(uncertainTarget);
            MemoryOwnershipEditor uncertainEditor = new MemoryOwnershipEditor();
            InstallationCommand.installFiles(oldSource, uncertainTarget, "jnew.bat", false, uncertainEditor);
            String uncertainOldJarHash = sha256(uncertainTarget.resolve("jnew.jar"));
            String uncertainMarkerHash = sha256(uncertainTarget.resolve(".jnew-install"));
            AtomicInteger uncertainAttempts = new AtomicInteger();
            InstallationCommand.FileReplaceOperation uncertainMove = (staged, destination) -> {
                if (staged.getFileName().toString().startsWith(".jnew-jar-")
                        && destination.getFileName().toString().equals("jnew.jar")) {
                    uncertainAttempts.incrementAndGet();
                    Files.writeString(destination, "unrecognized uncertain destination state");
                    throw new FileSystemException(staged.toString(), destination.toString(), "simulated uncertain move outcome");
                }
                Files.move(staged, destination);
            };
            IOException uncertainFailure;
            try {
                InstallationCommand.installFiles(newSource, uncertainTarget, "jnew.bat", false, uncertainEditor, uncertainMove);
                throw new AssertionError("Uncertain replacement state was accepted.");
            } catch (IOException expected) {
                uncertainFailure = expected;
            }
            Path preservedBackup;
            try (var files = Files.list(uncertainTarget)) {
                preservedBackup = files.filter(path -> path.getFileName().toString().startsWith(".jnew-jar-backup-"))
                        .findFirst().orElseThrow(() -> new AssertionError("Uncertain replacement discarded the only verified JAR backup."));
            }
            if (uncertainAttempts.get() != 1 || !sha256(preservedBackup).equals(uncertainOldJarHash)
                    || !Files.readString(uncertainTarget.resolve("jnew.jar")).equals("unrecognized uncertain destination state")
                    || !sha256(uncertainTarget.resolve(".jnew-install")).equals(uncertainMarkerHash)
                    || !uncertainEditor.ownershipHash.equals(uncertainMarkerHash)
                    || !InstallationCommand.describeInstallFailure(uncertainFailure).contains(preservedBackup.toString())) {
                throw new AssertionError("Uncertain replacement did not preserve its backup, unrelated destination, and ownership state.");
            }
            // Running another install against the same ambiguous state must fail closed and leave recovery material intact.
            try {
                InstallationCommand.installFiles(newSource, uncertainTarget, "jnew.bat", false, uncertainEditor);
                throw new AssertionError("A repeated install accepted an ambiguous ownership state.");
            } catch (java.io.IOException expected) { /* expected: never auto-adopt an uncertain destination */ }
            if (!Files.exists(preservedBackup) || !Files.readString(uncertainTarget.resolve("jnew.jar")).equals("unrecognized uncertain destination state")) {
                throw new AssertionError("A repeated recovery attempt removed a valid backup or changed the unexpected destination.");
            }
        } finally {
            deleteTestTree(root);
        }
    }

    private static Path assertHasBackup(Path target, String prefix) throws Exception {
        try (var files = Files.list(target)) {
            return files.filter(path -> path.getFileName().toString().startsWith("." + prefix))
                    .findFirst().orElseThrow(() -> new AssertionError("Expected recovery backup was not retained in " + target));
        }
    }

    private static Path assertHasNamedPrefix(Path target, String prefix) throws Exception {
        try (var files = Files.list(target)) {
            return files.filter(path -> path.getFileName().toString().startsWith(prefix))
                    .findFirst().orElseThrow(() -> new AssertionError("Expected recovery artifact was not retained in " + target + ": " + prefix));
        }
    }

    private static Path assertHasStage(Path target, String prefix) throws Exception {
        try (var files = Files.list(target)) {
            return files.filter(path -> {
                String name = path.getFileName().toString();
                return name.startsWith(prefix) && !name.contains("-backup-") && !name.contains("-recovery-");
            }).findFirst().orElseThrow(() -> new AssertionError("Expected staged artifact was not retained in " + target + ": " + prefix));
        }
    }

    private static void assertNoTransactionFiles(Path target, String message) throws Exception {
        try (var files = Files.list(target)) {
            if (files.anyMatch(path -> isTransactionFile(path.getFileName().toString()))) throw new AssertionError(message);
        }
    }

    private static void checkTransactionSymlinkSubstitution(Path bundledSource, Path root) throws Exception {
        Files.createDirectories(root);
        Path sentinel = root.resolve("sentinel payload.jar");
        Files.copy(bundledSource.resolve("jnew.jar"), sentinel);
        Path capabilityLink = root.resolve("symlink-capability");
        try {
            Files.createSymbolicLink(capabilityLink, sentinel.toAbsolutePath());
            Files.delete(capabilityLink);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            System.out.println("SKIP: transaction symlink regressions (symbolic-link creation unavailable)");
            deleteTestTree(root);
            return;
        }

        Path source = root.resolve("source substitution");
        Files.createDirectories(source);
        Files.copy(bundledSource.resolve("jnew.jar"), source.resolve("jnew.jar"));
        Files.copy(bundledSource.resolve("jnew.bat"), source.resolve("jnew.bat"));
        Path stagedLinkTarget = root.resolve("staged symlink target");
        Files.createDirectories(stagedLinkTarget);
        MemoryOwnershipEditor stagedEditor = new MemoryOwnershipEditor();
        InstallationCommand.installFiles(source, stagedLinkTarget, "jnew.bat", false, stagedEditor);
        String installedHash = sha256(stagedLinkTarget.resolve("jnew.jar"));
        try {
            InstallationCommand.installFiles(source, stagedLinkTarget, "jnew.bat", false, stagedEditor,
                    (staged, destination) -> Files.move(staged, destination), new InstallationCommand.InstallCheckpoint() {
                        @Override public void beforeStaging(Path sourceJar, Path sourceLauncher) throws IOException {
                            Files.delete(sourceJar);
                            Files.createSymbolicLink(sourceJar, sentinel.toAbsolutePath());
                        }
                    });
            throw new AssertionError("A source symlink substituted after validation was staged and published.");
        } catch (IOException expected) {
            if (!Files.isSymbolicLink(source.resolve("jnew.jar"))) throw expected;
        }
        if (!sha256(stagedLinkTarget.resolve("jnew.jar")).equals(installedHash)) {
            throw new AssertionError("Staged symlink substitution changed the installed JAR.");
        }
        Path stagedLink = assertHasStage(stagedLinkTarget, ".jnew-jar-");
        if (!Files.isSymbolicLink(stagedLink) || !Files.exists(sentinel)) {
            throw new AssertionError("The substituted staged symlink was not preserved as an uncertain artifact.");
        }

        Path publishedLinkTarget = root.resolve("published symlink target");
        Files.createDirectories(publishedLinkTarget);
        MemoryOwnershipEditor publishedEditor = new MemoryOwnershipEditor();
        InstallationCommand.installFiles(sourceFrom(bundledSource, root.resolve("regular replacement source")),
                publishedLinkTarget, "jnew.bat", false, publishedEditor);
        Path regularReplacement = sourceFrom(bundledSource, root.resolve("regular replacement source 2"));
        IOException publishLinkFailure;
        try {
            InstallationCommand.installFiles(regularReplacement, publishedLinkTarget, "jnew.bat", false, publishedEditor,
                    (staged, destination) -> {
                        if (staged.getFileName().toString().startsWith(".jnew-jar-")) {
                            Files.delete(staged);
                            Files.createSymbolicLink(staged, sentinel.toAbsolutePath());
                        }
                        Files.move(staged, destination);
                    });
            throw new AssertionError("A symbolic link substituted at publish time was accepted.");
        } catch (IOException expected) {
            publishLinkFailure = expected;
        }
        if (!Files.isSymbolicLink(publishedLinkTarget.resolve("jnew.jar")) || !Files.exists(sentinel)
                || !InstallationCommand.describeInstallFailure(publishLinkFailure).contains("jnew.jar")) {
            throw new AssertionError("Published symlink was not detected, preserved, and reported.");
        }
        assertHasBackup(publishedLinkTarget, "jnew-jar-backup-");
    }

    private static Path sourceFrom(Path bundledSource, Path target) throws IOException {
        Files.createDirectories(target);
        Files.copy(bundledSource.resolve("jnew.jar"), target.resolve("jnew.jar"));
        Files.copy(bundledSource.resolve("jnew.bat"), target.resolve("jnew.bat"));
        return target;
    }

    private static void deleteTestTree(Path root) throws IOException {
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static void writeFixtureJar(Path path, String payload) throws IOException {
        try (OutputStream file = Files.newOutputStream(path); JarOutputStream jar = new JarOutputStream(file)) {
            jar.putNextEntry(new JarEntry("fixture-payload.txt"));
            jar.write(payload.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }

    private static String readFixtureJar(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            JarEntry entry = jar.getJarEntry("fixture-payload.txt");
            if (entry == null) throw new IOException("Replacement JAR is missing its payload entry.");
            try (InputStream input = jar.getInputStream(entry)) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static boolean isTransactionFile(String name) {
        return name.startsWith(".jnew-jar-") || name.startsWith(".jnew-launcher-")
                || name.startsWith(".jnew-record-") || name.startsWith(".jnew-jar-backup-")
                || name.startsWith(".jnew-launcher-backup-") || name.startsWith(".jnew-record-backup-")
                || name.startsWith(".jnew-jar-recovery-") || name.startsWith(".jnew-launcher-recovery-")
                || name.startsWith(".jnew-record-recovery-") || name.startsWith(".jnew-jar-publish-backup-")
                || name.startsWith(".jnew-launcher-publish-backup-") || name.startsWith(".jnew-record-publish-backup-");
    }

    private static class MemoryOwnershipEditor extends WindowsPath.Editor {
        String ownershipHash;

        @Override String readOwnershipHash() { return ownershipHash; }
        @Override void writeOwnershipHash(String hash) throws IOException { ownershipHash = hash; }
        @Override void clearOwnershipHash() { ownershipHash = null; }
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
