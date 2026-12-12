import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Runs Git without a shell and confines initialization to the generator's staging directory. */
final class GitInitializer {
    private static final List<String> REPOSITORY_REDIRECT_VARIABLES = List.of(
            "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR",
            "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES"
    );

    private GitInitializer() { }

    static boolean isAvailable() {
        Process probe = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("git", "--version")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            clearRepositoryRedirects(builder.environment());
            probe = builder.start();
            if (!probe.waitFor(5, TimeUnit.SECONDS)) {
                stopProcess(probe);
                return false;
            }
            return probe.exitValue() == 0;
        } catch (IOException | SecurityException e) {
            return false;
        } catch (InterruptedException e) {
            if (probe != null) stopProcess(probe);
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static void initialize(Path stagingDirectory) throws IOException {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("git", "init", "--quiet")
                    .directory(stagingDirectory.toFile())
                    .inheritIO();
            clearRepositoryRedirects(builder.environment());
            process = builder.start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                stopProcess(process);
                throw new IOException("git init exceeded the 30-second time limit.");
            }
            if (process.exitValue() != 0) {
                throw new IOException("git init failed with exit code " + process.exitValue() + ".");
            }

            Path metadata = stagingDirectory.resolve(".git");
            BasicFileAttributes attributes = Files.readAttributes(metadata, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther() || !attributes.isDirectory()) {
                throw new IOException("git init did not create a regular .git directory.");
            }
        } catch (InterruptedException e) {
            if (process != null) stopProcess(process);
            Thread.currentThread().interrupt();
            throw new IOException("git init was interrupted.", e);
        } catch (SecurityException e) {
            throw new IOException("Git could not be started: " + e.getMessage(), e);
        }
    }

    private static void clearRepositoryRedirects(Map<String, String> environment) {
        Iterator<String> names = environment.keySet().iterator();
        while (names.hasNext()) {
            String name = names.next();
            for (String redirectVariable : REPOSITORY_REDIRECT_VARIABLES) {
                if (name.equalsIgnoreCase(redirectVariable)) {
                    names.remove();
                    break;
                }
            }
        }
    }

    private static void stopProcess(Process process) {
        process.destroyForcibly();
        boolean interrupted = false;
        while (process.isAlive()) {
            try { process.waitFor(); }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
