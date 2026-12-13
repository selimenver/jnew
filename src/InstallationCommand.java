import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Installs or removes the current user's jnew launcher and JAR. */
final class InstallationCommand {
    private static final String MARKER = ".jnew-install";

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
            System.out.println("Java 17 or newer is required to run jnew.");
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
            System.out.println("Java 17 or newer is required to run jnew.");
            completed = true;
            return 0;
        } catch (IOException | SecurityException | URISyntaxException e) {
            if (addedPathNow || pathWriteAttempted) {
                // Registry PATH has no portable compare-and-swap API. A read-then-write
                // rollback could overwrite an independent update made in between.
                System.err.println("Warning: installation failed during or after a user PATH update for " + target + ". PATH was not rolled back to avoid overwriting concurrent changes; check whether the entry is present and remove it manually if desired.");
            }
            return CommandParser.error("Could not install jnew: " + e.getMessage(), "Check permissions and ensure jnew.jar and jnew.bat are beside the running JAR.");
        } finally {
            if (!completed) removeCreatedEmptyDirectory(target, createdTarget);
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
        boolean windowsOwnershipRecord = ownershipEditor != null;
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
        Path installedJar = target.resolve("jnew.jar");
        Path installedLauncher = target.resolve(launcher);
        Path installedRecord = target.resolve(MARKER);
        boolean hadJar = Files.exists(installedJar, LinkOption.NOFOLLOW_LINKS);
        boolean hadLauncher = Files.exists(installedLauncher, LinkOption.NOFOLLOW_LINKS);
        boolean hadRecord = Files.exists(installedRecord, LinkOption.NOFOLLOW_LINKS);
        String previousOwnershipHash = windowsOwnershipRecord ? ownershipEditor.readOwnershipHash() : null;
        boolean[] rollbackIncomplete = {false};
        boolean jarPublished = false;
        boolean launcherPublished = false;
        boolean recordPublished = false;
        try {
            if (hadJar) Files.copy(installedJar, jarBackup, LinkOption.NOFOLLOW_LINKS);
            if (hadLauncher) Files.copy(installedLauncher, launcherBackup, LinkOption.NOFOLLOW_LINKS);
            if (hadRecord) Files.copy(installedRecord, recordBackup, LinkOption.NOFOLLOW_LINKS);
            Files.copy(sourceJar, stagedJar, LinkOption.NOFOLLOW_LINKS);
            Files.copy(sourceLauncher, stagedLauncher, LinkOption.NOFOLLOW_LINKS);
            setExecutableIfPosix(stagedLauncher);
            String jarHash = hash(stagedJar);
            String launcherHash = hash(stagedLauncher);
            Files.writeString(stagedRecord, "JNEW_INSTALL_V1\n" + launcher + "\n" + jarHash + "\n" + launcherHash + "\n" + pathAdded + "\n");
            String recordHash = hash(stagedRecord);
            try {
                publish(stagedJar, installedJar, hadJar);
                jarPublished = true;
                publish(stagedLauncher, installedLauncher, hadLauncher);
                launcherPublished = true;
                publish(stagedRecord, installedRecord, hadRecord);
                recordPublished = true;
                if (windowsOwnershipRecord) ownershipEditor.writeOwnershipHash(recordHash);
            } catch (IOException | SecurityException failure) {
                if (jarPublished) rollback(installedJar, jarBackup, hadJar, jarHash, failure);
                if (launcherPublished) rollback(installedLauncher, launcherBackup, hadLauncher, launcherHash, failure);
                if (recordPublished) rollback(installedRecord, recordBackup, hadRecord, recordHash, failure);
                if (windowsOwnershipRecord) {
                    try {
                        if (previousOwnershipHash == null) ownershipEditor.clearOwnershipHash();
                        else ownershipEditor.writeOwnershipHash(previousOwnershipHash);
                    } catch (IOException | SecurityException restoreFailure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                rollbackIncomplete[0] = failure.getSuppressed().length > 0;
                throw failure;
            }
        } finally {
            Files.deleteIfExists(stagedJar);
            Files.deleteIfExists(stagedLauncher);
            Files.deleteIfExists(stagedRecord);
            if (!rollbackIncomplete[0]) {
                Files.deleteIfExists(jarBackup);
                Files.deleteIfExists(launcherBackup);
                Files.deleteIfExists(recordBackup);
            } else {
                System.err.println("Warning: install rollback was incomplete; backup files remain in " + target + ".");
            }
        }
    }

    private static void publish(Path source, Path destination, boolean replaceOwned) throws IOException {
        if (replaceOwned) replace(source, destination);
        else Files.move(source, destination);
    }

    private static void rollback(Path destination, Path backup, boolean existed, String publishedHash, Exception failure) {
        try {
            if (existed) {
                if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) throw new IOException("The rollback backup is missing: " + backup);
                replace(backup, destination);
            } else if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                requireRegularFile(destination);
                if (!hash(destination).equals(publishedHash)) throw new IOException("The file changed during rollback: " + destination);
                Files.delete(destination);
            }
        } catch (IOException | SecurityException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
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
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a regular file: " + path);
        if (Files.size(path) > 128L * 1024 * 1024) throw new IOException("Refusing an installation file larger than 128 MiB: " + path);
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
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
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
        if (Files.size(path) > 128L * 1024 * 1024) throw new IOException("Refusing to hash an installation file larger than 128 MiB: " + path);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(path)) {
                byte[] buffer = new byte[16_384];
                int read;
                while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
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
