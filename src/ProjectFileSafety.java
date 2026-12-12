import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/** Shared bounded, no-follow inspection for project input and output trees. */
final class ProjectFileSafety {
    static final int MAX_TREE_ENTRIES = 50_000;
    static final int MAX_SOURCE_FILES = 10_000;
    static final long MAX_SOURCE_FILE_BYTES = 16L * 1024 * 1024;
    static final long MAX_TOTAL_SOURCE_BYTES = 256L * 1024 * 1024;
    static final long MAX_BUILD_TREE_BYTES = 1024L * 1024 * 1024;
    static final int MAX_COMPILED_CLASSES = 20_000;
    static final long MAX_CLASS_FILE_BYTES = 16L * 1024 * 1024;
    static final long MAX_TOTAL_CLASS_BYTES = 512L * 1024 * 1024;
    static final long MAX_CONFIGURATION_BYTES = 64L * 1024;
    static final long MAX_INFO_SOURCE_BYTES = 1024L * 1024;

    private ProjectFileSafety() { }

    static TreeSnapshot inspectTree(Path root, Path projectRoot, long maximumBytes) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        BasicFileAttributes rootAttributes = Files.readAttributes(normalizedRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        rejectSpecial(normalizedRoot, rootAttributes);
        if (!rootAttributes.isDirectory()) throw new IOException("Not a directory: " + normalizedRoot);

        FileStore rootStore = Files.getFileStore(normalizedRoot);
        FileStore expectedStore = Files.getFileStore(projectRoot.toAbsolutePath().normalize());
        if (!rootStore.equals(expectedStore)) throw new IOException("Directory is on a different filesystem: " + normalizedRoot);

        List<Path> directories = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        long[] entryCount = {0};
        long[] byteCount = {0};
        Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<>() {
            private void countEntry(Path path) throws IOException {
                entryCount[0]++;
                if (entryCount[0] > MAX_TREE_ENTRIES) throw new IOException("Directory tree exceeds " + MAX_TREE_ENTRIES + " entries: " + normalizedRoot);
            }

            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                rejectSpecial(directory, attributes);
                countEntry(directory);
                if (!Files.getFileStore(directory).equals(rootStore)) {
                    throw new IOException("Mount point or filesystem boundary is not allowed: " + directory);
                }
                directories.add(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                rejectSpecial(file, attributes);
                countEntry(file);
                if (!attributes.isRegularFile()) throw new IOException("Special file is not allowed: " + file);
                if (attributes.size() > maximumBytes - byteCount[0]) {
                    throw new IOException("Directory tree exceeds the configured size limit: " + normalizedRoot);
                }
                byteCount[0] += attributes.size();
                if (byteCount[0] > maximumBytes) throw new IOException("Directory tree exceeds the configured size limit: " + normalizedRoot);
                files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        return new TreeSnapshot(normalizedRoot, List.copyOf(directories), List.copyOf(files), byteCount[0]);
    }

    static void rejectSpecial(Path path, BasicFileAttributes attributes) throws IOException {
        if (attributes.isSymbolicLink() || attributes.isOther()) {
            throw new IOException("Symbolic link or filesystem reparse point is not allowed: " + path);
        }
    }

    static final class TreeSnapshot {
        private final Path root;
        private final List<Path> directories;
        private final List<Path> files;
        private final long bytes;

        TreeSnapshot(Path root, List<Path> directories, List<Path> files, long bytes) {
            this.root = root;
            this.directories = directories;
            this.files = files;
            this.bytes = bytes;
        }

        Path root() { return root; }
        List<Path> directories() { return directories; }
        List<Path> files() { return files; }
        long bytes() { return bytes; }
    }
}
