import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Base64;

/** Reads and updates only the current user's persistent PATH registry value. */
final class WindowsPath {
    private static final String KEY = "HKCU\\Environment";
    private static final String INSTALL_KEY = "HKCU\\Software\\jnew";
    private static final String INSTALL_HASH_VALUE = "InstallRecordSha256";
    private static final Duration PROCESS_TIMEOUT = Duration.ofSeconds(15);
    // A maximal Windows PATH (32,767 UTF-16 code units) is about 87 KiB after
    // Base64 encoding in read(); leave bounded headroom for its type prefix.
    private static final int MAX_OUTPUT_BYTES = 128 * 1024;

    private WindowsPath() { }

    static final class Value {
        private final String type;
        private final String data;

        Value(String type, String data) { this.type = type; this.data = data; }

        boolean contains(Path target) {
            String expected = normalize(target.toString());
            for (String entry : data.split(";", -1)) {
                if (!entry.isBlank() && normalize(entry).equalsIgnoreCase(expected)) return true;
            }
            return false;
        }

        Value append(Path target) { return new Value(type, data.isEmpty() ? target.toString() : data + ";" + target); }

        Value without(Path target) {
            String expected = normalize(target.toString());
            List<String> kept = new ArrayList<>();
            for (String entry : data.split(";", -1)) {
                if (entry.isBlank() || !normalize(entry).equalsIgnoreCase(expected)) kept.add(entry);
            }
            return new Value(type, String.join(";", kept));
        }

        String type() { return type; }
        String data() { return data; }
        boolean sameAs(Value other) { return other != null && type.equals(other.type) && data.equals(other.data); }
    }

    static class Editor {
        Value read() throws IOException {
            String script = "$ErrorActionPreference='Stop'; $k=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment',$false); "
                    + "if($null -eq $k){[Console]::WriteLine('MISSING'); exit 0}; try { "
                    + "if($k.GetValueNames() -notcontains 'Path'){[Console]::WriteLine('MISSING'); exit 0}; "
                    + "$t=$k.GetValueKind('Path').ToString(); if($t -eq 'String'){$t='REG_SZ'} elseif($t -eq 'ExpandString'){$t='REG_EXPAND_SZ'}; "
                    + "$v=[string]$k.GetValue('Path','',[Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames); "
                    + "[Console]::WriteLine($t+':'+[Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($v))) "
                    + "} finally {$k.Dispose()}";
            ProcessResult result = run(List.of(powerShellExecutable(), "-NoProfile", "-NonInteractive", "-Command", script));
            if (result.exitCode() != 0) throw new IOException("Could not read the current user's Environment registry value: " + result.output().trim());
            String output = result.output().trim();
            if (output.equals("MISSING")) return new Value("REG_EXPAND_SZ", "");
            int separator = output.indexOf(':');
            if (separator < 1) throw new IOException("Could not decode the user's Path registry value.");
            String type = output.substring(0, separator).toUpperCase(Locale.ROOT);
            if (!type.equals("REG_SZ") && !type.equals("REG_EXPAND_SZ")) throw new IOException("The user's Path registry value has unsupported type " + type + ".");
            try {
                String data = new String(Base64.getDecoder().decode(output.substring(separator + 1)), java.nio.charset.StandardCharsets.UTF_16LE);
                return new Value(type, data);
            } catch (IllegalArgumentException e) {
                throw new IOException("Could not decode the user's Path registry value.", e);
            }
        }

        void write(Value value) throws IOException {
            runChecked(List.of(registryExecutable(), "add", KEY, "/v", "Path", "/t", value.type(), "/d", value.data(), "/f"));
        }

        boolean writeIfUnchanged(Value expected, Value replacement) throws IOException {
            // This narrows the lost-update window. The Windows registry API used here
            // exposes no portable compare-and-swap operation, so this is not atomic.
            Value current = read();
            if (!current.sameAs(expected)) return false;
            if (replacement.data().isEmpty()) {
                runChecked(List.of(registryExecutable(), "delete", KEY, "/v", "Path", "/f"));
            } else {
                write(replacement);
            }
            return true;
        }

        void writeOwnershipHash(String hash) throws IOException {
            if (!hash.matches("[0-9a-f]{64}")) throw new IOException("Invalid ownership-record hash.");
            runChecked(List.of(registryExecutable(), "add", INSTALL_KEY, "/v", INSTALL_HASH_VALUE, "/t", "REG_SZ", "/d", hash, "/f"));
        }

        void verifyOwnershipHash(String expectedHash) throws IOException {
            String actual = readOwnershipHash();
            if (!expectedHash.equals(actual)) {
                throw new IOException("The ownership record does not match the current-user installation record; refusing to delete files.");
            }
        }

        String readOwnershipHash() throws IOException {
            String script = "$k=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\\jnew',$false); "
                    + "if($null -eq $k){[Console]::WriteLine('MISSING'); exit 0}; try { "
                    + "if($k.GetValueNames() -notcontains 'InstallRecordSha256'){[Console]::WriteLine('MISSING'); exit 0}; "
                    + "[Console]::WriteLine([string]$k.GetValue('InstallRecordSha256','')) } finally {$k.Dispose()}";
            ProcessResult result = run(List.of(powerShellExecutable(), "-NoProfile", "-NonInteractive", "-Command", script));
            if (result.exitCode() != 0) throw new IOException("Could not read the current-user installation ownership hash: " + result.output().trim());
            String output = result.output().trim();
            return output.equals("MISSING") ? null : output;
        }

        void deleteOwnershipHash() throws IOException {
            ProcessResult result = run(List.of(registryExecutable(), "delete", INSTALL_KEY, "/v", INSTALL_HASH_VALUE, "/f"));
            if (result.exitCode() != 0) throw new IOException("Could not remove the installation ownership record: " + result.output().trim());
        }

        void clearOwnershipHash() throws IOException {
            String script = "$k=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Software\\jnew',$true); "
                    + "if($null -ne $k){try{$k.DeleteValue('InstallRecordSha256',$false)}finally{$k.Dispose()}}";
            ProcessResult result = run(List.of(powerShellExecutable(), "-NoProfile", "-NonInteractive", "-Command", script));
            if (result.exitCode() != 0) throw new IOException("Could not restore the previous ownership record state: " + result.output().trim());
        }

        boolean remove(Path target) throws IOException {
            Value value = read();
            if (!value.contains(target)) return false;
            Value updated = value.without(target);
            if (!writeIfUnchanged(value, updated)) throw new IOException("The current user's PATH changed during uninstall; it was preserved. Remove " + target + " manually if desired.");
            return true;
        }

    }

    private static String normalize(String entry) {
        String value = entry.replace('/', '\\');
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) value = value.substring(1, value.length() - 1);
        while (value.length() > 3 && value.endsWith("\\")) value = value.substring(0, value.length() - 1);
        // Registry PATH values can contain variables whose process environment may
        // be stale. Keep those spellings unresolved and compare only literally.
        if (!value.contains("%")) {
            try { value = Path.of(value).normalize().toString().replace('/', '\\'); }
            catch (RuntimeException ignored) { /* Compare malformed entries conservatively as text. */ }
        }
        return value;
    }

    private static String powerShellExecutable() throws IOException {
        String root = System.getenv("SystemRoot");
        if (root == null || root.isBlank()) throw new IOException("SystemRoot is unavailable; cannot read the user PATH registry value.");
        return Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString();
    }

    private static String registryExecutable() throws IOException {
        String root = System.getenv("SystemRoot");
        if (root == null || root.isBlank()) throw new IOException("SystemRoot is unavailable; cannot update the user PATH registry value.");
        return Path.of(root, "System32", "reg.exe").toString();
    }

    private static void runChecked(List<String> command) throws IOException {
        ProcessResult result = run(command);
        if (result.exitCode() != 0) throw new IOException("Windows registry command failed: " + result.output().trim());
    }

    static ProcessResult run(List<String> command) throws IOException {
        return run(command, PROCESS_TIMEOUT, MAX_OUTPUT_BYTES);
    }

    static ProcessResult run(List<String> command, Duration timeout, int maxOutputBytes) throws IOException {
        if (timeout.isNegative() || timeout.isZero() || maxOutputBytes < 1) throw new IllegalArgumentException("Invalid process limits.");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        ByteArrayOutputStream captured = new ByteArrayOutputStream(Math.min(maxOutputBytes, 8_192));
        boolean[] truncated = {false};
        Thread reader = new Thread(() -> drain(process, captured, maxOutputBytes, truncated), "jnew-registry-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                terminate(process);
                joinReader(reader, process);
                throw new IOException("Windows registry process timed out after " + timeout.toMillis() + " ms: " + command.get(0));
            }
            joinReader(reader, process);
            String output = new String(captured.toByteArray(), Charset.defaultCharset());
            if (truncated[0]) output += "\n[process output truncated]";
            return new ProcessResult(process.exitValue(), output);
        } catch (InterruptedException e) {
            terminate(process);
            joinReaderUninterruptibly(reader, process);
            Thread.currentThread().interrupt();
            throw new IOException("Windows registry operation was interrupted.", e);
        }
    }

    private static void drain(Process process, ByteArrayOutputStream captured, int maximum, boolean[] truncated) {
        try (var input = process.getInputStream()) {
            byte[] buffer = new byte[4_096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                synchronized (captured) {
                    int remaining = maximum - captured.size();
                    if (remaining > 0) captured.write(buffer, 0, Math.min(remaining, count));
                    if (count > remaining) truncated[0] = true;
                }
            }
        } catch (IOException ignored) { /* Process termination closes the stream. */ }
    }

    private static void terminate(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        try {
            if (!process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) process.destroyForcibly();
            for (ProcessHandle child : descendants) {
                if (child.isAlive()) child.destroyForcibly();
            }
            process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (descendants.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) Thread.sleep(25);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
            Thread.currentThread().interrupt();
        }
    }

    private static void joinReader(Thread reader, Process process) throws InterruptedException {
        reader.join(1_000);
        if (reader.isAlive()) {
            try { process.getInputStream().close(); }
            catch (IOException ignored) { /* The process may already have closed its stream. */ }
            reader.join(1_000);
        }
    }

    private static void joinReaderUninterruptibly(Thread reader, Process process) {
        boolean interrupted = false;
        try {
            try { process.getInputStream().close(); }
            catch (IOException ignored) { /* The process may already have closed its stream. */ }
            while (reader.isAlive()) {
                try { reader.join(250); }
                catch (InterruptedException e) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    record ProcessResult(int exitCode, String output) { }
}
