import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.nio.file.FileSystemException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Installs or removes the current user's jnew launcher and JAR. */
final class InstallationCommand {
    private static final String MARKER = ".jnew-install";
    private static final int WINDOWS_REPLACE_ATTEMPTS = 3;
    private static final long[] WINDOWS_RETRY_DELAYS_MILLIS = {50, 100};

    private InstallationCommand() { }

    static int install() {
        return isWindows() ? installWindows() : isLinux() ? installLinux() : unsupportedPlatform();
    }

    static int uninstall() {
        return isWindows() ? uninstallWindows() : isLinux() ? uninstallLinux() : unsupportedPlatform();
    }

    private static int installLinux() {
        String homeValue = System.getProperty("user.home", "");
        if (homeValue.isBlank()) return CommandParser.error("The user home directory is unavailable.", "Set a valid user.home and retry.");
        Path home = Path.of(homeValue).toAbsolutePath().normalize();
        Path local = home.resolve(".local");
        Path target = local.resolve("bin");
        boolean createdLocal = false;
        boolean createdTarget = false;
        boolean completed = false;
        try {
            if (Files.isSymbolicLink(home)) throw new IOException("Refusing to install through a symbolic-link home directory: " + home);
            Path source = applicationDirectory();
            validateSources(source, "jnew");
            createdLocal = ensureDirectory(local);
            createdTarget = ensureDirectory(target);
            installFiles(source, target, "jnew", false, null);
            if (!pathContains(System.getenv("PATH"), target)) {
                System.out.println("Installed jnew to " + target + ". Add this line to your shell startup file to use `jnew` from any directory:");
                System.out.println("  export PATH=\"$HOME/.local/bin:$PATH\"");
            } else {
                System.out.println("Installed jnew to " + target + "; ~/.local/bin is already on PATH.");
            }
            printRuntimeStatus(false);
            completed = true;
            return 0;
        } catch (IOException | SecurityException | URISyntaxException e) {
            return CommandParser.error("Could not install jnew: " + e.getMessage(), "Check permissions and ensure jnew and jnew.jar are together, then retry.");
        } finally {
            if (!completed) removeCreatedEmptyDirectory(target, createdTarget);
            if (!completed) removeCreatedEmptyDirectory(local, createdLocal);
        }
    }

    private static int installWindows() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) return CommandParser.error("LOCALAPPDATA is not set.", "Use the standalone installer or set the current user's LOCALAPPDATA variable.");
        Path target = Path.of(localAppData).toAbsolutePath().normalize().resolve("jnew");
        boolean createdTarget = false;
        boolean completed = false;
        boolean pathAdded = false;
        boolean addedPathNow = false;
        boolean pathWriteAttempted = false;
        WindowsPath.Value writtenPath = null;
        try {
            Path source = applicationDirectory();
            validateSources(source, "jnew.bat");
            ensureDirectory(Path.of(localAppData).toAbsolutePath().normalize());
            createdTarget = ensureDirectory(target);
            boolean previouslyAdded = hasPathOwnership(target);
            WindowsPath.Editor pathEditor = new WindowsPath.Editor();
            WindowsPath.Value current = pathEditor.read();
            if (!current.contains(target)) {
                if (confirm("Add " + target + " to your user PATH? A new terminal may be needed.")) {
                    WindowsPath.Value refreshed = pathEditor.read();
                    if (refreshed.contains(target)) {
                        System.out.println("The target was added to PATH during installation; preserving the concurrent entry.");
                    } else {
                        writtenPath = refreshed.append(target);
                        pathWriteAttempted = true;
                        if (!pathEditor.writeIfUnchanged(refreshed, writtenPath)) {
                            pathWriteAttempted = false;
                            throw new IOException("The current user's PATH changed while installation was preparing its update; PATH was preserved. Add " + target + " manually if desired.");
                        }
                        pathAdded = true;
                        addedPathNow = true;
                        pathWriteAttempted = false;
                    }
                } else {
                    System.out.println("PATH was not changed. Add the installation directory to your user PATH manually to run jnew by name.");
                }
            } else {
                pathAdded = previouslyAdded;
            }
            installFiles(source, target, "jnew.bat", pathAdded, pathEditor);
            if (addedPathNow && !pathEditor.read().sameAs(writtenPath)) {
                pathAdded = false;
                installFiles(source, target, "jnew.bat", false, pathEditor);
                System.out.println("PATH changed during installation; its current value was preserved. Remove the entry manually if needed.");
            }
            System.out.println("Installed jnew to " + target + ". Open a new terminal to use it.");
            printRuntimeStatus(true);
            completed = true;
            return 0;
        } catch (IOException | SecurityException | URISyntaxException e) {
            if (addedPathNow || pathWriteAttempted) {
                // Registry PATH has no portable compare-and-swap API. A read-then-write
                // rollback could overwrite an independent update made in between.
                System.err.println("Warning: installation failed during or after a user PATH update for " + target + ". PATH was not rolled back to avoid overwriting concurrent changes; check whether the entry is present and remove it manually if desired.");
            }
            return CommandParser.error("Could not install jnew: " + describeInstallFailure(e), "Check permissions and ensure jnew.jar and jnew.bat are beside the running JAR.");
        } finally {
            if (!completed) removeCreatedEmptyDirectory(target, createdTarget);
        }
    }

    private static void printRuntimeStatus(boolean windows) {
        int feature = Runtime.version().feature();
        if (feature >= 17) {
            System.out.println("This install command is running on Java " + feature
                    + ", which meets jnew's Java 17+ requirement.");
        } else {
            System.out.println("Installation succeeded, but the current Java " + feature
                    + " runtime cannot run jnew; Java 17 or newer is required.");
        }
        if (windows) {
            System.out.println("New Windows terminals select Java from JAVA_HOME first, then PATH.");
        } else {
            System.out.println("The Linux launcher selects Java from PATH.");
        }
    }

    private static int uninstallLinux() {
        return uninstallLinux(System.getProperty("user.home", ""));
    }

    static int uninstallLinux(String homeValue) {
        if (homeValue == null || homeValue.isBlank()) {
            return CommandParser.error("The user home directory is unavailable.", "Set a valid user.home and retry.");
        }
        Path home;
        try {
            home = Path.of(homeValue).toAbsolutePath().normalize();
        } catch (java.nio.file.InvalidPathException e) {
            return CommandParser.error("The user home directory is invalid.", "Set a valid user.home and retry.");
        }
        Path target = home.resolve(".local").resolve("bin");
        try {
            if (Files.isSymbolicLink(home)) throw new IOException("Refusing to uninstall through a symbolic-link home directory: " + home);
            validateExistingParents(home.resolve(".local"), target);
            if (!hasInstalledArtifacts(target, "jnew")) {
                System.out.println("jnew is not installed; unrelated files were left untouched.");
                return 0;
            }
            if (!confirm("Remove jnew's installed launcher and JAR from " + target + "?")) return CommandParser.error("Uninstallation cancelled.", null);
            Path source = applicationDirectory();
            removeFiles(target, "jnew", source, false);
            if (pathContains(System.getenv("PATH"), target)) {
                System.out.println("Removed jnew files. ~/.local/bin remains on PATH; it was not added or modified by jnew.");
            } else {
                System.out.println("Removed jnew files from " + target + ".");
            }
            return 0;
        } catch (IOException | SecurityException | URISyntaxException e) {
            return CommandParser.error("Could not completely uninstall jnew: " + e.getMessage(), "Review the listed files and remove only jnew-owned files manually if needed.");
        }
    }

    private static int uninstallWindows() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) return CommandParser.error("LOCALAPPDATA is not set.", "Remove the installation from %LOCALAPPDATA%\\jnew manually.");
        Path target = Path.of(localAppData).toAbsolutePath().normalize().resolve("jnew");
        try {
            validateExistingParents(Path.of(localAppData).toAbsolutePath().normalize(), target);
            if (!hasInstalledArtifacts(target, "jnew.bat")) {
                System.out.println("jnew is not installed; unrelated files were left untouched.");
                return 0;
            }
            if (!confirm("Remove jnew's installed files from " + target + " and its PATH entry if jnew added it?")) return CommandParser.error("Uninstallation cancelled.", null);
            Path source = applicationDirectory();
            boolean pathWasAdded = removeFiles(target, "jnew.bat", source, true);
            boolean removedPath = false;
            IOException pathUpdateFailure = null;
            WindowsPath.Editor pathEditor = new WindowsPath.Editor();
            try { removedPath = pathWasAdded && pathEditor.remove(target); }
            catch (IOException e) { pathUpdateFailure = e; }
            IOException ownershipCleanupFailure = null;
            try { pathEditor.deleteOwnershipHash(); }
            catch (IOException e) { ownershipCleanupFailure = e; }
            if (pathUpdateFailure != null || ownershipCleanupFailure != null) {
                StringBuilder detail = new StringBuilder("jnew's owned files were removed, but cleanup was incomplete.");
                if (pathUpdateFailure != null) detail.append(" PATH status is uncertain and requires review: ").append(pathUpdateFailure.getMessage());
                if (ownershipCleanupFailure != null) detail.append(" The registry ownership value may remain: ").append(ownershipCleanupFailure.getMessage());
                return CommandParser.error(detail.toString(), "Review the current user's PATH and HKCU\\Software\\jnew\\InstallRecordSha256; remove only the jnew entry/value if present.");
            }
            if (removedPath) System.out.println("Removed jnew's user PATH entry. A new terminal may be needed.");
            else System.out.println("No PATH entry was recorded as jnew-added; any user-managed entry was left unchanged. Remove it manually if desired.");
            System.out.println("Removed jnew-owned files. The installation directory was removed only if empty.");
            return 0;
        } catch (IOException | SecurityException | URISyntaxException e) {
            return CommandParser.error("Could not completely uninstall jnew: " + e.getMessage(), "Review the error and remove only jnew-owned files manually if needed.");
        }
    }

    static void installFiles(Path source, Path target, String launcher, boolean pathAdded, WindowsPath.Editor ownershipEditor) throws IOException, URISyntaxException {
        installFiles(source, target, launcher, pathAdded, ownershipEditor, InstallationCommand::replace);
    }

    static void installFiles(Path source, Path target, String launcher, boolean pathAdded,
            WindowsPath.Editor ownershipEditor, FileReplaceOperation replaceOperation) throws IOException, URISyntaxException {
        installFiles(source, target, launcher, pathAdded, ownershipEditor, replaceOperation, InstallCheckpoint.NONE);
    }

    static void installFiles(Path source, Path target, String launcher, boolean pathAdded,
            WindowsPath.Editor ownershipEditor, FileReplaceOperation replaceOperation, InstallCheckpoint checkpoint)
            throws IOException, URISyntaxException {
        boolean windowsOwnershipRecord = ownershipEditor != null;
        java.util.Objects.requireNonNull(replaceOperation, "replaceOperation");
        java.util.Objects.requireNonNull(checkpoint, "checkpoint");
        validateSources(source, launcher);
        Path sourceJar = source.resolve("jnew.jar");
        Path sourceLauncher = source.resolve(launcher);
        InstallRecord old = readRecord(target);
        if (old == null) {
            for (String filename : new String[]{"jnew.jar", launcher}) {
                if (Files.exists(target.resolve(filename), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to overwrite an existing unowned file: " + target.resolve(filename));
                }
            }
        } else {
            if (windowsOwnershipRecord) {
                String recordedHash = hash(target.resolve(MARKER));
                String registryHash = ownershipEditor.readOwnershipHash();
                if (registryHash == null) {
                    if (!old.jarHash().equals(hash(sourceJar)) || !old.launcherHash().equals(hash(sourceLauncher))) {
                        throw new IOException("The Windows ownership hash is missing and the installed payload differs from this release; refusing to adopt it.");
                    }
                    System.err.println("Warning: recovering a matching jnew installation with a missing registry ownership hash.");
                } else {
                    ownershipEditor.verifyOwnershipHash(recordedHash);
                }
            } else if (!old.jarHash().equals(hash(sourceJar)) || !old.launcherHash().equals(hash(sourceLauncher))) {
                throw new IOException("An older jnew installation is present. Uninstall it before installing different files.");
            }
            validateOwned(target.resolve("jnew.jar"), old.jarHash(), "jnew.jar");
            validateOwned(target.resolve(launcher), old.launcherHash(), launcher);
        }

        String token = UUID.randomUUID().toString();
        Path stagedJar = target.resolve(".jnew-jar-" + token);
        Path stagedLauncher = target.resolve(".jnew-launcher-" + token);
        Path stagedRecord = target.resolve(".jnew-record-" + token);
        Path jarBackup = target.resolve(".jnew-jar-backup-" + token);
        Path launcherBackup = target.resolve(".jnew-launcher-backup-" + token);
        Path recordBackup = target.resolve(".jnew-record-backup-" + token);
        Path jarQuarantine = target.resolve(".jnew-jar-recovery-" + token);
        Path launcherQuarantine = target.resolve(".jnew-launcher-recovery-" + token);
        Path recordQuarantine = target.resolve(".jnew-record-recovery-" + token);
        Path jarPublicationBackup = target.resolve(".jnew-jar-publish-backup-" + token);
        Path launcherPublicationBackup = target.resolve(".jnew-launcher-publish-backup-" + token);
        Path recordPublicationBackup = target.resolve(".jnew-record-publish-backup-" + token);
        Path installedJar = target.resolve("jnew.jar");
        Path installedLauncher = target.resolve(launcher);
        Path installedRecord = target.resolve(MARKER);
        TransactionArtifacts artifacts = new TransactionArtifacts();
        Path[] transactionPaths = {stagedJar, stagedLauncher, stagedRecord, jarBackup, launcherBackup, recordBackup,
                jarQuarantine, launcherQuarantine, recordQuarantine, jarPublicationBackup, launcherPublicationBackup,
                recordPublicationBackup};
        boolean hadJar = Files.exists(installedJar, LinkOption.NOFOLLOW_LINKS);
        boolean hadLauncher = Files.exists(installedLauncher, LinkOption.NOFOLLOW_LINKS);
        boolean hadRecord = Files.exists(installedRecord, LinkOption.NOFOLLOW_LINKS);
        String previousJarHash = old == null ? null : old.jarHash();
        String previousLauncherHash = old == null ? null : old.launcherHash();
        String previousRecordHash = hadRecord ? hash(installedRecord) : null;
        String previousOwnershipHash = windowsOwnershipRecord ? ownershipEditor.readOwnershipHash() : null;
        boolean preserveRecoveryFiles = false;
        boolean ownershipHashWriteAttempted = false;
        Throwable primaryFailure = null;
        try {
            if (hadJar) {
                Files.copy(installedJar, jarBackup, LinkOption.NOFOLLOW_LINKS);
                artifacts.registerCreated(jarBackup, previousJarHash);
                checkpoint.afterBackupCopy(jarBackup);
                verifyBackup(jarBackup, previousJarHash);
            }
            if (hadLauncher) {
                Files.copy(installedLauncher, launcherBackup, LinkOption.NOFOLLOW_LINKS);
                artifacts.registerCreated(launcherBackup, previousLauncherHash);
                checkpoint.afterBackupCopy(launcherBackup);
                verifyBackup(launcherBackup, previousLauncherHash);
            }
            if (hadRecord) {
                Files.copy(installedRecord, recordBackup, LinkOption.NOFOLLOW_LINKS);
                artifacts.registerCreated(recordBackup, previousRecordHash);
                checkpoint.afterBackupCopy(recordBackup);
                verifyBackup(recordBackup, previousRecordHash);
            }
            checkpoint.afterBackups(jarBackup, launcherBackup, recordBackup);
            checkpoint.beforeStaging(sourceJar, sourceLauncher);
            Files.copy(sourceJar, stagedJar, LinkOption.NOFOLLOW_LINKS);
            requireStagedRegularFile(stagedJar);
            String jarHash = artifacts.registerCreated(stagedJar, null);
            Files.copy(sourceLauncher, stagedLauncher, LinkOption.NOFOLLOW_LINKS);
            requireStagedRegularFile(stagedLauncher);
            String launcherHash = artifacts.registerCreated(stagedLauncher, null);
            setExecutableIfPosix(stagedLauncher);
            artifacts.verifyCurrent(stagedLauncher);
            Files.writeString(stagedRecord, "JNEW_INSTALL_V1\n" + launcher + "\n" + jarHash + "\n" + launcherHash + "\n" + pathAdded + "\n");
            requireStagedRegularFile(stagedRecord);
            String recordHash = artifacts.registerCreated(stagedRecord, null);
            try {
                checkpoint.beforePublish(installedJar);
                publish(stagedJar, installedJar, hadJar, previousJarHash, jarHash, jarPublicationBackup, replaceOperation, artifacts, checkpoint);
                checkpoint.beforePublish(installedLauncher);
                publish(stagedLauncher, installedLauncher, hadLauncher, previousLauncherHash, launcherHash, launcherPublicationBackup, replaceOperation, artifacts, checkpoint);
                checkpoint.beforePublish(installedRecord);
                publish(stagedRecord, installedRecord, hadRecord, previousRecordHash, recordHash, recordPublicationBackup, replaceOperation, artifacts, checkpoint);
                if (windowsOwnershipRecord) {
                    ownershipHashWriteAttempted = true;
                    ownershipEditor.writeOwnershipHash(recordHash);
                }
                checkpoint.afterCommit(transactionPaths);
            } catch (IOException | SecurityException failure) {
                boolean jarRecovered = recoverOwnedFile(installedJar, jarBackup, jarQuarantine, previousJarHash, jarHash, failure, artifacts);
                boolean launcherRecovered = recoverOwnedFile(installedLauncher, launcherBackup, launcherQuarantine, previousLauncherHash, launcherHash, failure, artifacts);
                boolean recordRecovered = recoverOwnedFile(installedRecord, recordBackup, recordQuarantine, previousRecordHash, recordHash, failure, artifacts);
                boolean ownershipRecovered = !ownershipHashWriteAttempted
                        || restoreOwnershipHash(ownershipEditor, previousOwnershipHash, failure);
                preserveRecoveryFiles = failure instanceof RecoveryFilesMustBePreserved
                        || !(jarRecovered && launcherRecovered && recordRecovered && ownershipRecovered);
                if (preserveRecoveryFiles) {
                    failure.addSuppressed(new IOException("Install recovery could not be verified. Recovery files were preserved: "
                            + existingTransactionFiles(artifacts, transactionPaths, installedJar, installedLauncher, installedRecord,
                                    stagedJar, stagedLauncher, stagedRecord, jarBackup, launcherBackup, recordBackup,
                                    jarQuarantine, launcherQuarantine, recordQuarantine, jarPublicationBackup, launcherPublicationBackup,
                                    recordPublicationBackup)));
                }
                throw failure;
            }
        } catch (IOException | SecurityException failure) {
            primaryFailure = failure;
            if (failure instanceof RecoveryFilesMustBePreserved) preserveRecoveryFiles = true;
            throw failure;
        } finally {
            if (preserveRecoveryFiles) {
                System.err.println("Warning: install recovery is uncertain. Preserve these files for manual recovery: "
                        + existingTransactionFiles(artifacts, transactionPaths, installedJar, installedLauncher, installedRecord,
                                stagedJar, stagedLauncher, stagedRecord, jarBackup, launcherBackup, recordBackup,
                                jarQuarantine, launcherQuarantine, recordQuarantine, jarPublicationBackup, launcherPublicationBackup,
                                recordPublicationBackup));
            } else {
                IOException cleanupFailure = deleteTransactionFiles(artifacts, transactionPaths);
                if (cleanupFailure != null) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                    System.err.println("Warning: transaction cleanup preserved recovery artifacts: " + cleanupFailure.getMessage());
                }
            }
        }
    }

    private static void publish(Path source, Path destination, boolean replaceOwned,
            String previousHash, String publishedHash, Path publicationBackup, FileReplaceOperation replaceOperation,
            TransactionArtifacts artifacts, InstallCheckpoint checkpoint) throws IOException {
        artifacts.verifyCurrent(source);
        if (replaceOwned) {
            String currentHash = regularFileHashOrNull(destination);
            if (!java.util.Objects.equals(previousHash, currentHash)) {
                throw new IOException("Refusing to replace a jnew file that changed during installation: " + destination);
            }
            // Move the validated old directory entry aside without replacement, then verify
            // the object actually displaced before publishing into the now-empty name.
            try {
                Files.move(destination, publicationBackup);
            } catch (IOException moveFailure) {
                String destinationAfterFailure;
                String displacedAfterFailure;
                try {
                    destinationAfterFailure = regularFileHashOrNull(destination);
                    displacedAfterFailure = Files.exists(publicationBackup, LinkOption.NOFOLLOW_LINKS)
                            ? artifacts.registerCreated(publicationBackup, previousHash) : null;
                } catch (IOException inspectionFailure) {
                    moveFailure.addSuppressed(inspectionFailure);
                    throw new RecoveryFilesMustBePreserved("Could not establish the state after moving aside " + destination, moveFailure);
                }
                if (previousHash.equals(displacedAfterFailure) && destinationAfterFailure == null) {
                    // Some providers can report failure after completing the rename.
                } else if (previousHash.equals(destinationAfterFailure) && displacedAfterFailure == null) {
                    throw moveFailure;
                } else {
                    IOException uncertain = new RecoveryFilesMustBePreserved(
                            "Could not establish the state after moving aside " + destination, moveFailure);
                    if (displacedAfterFailure != null && !previousHash.equals(displacedAfterFailure)) {
                        restoreUnexpectedQuarantine(publicationBackup, destination, uncertain, artifacts);
                    }
                    throw uncertain;
                }
            }
            String displacedHash;
            try {
                displacedHash = artifacts.registerCreated(publicationBackup, previousHash);
                checkpoint.afterDisplacement(destination, publicationBackup);
                artifacts.verifyCurrent(publicationBackup);
            } catch (IOException inspectionFailure) {
                boolean restored = restoreUnexpectedQuarantine(publicationBackup, destination, inspectionFailure, artifacts);
                Path preservedAt = restored ? destination : publicationBackup;
                throw new RecoveryFilesMustBePreserved(
                        "A displaced file could not be verified; preserve it at " + preservedAt, inspectionFailure);
            }
            if (!previousHash.equals(displacedHash)) {
                IOException mismatch = new IOException("The owned destination changed while being moved aside; its displaced file was preserved: " + destination);
                boolean restored = restoreUnexpectedQuarantine(publicationBackup, destination, mismatch, artifacts);
                Path preservedAt = restored ? destination : publicationBackup;
                throw new RecoveryFilesMustBePreserved(
                        "A mismatched displaced file could not be verified; preserve it at " + preservedAt, mismatch);
            }
            replaceWithRetry(source, destination, null, publishedHash, replaceOperation);
            artifacts.verifyMoved(source, destination);
        } else {
            if (regularFileHashOrNull(destination) != null) {
                throw new IOException("Refusing to publish over a file that appeared during installation: " + destination);
            }
            Files.move(source, destination);
            try {
                artifacts.verifyMoved(source, destination);
            } catch (IOException invalidPublishedFile) {
                throw new RecoveryFilesMustBePreserved("Published file failed regular-file or hash validation: " + destination, invalidPublishedFile);
            }
        }
    }

    private static void replaceWithRetry(Path source, Path destination, String previousHash,
            String publishedHash, FileReplaceOperation replaceOperation) throws IOException {
        IOException firstFailure = null;
        int attempts = isWindows() ? WINDOWS_REPLACE_ATTEMPTS : 1;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                replaceOperation.replace(source, destination);
                return;
            } catch (IOException moveFailure) {
                if (firstFailure == null) firstFailure = moveFailure;
                else firstFailure.addSuppressed(moveFailure);

                String stagedHash;
                String destinationHash;
                try {
                    stagedHash = regularFileHashOrNull(source);
                    destinationHash = regularFileHashOrNull(destination);
                } catch (IOException inspectionFailure) {
                    firstFailure.addSuppressed(inspectionFailure);
                    throw firstFailure;
                }
                if (publishedHash.equals(destinationHash)) return;

                boolean unchanged = publishedHash.equals(stagedHash)
                        && java.util.Objects.equals(previousHash, destinationHash);
                if (!unchanged || attempt + 1 >= attempts || !isRetryableWindowsMoveFailure(moveFailure)) {
                    throw firstFailure;
                }
                try {
                    Thread.sleep(WINDOWS_RETRY_DELAYS_MILLIS[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    firstFailure.addSuppressed(interrupted);
                    throw firstFailure;
                }
            }
        }
        throw firstFailure;
    }

    private static boolean isRetryableWindowsMoveFailure(IOException failure) {
        // The Windows NIO provider maps recognized permanent errors such as
        // access denied and missing paths to dedicated exception subclasses.
        // It reports ERROR_SHARING_VIOLATION as the generic FileSystemException.
        // The destination and staged hashes must also prove neither path changed.
        return isWindows() && failure.getClass() == FileSystemException.class;
    }

    private static boolean recoverOwnedFile(Path destination, Path backup, Path quarantine,
            String previousHash, String publishedHash, Throwable failure, TransactionArtifacts artifacts) {
        try {
            String currentHash = regularFileHashOrNull(destination);
            if (java.util.Objects.equals(previousHash, currentHash)) return true;
            if (publishedHash.equals(currentHash)) {
                quarantineExpectedDestination(destination, quarantine, publishedHash, artifacts);
                if (previousHash == null) return regularFileHashOrNull(destination) == null;
                verifyBackup(backup, previousHash);
                Files.copy(backup, destination, LinkOption.NOFOLLOW_LINKS);
                if (!previousHash.equals(regularFileHashOrNull(destination))) {
                    throw new IOException("Restored file did not match its verified backup: " + destination);
                }
                return true;
            }
            if (currentHash == null && previousHash != null) {
                verifyBackup(backup, previousHash);
                Files.copy(backup, destination, LinkOption.NOFOLLOW_LINKS);
                return previousHash.equals(regularFileHashOrNull(destination));
            }
            throw new IOException("Refusing rollback because the destination no longer matches either the previous or staged jnew file: " + destination);
        } catch (IOException | SecurityException recoveryFailure) {
            failure.addSuppressed(recoveryFailure);
            return false;
        }
    }

    private static void quarantineExpectedDestination(Path destination, Path quarantine, String expectedHash,
            TransactionArtifacts artifacts) throws IOException {
        Files.move(destination, quarantine);
        String displacedHash;
        try {
            displacedHash = artifacts.registerCreated(quarantine, expectedHash);
        } catch (IOException inspectionFailure) {
            boolean restored = restoreUnexpectedQuarantine(quarantine, destination, inspectionFailure, artifacts);
            Path preservedAt = restored ? destination : quarantine;
            throw new RecoveryFilesMustBePreserved(
                    "A recovery quarantine could not be verified; preserve it at " + preservedAt, inspectionFailure);
        }
        if (!expectedHash.equals(displacedHash)) {
            IOException mismatch = new IOException("The destination changed while being quarantined; the displaced file was preserved at " + quarantine);
            boolean restored = restoreUnexpectedQuarantine(quarantine, destination, mismatch, artifacts);
            Path preservedAt = restored ? destination : quarantine;
            throw new RecoveryFilesMustBePreserved(
                    "A mismatched recovery file could not be verified; preserve it at " + preservedAt, mismatch);
        }
    }

    private static boolean restoreUnexpectedQuarantine(Path quarantine, Path destination, IOException failure,
            TransactionArtifacts artifacts) {
        try {
            if (Files.notExists(destination, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(quarantine, destination);
                return true;
            }
            failure.addSuppressed(new IOException("Destination is occupied; the displaced file remains at " + quarantine));
        } catch (IOException | SecurityException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
        return false;
    }

    private static String regularFileHashOrNull(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()) {
            throw new IOException("Refusing transaction recovery through a non-regular file: " + path);
        }
        if (attributes.size() > 128L * 1024 * 1024) throw new IOException("Transaction file exceeds the 128 MiB limit: " + path);
        return hash(path);
    }

    private static void verifyBackup(Path backup, String expectedHash) throws IOException {
        if (!expectedHash.equals(regularFileHashOrNull(backup))) {
            throw new IOException("The verified rollback backup is missing or changed: " + backup);
        }
    }

    private static boolean restoreOwnershipHash(WindowsPath.Editor editor, String previousHash, Throwable failure) {
        try {
            if (previousHash == null) editor.clearOwnershipHash();
            else editor.writeOwnershipHash(previousHash);
            if (!java.util.Objects.equals(previousHash, editor.readOwnershipHash())) {
                throw new IOException("The previous Windows installation ownership hash could not be verified after rollback.");
            }
            return true;
        } catch (IOException | SecurityException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            return false;
        }
    }

    private static IOException deleteTransactionFiles(TransactionArtifacts artifacts, Path... files) {
        List<Path> preserved = new java.util.ArrayList<>();
        List<String> reasons = new java.util.ArrayList<>();
        for (Path path : files) {
            try {
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
                ArtifactSnapshot expected = artifacts.snapshot(path);
                if (expected == null) {
                    preserved.add(path);
                    reasons.add(path + " (not registered by this transaction)");
                    continue;
                }
                deleteVerifiedArtifact(path, expected);
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                boolean stillPresent;
                try { stillPresent = !Files.notExists(path, LinkOption.NOFOLLOW_LINKS); }
                catch (SecurityException existenceFailure) {
                    e.addSuppressed(existenceFailure);
                    stillPresent = true;
                }
                if (stillPresent) {
                    preserved.add(path);
                    reasons.add(path + " (could not verify or delete: " + e.getMessage() + ")");
                }
            }
        }
        if (preserved.isEmpty()) return null;
        return new IOException("Preserved transaction artifacts for manual recovery: " + reasons);
    }

    private static void deleteVerifiedArtifact(Path path, ArtifactSnapshot expected) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        Path name = absolute.getFileName();
        // SecureDirectoryStream anchors inspection and deletion to one opened parent
        // directory. Java has no portable atomic compare-and-delete by file key, so
        // replacement of the final entry between verification and deletion remains possible.
        try (DirectoryStream<Path> directory = Files.newDirectoryStream(parent)) {
            SecureDirectoryStream<Path> secure = asSecureDirectoryStream(directory);
            if (secure == null) {
                ArtifactSnapshot current = inspectArtifact(absolute, expected.expectedHash(), expected.deletable());
                if (!expected.sameArtifact(current)) {
                    throw new IOException("Transaction artifact identity or contents changed: " + path);
                }
                Files.delete(absolute);
                return;
            }

            BasicFileAttributeView view = secure.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) throw new IOException("Could not inspect transaction artifact without following links: " + path);
            BasicFileAttributes before = view.readAttributes();
            if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther()) {
                throw new IOException("Transaction artifact is no longer a regular file: " + path);
            }
            String observedHash;
            try {
                Set<OpenOption> options = Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                try (SeekableByteChannel channel = secure.newByteChannel(name, options)) {
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    ByteBuffer buffer = ByteBuffer.allocate(16_384);
                    long bytesRead = 0;
                    int read;
                    while ((read = channel.read(buffer)) != -1) {
                        if (read == 0) continue;
                        buffer.flip();
                        int count = buffer.remaining();
                        bytesRead += count;
                        if (bytesRead > 128L * 1024 * 1024) {
                            throw new IOException("Transaction artifact exceeds the 128 MiB limit: " + path);
                        }
                        digest.update(buffer);
                        buffer.clear();
                    }
                    if (bytesRead != before.size()) {
                        throw new IOException("Transaction artifact changed while being checked: " + path);
                    }
                    observedHash = HexFormat.of().formatHex(digest.digest());
                }
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is unavailable", e);
            }
            BasicFileAttributes after = view.readAttributes();
            if (!after.isRegularFile() || after.isSymbolicLink() || after.isOther()
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))) {
                throw new IOException("Transaction artifact identity changed during cleanup: " + path);
            }
            ArtifactSnapshot current = new ArtifactSnapshot(expected.expectedHash(), observedHash, before.fileKey(), true);
            if (!expected.sameArtifact(current)) {
                throw new IOException("Transaction artifact identity or contents changed: " + path);
            }
            secure.deleteFile(name);
        }
    }

    @SuppressWarnings("unchecked")
    private static SecureDirectoryStream<Path> asSecureDirectoryStream(DirectoryStream<Path> directory) {
        return directory instanceof SecureDirectoryStream<?> ? (SecureDirectoryStream<Path>) directory : null;
    }

    private static String existingTransactionFiles(TransactionArtifacts artifacts, Path[] candidates, Path... canonical) {
        List<Path> existing = new java.util.ArrayList<>();
        for (Path path : candidates) if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) existing.add(path);
        for (Path path : canonical) if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) existing.add(path);
        for (Path path : artifacts.paths()) if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !existing.contains(path)) existing.add(path);
        return existing.isEmpty() ? "none" : existing.toString();
    }

    private static ArtifactSnapshot inspectArtifact(Path path, String expectedHash, boolean deletable) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String observedHash = null;
        boolean regular = attributes.isRegularFile() && !attributes.isSymbolicLink() && !attributes.isOther();
        if (regular) observedHash = hash(path);
        return new ArtifactSnapshot(expectedHash, observedHash, attributes.fileKey(), deletable && regular);
    }

    private record ArtifactSnapshot(String expectedHash, String observedHash, Object fileKey, boolean deletable) {
        boolean sameArtifact(ArtifactSnapshot current) {
            return deletable && current.deletable
                    && java.util.Objects.equals(expectedHash, current.observedHash)
                    && (fileKey == null || fileKey.equals(current.fileKey));
        }
    }

    private static final class TransactionArtifacts {
        private final Map<Path, ArtifactSnapshot> snapshots = new LinkedHashMap<>();

        String registerCreated(Path path, String expectedHash) throws IOException {
            ArtifactSnapshot observed;
            try {
                observed = inspectArtifact(path, expectedHash, true);
            } catch (IOException inspectionFailure) {
                snapshots.put(path, new ArtifactSnapshot(expectedHash, null, null, false));
                throw new RecoveryFilesMustBePreserved("Could not validate transaction artifact; preserved at " + path, inspectionFailure);
            }
            String expected = expectedHash == null ? observed.observedHash() : expectedHash;
            boolean matches = observed.deletable() && observed.observedHash() != null
                    && (expectedHash == null || expectedHash.equals(observed.observedHash()));
            snapshots.put(path, new ArtifactSnapshot(expected, observed.observedHash(), observed.fileKey(), matches));
            if (observed.observedHash() == null) {
                throw new RecoveryFilesMustBePreserved("Transaction artifact is not a regular non-symlink file; preserved at " + path, null);
            }
            return observed.observedHash();
        }

        void verifyCurrent(Path path) throws IOException {
            ArtifactSnapshot expected = snapshots.get(path);
            if (expected == null) throw new RecoveryFilesMustBePreserved("Transaction artifact identity is unknown; preserved at " + path, null);
            ArtifactSnapshot current;
            try { current = inspectArtifact(path, expected.expectedHash(), expected.deletable()); }
            catch (IOException e) {
                snapshots.put(path, new ArtifactSnapshot(expected.expectedHash(), null, expected.fileKey(), false));
                throw new RecoveryFilesMustBePreserved("Transaction artifact changed or became unsafe; preserved at " + path, e);
            }
            if (!expected.sameArtifact(current)) {
                snapshots.put(path, new ArtifactSnapshot(expected.expectedHash(), current.observedHash(), current.fileKey(), false));
                throw new RecoveryFilesMustBePreserved("Transaction artifact identity or contents changed; preserved at " + path, null);
            }
        }

        void verifyMoved(Path source, Path destination) throws IOException {
            ArtifactSnapshot expected = snapshots.get(source);
            if (expected == null) {
                throw new RecoveryFilesMustBePreserved("Staged artifact identity is unknown; preserve published file at " + destination, null);
            }
            ArtifactSnapshot current;
            try {
                current = inspectArtifact(destination, expected.expectedHash(), expected.deletable());
            } catch (IOException e) {
                snapshots.put(source, new ArtifactSnapshot(expected.expectedHash(), null, expected.fileKey(), false));
                throw new RecoveryFilesMustBePreserved("Published file could not be validated; preserve it at " + destination, e);
            }
            if (!expected.sameArtifact(current)) {
                snapshots.put(source, new ArtifactSnapshot(expected.expectedHash(), current.observedHash(), current.fileKey(), false));
                throw new RecoveryFilesMustBePreserved("Published file was not the verified staged artifact; preserve it at " + destination, null);
            }
            snapshots.remove(source);
        }

        void forget(Path path) { snapshots.remove(path); }
        ArtifactSnapshot snapshot(Path path) { return snapshots.get(path); }
        void markPreserved(Path path, ArtifactSnapshot snapshot) {
            snapshots.put(path, new ArtifactSnapshot(snapshot.expectedHash(), snapshot.observedHash(), snapshot.fileKey(), false));
        }
        List<Path> paths() { return List.copyOf(snapshots.keySet()); }
    }

    static String describeInstallFailure(Throwable failure) {
        StringBuilder description = new StringBuilder(failure.getClass().getSimpleName());
        if (failure instanceof FileSystemException filesystemFailure) {
            if (filesystemFailure.getFile() != null) description.append(" [source: ").append(filesystemFailure.getFile()).append(']');
            if (filesystemFailure.getOtherFile() != null) description.append(" [destination: ").append(filesystemFailure.getOtherFile()).append(']');
            if (filesystemFailure.getReason() != null && !filesystemFailure.getReason().isBlank()) {
                description.append(" [reason: ").append(filesystemFailure.getReason()).append(']');
            } else {
                description.append(" [reason unavailable]");
            }
        } else if (failure.getMessage() != null && !failure.getMessage().isBlank()) {
            description.append(": ").append(failure.getMessage());
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            description.append("; suppressed ").append(suppressed.getClass().getSimpleName()).append(": ")
                    .append(suppressed.getMessage() == null ? "details unavailable" : suppressed.getMessage());
        }
        return description.toString();
    }

    @FunctionalInterface
    interface FileReplaceOperation {
        void replace(Path source, Path destination) throws IOException;
    }

    interface InstallCheckpoint {
        InstallCheckpoint NONE = new InstallCheckpoint() { };
        default void afterBackupCopy(Path backup) throws IOException { }
        default void afterBackups(Path jar, Path launcher, Path record) throws IOException { }
        default void beforeStaging(Path sourceJar, Path sourceLauncher) throws IOException { }
        default void beforePublish(Path destination) throws IOException { }
        default void afterDisplacement(Path destination, Path displaced) throws IOException { }
        default void afterCommit(Path[] transactionPaths) throws IOException { }
    }

    private static final class RecoveryFilesMustBePreserved extends IOException {
        private static final long serialVersionUID = 1L;

        RecoveryFilesMustBePreserved(String message, Throwable cause) { super(message, cause); }
    }

    private static void validateSources(Path source, String launcher) throws IOException {
        if (source == null || !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
            throw new IOException("The running JAR's directory is unavailable.");
        }
        requireRegularFile(source.resolve("jnew.jar"));
        requireRegularFile(source.resolve(launcher));
    }

    private static boolean removeFiles(Path target, String launcher, Path source, boolean verifyWindowsOwnership) throws IOException {
        return removeFiles(target, launcher, source, verifyWindowsOwnership, InstallationCommand::deleteQuarantine);
    }

    static boolean removeFiles(Path target, String launcher, Path source, boolean verifyWindowsOwnership,
            QuarantineDeleteOperation deleteOperation) throws IOException {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false;
        requireDirectory(target);
        InstallRecord record = readRecord(target);
        if (record == null) throw new IOException("No valid jnew ownership record exists in " + target + "; refusing to delete files.");
        if (!record.launcherName().equals(launcher)) throw new IOException("The ownership record belongs to a different platform launcher.");
        validateSources(source, launcher);
        String expectedJarHash = hash(source.resolve("jnew.jar"));
        String expectedLauncherHash = hash(source.resolve(launcher));
        if (!record.jarHash().equals(expectedJarHash) || !record.launcherHash().equals(expectedLauncherHash)) {
            if (verifyWindowsOwnership) {
                throw new IOException("This installation belongs to a different jnew release; use that release's uninstaller so its payload hashes can be verified.");
            }
            throw new IOException("The ownership record does not match the bundled jnew files; refusing to delete installed files.");
        }
        Path marker = target.resolve(MARKER);
        String markerHash = hash(marker);
        if (verifyWindowsOwnership) new WindowsPath.Editor().verifyOwnershipHash(markerHash);
        QuarantinedFile quarantinedMarker = quarantineOwnedFile(marker, markerHash, "ownership record");
        QuarantinedFile quarantinedJar = null;
        QuarantinedFile quarantinedLauncher = null;
        try {
            quarantinedJar = quarantineOwnedFile(target.resolve("jnew.jar"), record.jarHash(), "jnew.jar");
            quarantinedLauncher = quarantineOwnedFile(target.resolve(launcher), record.launcherHash(), launcher);
            deleteOperation.delete(quarantinedJar, "jnew.jar");
            deleteOperation.delete(quarantinedLauncher, launcher);
            deleteOperation.delete(quarantinedMarker, "ownership record");
        } catch (IOException | SecurityException e) {
            restoreQuarantinedFile(quarantinedLauncher, target.resolve(launcher), e);
            restoreQuarantinedFile(quarantinedJar, target.resolve("jnew.jar"), e);
            restoreQuarantinedFile(quarantinedMarker, marker, e);
            throw new IOException("Uninstall stopped partway through deletion. Cause: " + e.getMessage()
                    + ". Some jnew files may already be gone. Remaining original or quarantine files: "
                    + remainingOwnedFiles(target, launcher, quarantinedMarker, quarantinedJar, quarantinedLauncher)
                    + ". Review these paths; rerun uninstall when a valid complete installation remains.", e);
        }
        try { Files.delete(target); }
        catch (java.nio.file.DirectoryNotEmptyException ignored) { /* Preserve unrelated files. */ }
        return record.pathAdded();
    }

    private static boolean hasInstalledArtifacts(Path target, String launcher) {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false;
        return Files.exists(target.resolve(MARKER), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(target.resolve("jnew.jar"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(target.resolve(launcher), LinkOption.NOFOLLOW_LINKS);
    }

    private static void validateExistingParents(Path base, Path target) throws IOException {
        if (Files.exists(base, LinkOption.NOFOLLOW_LINKS)) requireDirectory(base);
        Path parent = target.getParent();
        if (parent != null && Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) requireDirectory(parent);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) requireDirectory(target);
    }

    private static boolean ensureDirectory(Path path) throws IOException {
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) requireDirectory(path);
        else {
            Files.createDirectory(path);
            return true;
        }
        return false;
    }

    private static void removeCreatedEmptyDirectory(Path path, boolean created) {
        if (!created) return;
        try { Files.delete(path); }
        catch (IOException | SecurityException ignored) { /* Preserve nonempty or inaccessible directories. */ }
    }

    private static void requireDirectory(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a regular directory, found an unsafe path: " + path);
    }

    private static void requireRegularFile(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()) {
            throw new IOException("Expected a regular file: " + path);
        }
        if (attributes.size() > 128L * 1024 * 1024) throw new IOException("Refusing an installation file larger than 128 MiB: " + path);
    }

    private static void requireStagedRegularFile(Path path) throws IOException {
        try {
            requireRegularFile(path);
        } catch (IOException | SecurityException validationFailure) {
            throw new RecoveryFilesMustBePreserved("Staged file failed regular-file validation; preserve it at " + path, validationFailure);
        }
    }

    static InstallRecord readRecord(Path directory) throws IOException {
        Path path = directory.resolve(MARKER);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        requireRegularFile(path);
        if (Files.size(path) > 4_096) throw new IOException("The jnew ownership record is too large.");
        String contents = Files.readString(path);
        boolean usesWindowsNewlines = contents.contains("\r\n");
        if (usesWindowsNewlines) {
            String withoutWindowsNewlines = contents.replace("\r\n", "");
            if (withoutWindowsNewlines.indexOf('\r') >= 0 || withoutWindowsNewlines.indexOf('\n') >= 0) {
                throw new IOException("The jnew ownership record has inconsistent line endings: " + path);
            }
        } else if (contents.indexOf('\r') >= 0) {
            throw new IOException("The jnew ownership record has invalid line endings: " + path);
        }
        if (usesWindowsNewlines) contents = contents.replace("\r\n", "\n");
        String[] lines = contents.split("\n", -1);
        if (lines.length != 6 || !lines[5].isEmpty()
                || !lines[0].equals("JNEW_INSTALL_V1")
                || !(lines[1].equals("jnew") || lines[1].equals("jnew.bat"))
                || !lines[2].matches("[0-9a-f]{64}") || !lines[3].matches("[0-9a-f]{64}")) {
            throw new IOException("The jnew ownership record is invalid: " + path);
        }
        if (!lines[4].equals("true") && !lines[4].equals("false")) throw new IOException("The jnew ownership record has an invalid PATH flag.");
        return new InstallRecord(lines[1], lines[2], lines[3], Boolean.parseBoolean(lines[4]));
    }

    private static void validateOwned(Path path, String expectedHash, String name) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        requireRegularFile(path);
        if (!hash(path).equals(expectedHash)) throw new IOException("Refusing to replace modified jnew-owned file " + name + ". Restore it or remove it manually first.");
    }

    private static QuarantinedFile quarantineOwnedFile(Path path, String expectedHash, String name) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther()) {
            throw new IOException("Preserved unsafe file " + path + "; it is not a regular file.");
        }
        if (!hash(path).equals(expectedHash)) throw new IOException("Preserved modified file " + path + "; it no longer matches jnew's ownership record.");
        Path quarantine = path.resolveSibling(".jnew-remove-" + UUID.randomUUID());
        try { Files.move(path, quarantine, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(path, quarantine); }
        try {
            BasicFileAttributes moved = Files.readAttributes(quarantine, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!moved.isRegularFile() || moved.isSymbolicLink() || moved.isOther()
                    || (before.fileKey() != null && !before.fileKey().equals(moved.fileKey()))
                    || !hash(quarantine).equals(expectedHash)) {
                throw new IOException("Preserved " + name + " because it changed during uninstall: " + path);
            }
            return new QuarantinedFile(quarantine, moved.fileKey(), expectedHash);
        } catch (IOException | SecurityException e) {
            restoreQuarantinedFile(new QuarantinedFile(quarantine, before.fileKey(), expectedHash), path, e);
            throw e;
        }
    }

    static void deleteQuarantine(QuarantinedFile owned, String name) throws IOException {
        if (owned == null) return;
        Path quarantine = owned.path();
        BasicFileAttributes before = Files.readAttributes(quarantine, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther()
                || (owned.fileKey() != null && !owned.fileKey().equals(before.fileKey()))
                || !hash(quarantine).equals(owned.expectedHash())) {
            throw new IOException("Preserved " + name + " because it changed in uninstall quarantine: " + quarantine);
        }
        // Files.delete does not follow a symbolic link. Revalidation above narrows
        // races, though portable Java cannot atomically delete only a matching file key.
        Files.delete(quarantine);
    }

    private static void restoreQuarantinedFile(QuarantinedFile owned, Path original, Exception failure) {
        if (owned == null || !Files.exists(owned.path(), LinkOption.NOFOLLOW_LINKS)) return;
        try {
            BasicFileAttributes attributes = Files.readAttributes(owned.path(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                    || (owned.fileKey() != null && !owned.fileKey().equals(attributes.fileKey()))
                    || !hash(owned.path()).equals(owned.expectedHash())) {
                throw new IOException("Quarantined file changed; it was left in place: " + owned.path());
            }
            Files.move(owned.path(), original);
        }
        catch (IOException | SecurityException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            System.err.println("Warning: could not restore quarantined file " + owned.path() + ". Review it manually.");
        }
    }

    private static String remainingOwnedFiles(Path target, String launcher, QuarantinedFile marker,
            QuarantinedFile jar, QuarantinedFile launcherFile) {
        List<Path> paths = new java.util.ArrayList<>();
        for (Path path : List.of(target.resolve("jnew.jar"), target.resolve(launcher), target.resolve(MARKER))) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) paths.add(path);
        }
        for (QuarantinedFile file : new QuarantinedFile[]{marker, jar, launcherFile}) {
            if (file != null && Files.exists(file.path(), LinkOption.NOFOLLOW_LINKS)) paths.add(file.path());
        }
        return paths.isEmpty() ? "none" : paths.toString();
    }

    @FunctionalInterface
    interface QuarantineDeleteOperation {
        void delete(QuarantinedFile file, String name) throws IOException;
    }

    record QuarantinedFile(Path path, Object fileKey, String expectedHash) { }

    private static void replace(Path source, Path target) throws IOException {
        // The old destination is moved to a verified transaction path first. Omitting
        // REPLACE_EXISTING is essential: a concurrent file appearing at target must win.
        Files.move(source, target);
    }

    private static void setExecutableIfPosix(Path path) throws IOException {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            permissions.add(PosixFilePermission.OWNER_EXECUTE);
            permissions.add(PosixFilePermission.GROUP_EXECUTE);
            permissions.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException ignored) { /* Windows filesystems do not expose POSIX mode bits. */ }
    }

    private static boolean pathContains(String pathValue, Path target) {
        if (pathValue == null) return false;
        for (String entry : pathValue.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1)) {
            boolean same = isWindows()
                    ? normalizePathEntry(entry).equalsIgnoreCase(normalizePathEntry(target.toString()))
                    : normalizePathEntry(entry).equals(normalizePathEntry(target.toString()));
            if (!entry.isBlank() && same) return true;
        }
        return false;
    }

    private static boolean hasPathOwnership(Path directory) throws IOException {
        InstallRecord record = readRecord(directory);
        return record != null && record.pathAdded();
    }

    private static String normalizePathEntry(String entry) {
        String value = entry.trim();
        if (isWindows()) value = value.replace('/', '\\');
        while (value.length() > 3 && value.endsWith(java.io.File.separator)) value = value.substring(0, value.length() - 1);
        try { return Path.of(value).toAbsolutePath().normalize().toString(); }
        catch (RuntimeException e) { return value; }
    }

    private static Path applicationDirectory() throws URISyntaxException {
        return Path.of(InstallationCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().normalize().getParent();
    }

    private static boolean confirm(String question) throws IOException {
        System.out.print(question + " [y/N] ");
        System.out.flush();
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        String answer = input.readLine();
        return answer != null && (answer.equalsIgnoreCase("y") || answer.equalsIgnoreCase("yes"));
    }

    private static String hash(Path path) throws IOException {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink() || before.isOther()) {
            throw new IOException("Refusing to hash a non-regular or symbolic-link file: " + path);
        }
        if (before.size() > 128L * 1024 * 1024) throw new IOException("Refusing to hash an installation file larger than 128 MiB: " + path);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long bytesRead = 0;
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[16_384];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                    bytesRead += read;
                    if (bytesRead > 128L * 1024 * 1024) {
                        throw new IOException("Refusing to hash an installation file larger than 128 MiB: " + path);
                    }
                }
            }
            BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || after.isSymbolicLink() || after.isOther()
                    || bytesRead != before.size() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))) {
                throw new IOException("File identity changed while hashing: " + path);
            }
            return HexFormat.of().formatHex(digest.digest());
        }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is unavailable", e); }
    }

    private static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows"); }
    private static boolean isLinux() { return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux"); }

    private static int unsupportedPlatform() {
        return CommandParser.error("Installation is supported on Windows and Linux only.", "Install jnew manually and add its launcher directory to PATH.");
    }

    record InstallRecord(String launcherName, String jarHash, String launcherHash, boolean pathAdded) { }
}
