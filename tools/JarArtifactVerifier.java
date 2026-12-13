import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class JarArtifactVerifier {
    private static final long MAX_ENTRY_SIZE = 256L * 1024L * 1024L;
    private static final long MAX_ARCHIVE_CONTENT_SIZE = 512L * 1024L * 1024L;

    private JarArtifactVerifier() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Expected a verifier command.");
        }
        switch (args[0]) {
            case "compare":
                requireArguments(args, 3);
                compareJars(Paths.get(args[1]), Paths.get(args[2]));
                break;
            case "verify-output":
                requireArguments(args, 4);
                verifyOutput(Paths.get(args[1]), Paths.get(args[2]), Paths.get(args[3]));
                break;
            case "verify-prebuilt":
                requireArguments(args, 4);
                verifyPrebuilt(Paths.get(args[1]), Paths.get(args[2]), Paths.get(args[3]));
                break;
            case "copy-no-follow":
                requireArguments(args, 3);
                copyNoFollow(Paths.get(args[1]), Paths.get(args[2]));
                break;
            case "sha256-file":
                requireArguments(args, 2);
                System.out.println(sha256File(Paths.get(args[1])));
                break;
            case "extract-entry":
                requireArguments(args, 4);
                extractEntry(Paths.get(args[1]), args[2], Paths.get(args[3]));
                break;
            default:
                throw new IllegalArgumentException("Unknown verifier command: " + args[0]);
        }
    }

    private static void requireArguments(String[] args, int count) {
        if (args.length != count) {
            throw new IllegalArgumentException("Incorrect argument count for " + args[0] + ".");
        }
    }

    private static void compareJars(Path expectedPath, Path actualPath) throws IOException, NoSuchAlgorithmException {
        try (JarFile expected = new JarFile(expectedPath.toFile(), false);
             JarFile actual = new JarFile(actualPath.toFile(), false)) {
            Map<String, JarEntry> expectedEntries = entries(expected);
            Map<String, JarEntry> actualEntries = entries(actual);
            if (!expectedEntries.keySet().equals(actualEntries.keySet())) {
                Set<String> missing = new HashSet<>(expectedEntries.keySet());
                missing.removeAll(actualEntries.keySet());
                Set<String> unexpected = new HashSet<>(actualEntries.keySet());
                unexpected.removeAll(expectedEntries.keySet());
                throw new IOException("JAR entry sets differ. Missing: " + missing + "; unexpected: " + unexpected);
            }
            MessageDigest digest = sha256();
            for (String name : expectedEntries.keySet()) {
                JarEntry expectedEntry = expectedEntries.get(name);
                JarEntry actualEntry = actualEntries.get(name);
                if (expectedEntry.isDirectory() != actualEntry.isDirectory()
                        || !sameContent(expected.getInputStream(expectedEntry),
                                        actual.getInputStream(actualEntry), digest)) {
                    throw new IOException("JAR entry content differs: " + name);
                }
            }
        }
    }

    private static void verifyOutput(Path jarPath, Path outputDirectory, Path manifestPath)
            throws IOException, NoSuchAlgorithmException {
        verifyOutput(jarPath, outputDirectory, manifestPath, true);
    }

    private static void verifyPrebuilt(Path jarPath, Path outputDirectory, Path manifestPath)
            throws IOException, NoSuchAlgorithmException {
        verifyOutput(jarPath, outputDirectory, manifestPath, false);
    }

    private static void verifyOutput(Path jarPath, Path outputDirectory, Path manifestPath, boolean verifyClassBytes)
            throws IOException, NoSuchAlgorithmException {
        Path root = outputDirectory.toAbsolutePath().normalize();
        BasicFileAttributes rootAttributes = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!rootAttributes.isDirectory() || rootAttributes.isSymbolicLink()) {
            throw new IOException("Production output is not a regular directory: " + root);
        }

        Map<String, Path> expectedFiles = new HashMap<>();
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.forEach(path -> {
                try {
                    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isSymbolicLink()) {
                        throw new IOException("Production output contains a symbolic link: " + path);
                    }
                    if (attributes.isRegularFile()) {
                        String name = toJarName(root.relativize(path));
                        if (expectedFiles.put(name, path) != null) {
                            throw new IOException("Duplicate production output entry: " + name);
                        }
                    } else if (!attributes.isDirectory()) {
                        throw new IOException("Production output contains a special file: " + path);
                    }
                } catch (IOException exception) {
                    throw new VerificationFailure(exception);
                }
            });
        } catch (VerificationFailure exception) {
            throw exception.getCause();
        }
        if (expectedFiles.isEmpty()) {
            throw new IOException("Production output is empty.");
        }
        if (expectedFiles.containsKey("META-INF/MANIFEST.MF")) {
            throw new IOException("Production output must not supply a manifest.");
        }
        for (String name : expectedFiles.keySet()) {
            if (name.matches("(^|/)(tests?/|.*RegressionChecks.*\\.class$)")) {
                throw new IOException("Production output contains a regression-test entry: " + name);
            }
        }

        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            Map<String, JarEntry> actualEntries = entries(jar);
            JarEntry manifestEntry = actualEntries.remove("META-INF/MANIFEST.MF");
            if (manifestEntry == null || manifestEntry.isDirectory()) {
                throw new IOException("JAR is missing META-INF/MANIFEST.MF.");
            }
            Set<String> actualFiles = new HashSet<>();
            for (Map.Entry<String, JarEntry> entry : actualEntries.entrySet()) {
                if (!entry.getValue().isDirectory()) {
                    actualFiles.add(entry.getKey());
                } else {
                    String directory = entry.getKey().substring(0, entry.getKey().length() - 1);
                    if (!"META-INF".equals(directory)
                            && !expectedFiles.keySet().stream().anyMatch(name -> name.startsWith(directory + "/"))) {
                        throw new IOException("Unexpected JAR directory entry: " + entry.getKey());
                    }
                }
            }
            if (!expectedFiles.keySet().equals(actualFiles)) {
                Set<String> missing = new HashSet<>(expectedFiles.keySet());
                missing.removeAll(actualFiles);
                Set<String> unexpected = new HashSet<>(actualFiles);
                unexpected.removeAll(expectedFiles.keySet());
                throw new IOException("JAR contents do not match production output. Missing: " + missing
                        + "; unexpected: " + unexpected);
            }

            MessageDigest digest = sha256();
            for (Map.Entry<String, Path> expected : expectedFiles.entrySet()) {
                if (!verifyClassBytes && expected.getKey().endsWith(".class")) {
                    try (InputStream actual = jar.getInputStream(actualEntries.get(expected.getKey()))) {
                        verifyClassFile(actual, expected.getKey());
                    }
                    continue;
                }
                try (InputStream actual = jar.getInputStream(actualEntries.get(expected.getKey()));
                     InputStream compiled = Files.newInputStream(expected.getValue())) {
                    if (!sameContent(compiled, actual, digest)) {
                        throw new IOException("JAR entry differs from production output: " + expected.getKey());
                    }
                }
            }
            verifyManifest(jar.getInputStream(manifestEntry), manifestPath);
        }
    }

    private static void verifyClassFile(InputStream input, String name) throws IOException {
        byte[] magic = new byte[4];
        int offset = 0;
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            int copied = Math.min(count, magic.length - offset);
            if (copied > 0) {
                System.arraycopy(buffer, 0, magic, offset, copied);
                offset += copied;
            }
        }
        if (offset < magic.length || (magic[0] & 0xff) != 0xca || (magic[1] & 0xff) != 0xfe
                || (magic[2] & 0xff) != 0xba || (magic[3] & 0xff) != 0xbe) {
            throw new IOException("JAR class entry has an invalid class-file header: " + name);
        }
    }

    private static void verifyManifest(InputStream actualStream, Path manifestPath) throws IOException {
        try (InputStream actualInput = actualStream; InputStream expectedInput = Files.newInputStream(manifestPath)) {
            Manifest actual = new Manifest(actualInput);
            Manifest expected = new Manifest(expectedInput);
            Map<Object, Object> actualMain = new HashMap<>(actual.getMainAttributes());
            Object createdBy = actualMain.remove(new Attributes.Name("Created-By"));
            if (createdBy == null || !actualMain.equals(expected.getMainAttributes())
                    || !actual.getEntries().equals(expected.getEntries())) {
                throw new IOException("JAR manifest differs from the release manifest.");
            }
            if (!"RuntimeCheck".equals(actual.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS))) {
                throw new IOException("JAR must declare Main-Class: RuntimeCheck.");
            }
        }
    }

    private static Map<String, JarEntry> entries(JarFile jar) throws IOException {
        Map<String, JarEntry> entries = new HashMap<>();
        long totalSize = 0;
        Enumeration<JarEntry> enumeration = jar.entries();
        while (enumeration.hasMoreElements()) {
            JarEntry entry = enumeration.nextElement();
            validateEntryName(entry.getName());
            if (!entry.isDirectory()) {
                long size = entry.getSize();
                if (size < 0 || size > MAX_ENTRY_SIZE || totalSize > MAX_ARCHIVE_CONTENT_SIZE - size) {
                    throw new IOException("JAR entry size is invalid or exceeds verification limits: " + entry.getName());
                }
                totalSize += size;
            }
            if (entries.put(entry.getName(), entry) != null) {
                throw new IOException("Duplicate JAR entry: " + entry.getName());
            }
        }
        return entries;
    }

    private static void validateEntryName(String name) throws IOException {
        if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0) {
            throw new IOException("Unsafe JAR entry name: " + name);
        }
        for (String component : name.split("/")) {
            if ("..".equals(component) || ".".equals(component)) {
                throw new IOException("Unsafe JAR entry name: " + name);
            }
        }
    }

    private static String toJarName(Path relative) {
        StringBuilder name = new StringBuilder();
        for (Path component : relative) {
            if (name.length() > 0) {
                name.append('/');
            }
            name.append(component);
        }
        return name.toString();
    }

    private static boolean sameContent(InputStream left, InputStream right, MessageDigest digest)
            throws IOException {
        try (InputStream leftInput = left; InputStream rightInput = right) {
            byte[] leftHash = hash(leftInput, digest);
            byte[] rightHash = hash(rightInput, digest);
            return MessageDigest.isEqual(leftHash, rightHash);
        }
    }

    private static byte[] hash(InputStream input, MessageDigest digest) throws IOException {
        digest.reset();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            digest.update(buffer, 0, count);
        }
        return digest.digest();
    }

    private static MessageDigest sha256() throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256");
    }

    private static void copyNoFollow(Path sourcePath, Path destinationPath) throws IOException {
        Path source = sourcePath.toAbsolutePath();
        Path destination = destinationPath.toAbsolutePath();
        verifyPathComponents(source, true);
        verifyPathComponents(destination.getParent(), true);
        BasicFileAttributes before = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink()) {
            throw new IOException("Input is not a regular non-symlink file: " + source);
        }

        try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             FileChannel output = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            BasicFileAttributes after = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || after.isSymbolicLink()
                    || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))) {
                throw new IOException("Input identity changed while opening: " + source);
            }
            long position = 0;
            long size = input.size();
            while (position < size) {
                long copied = input.transferTo(position, size - position, output);
                if (copied <= 0) {
                    throw new IOException("Could not copy the complete input: " + source);
                }
                position += copied;
            }
            output.force(true);
        }
    }

    private static String sha256File(Path path) throws IOException, NoSuchAlgorithmException {
        Path absolute = path.toAbsolutePath();
        verifyPathComponents(absolute, true);
        BasicFileAttributes before = Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.isSymbolicLink()) {
            throw new IOException("Hash input is not a regular non-symlink file: " + absolute);
        }
        MessageDigest digest = sha256();
        try (FileChannel channel = FileChannel.open(absolute, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes opened = Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!opened.isRegularFile() || opened.isSymbolicLink()
                    || (before.fileKey() != null && !before.fileKey().equals(opened.fileKey()))
                    || channel.size() != before.size()) {
                throw new IOException("Hash input identity changed while opening: " + absolute);
            }
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            while (channel.read(buffer) != -1) {
                buffer.flip();
                digest.update(buffer);
                buffer.clear();
            }
            BasicFileAttributes after = Files.readAttributes(absolute, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || after.isSymbolicLink()
                    || (before.fileKey() != null && !before.fileKey().equals(after.fileKey()))
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
                throw new IOException("Hash input changed while being read: " + absolute);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder hexadecimal = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            hexadecimal.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            hexadecimal.append(Character.forDigit(value & 0x0f, 16));
        }
        return hexadecimal.toString();
    }

    private static void verifyPathComponents(Path path, boolean includeLeaf) throws IOException {
        if (path == null) {
            throw new IOException("A path has no parent directory.");
        }
        Path absolute = path.toAbsolutePath();
        Path current = absolute.getRoot();
        if (current == null) {
            throw new IOException("Path is not absolute: " + absolute);
        }
        BasicFileAttributes rootAttributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!rootAttributes.isDirectory() || rootAttributes.isSymbolicLink()) {
            throw new IOException("Unsafe path root: " + current);
        }
        int limit = includeLeaf ? absolute.getNameCount() : Math.max(0, absolute.getNameCount() - 1);
        for (int index = 0; index < limit; index++) {
            Path component = absolute.getName(index);
            if (".".equals(component.toString())) {
                continue;
            }
            if ("..".equals(component.toString())) {
                current = current.getParent();
                if (current == null) {
                    throw new IOException("Path escapes its filesystem root: " + absolute);
                }
                continue;
            }
            current = current.resolve(component);
            BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || (index + 1 < limit && !attributes.isDirectory())) {
                throw new IOException("Path contains a symbolic link or non-directory component: " + current);
            }
        }
    }

    private static void extractEntry(Path archivePath, String entryName, Path destination) throws IOException {
        validateEntryName(entryName);
        Path absoluteDestination = destination.toAbsolutePath().normalize();
        verifyPathComponents(absoluteDestination.getParent(), true);
        try (ZipFile archive = new ZipFile(archivePath.toFile())) {
            ZipEntry entry = archive.getEntry(entryName);
            if (entry == null || entry.isDirectory()) {
                throw new IOException("Archive entry is missing or is not a file: " + entryName);
            }
            Enumeration<? extends ZipEntry> entries = archive.entries();
            int matches = 0;
            while (entries.hasMoreElements()) {
                if (entryName.equals(entries.nextElement().getName())) {
                    matches++;
                }
            }
            if (matches != 1) {
                throw new IOException("Archive entry is duplicated: " + entryName);
            }
            try (InputStream input = archive.getInputStream(entry);
                 OutputStream output = Files.newOutputStream(absoluteDestination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                input.transferTo(output);
            }
        }
    }

    private static final class VerificationFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final IOException cause;

        VerificationFailure(IOException cause) {
            super(cause);
            this.cause = cause;
        }

        @Override public synchronized IOException getCause() {
            return cause;
        }
    }
}
