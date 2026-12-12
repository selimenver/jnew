
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.nio.file.attribute.BasicFileAttributes;

public final class ProjectRunner {
    private ProjectRunner() { }

    public static int run(String requestedMain) {
        int buildResult = ProjectBuilder.build();
        if (buildResult != 0) return buildResult;

        Path buildDir = Path.of("build").toAbsolutePath().normalize();
        String mainClass = requestedMain;
        if (mainClass == null) {
            try {
                mainClass = configuredMain(Path.of("jnew.json"));
            } catch (IOException | SecurityException e) {
                return CommandParser.error("Could not read jnew.json: " + e.getMessage(), "Fix or remove the mainClass setting, then retry.");
            }
        }
        if (mainClass == null) {
            List<String> candidates;
            try {
                candidates = findMainClasses(buildDir);
            } catch (IOException | ArithmeticException | SecurityException e) {
                return CommandParser.error("Could not inspect compiled classes: " + e.getMessage(), null);
            }
            if (candidates.isEmpty()) {
                return CommandParser.error("No runnable main method was found in the compiled project.", "Add public static void main(String[] args), or configure mainClass in jnew.json.");
            }
            if (candidates.size() > 1) {
                return CommandParser.error("More than one entry point was found: " + String.join(", ", candidates) + ".", "Choose one with 'jnew run --main <fully-qualified-class>' or set mainClass in jnew.json.");
            }
            mainClass = candidates.get(0);
        }

        try {
            if (!hasValidMain(buildDir, mainClass)) {
                return CommandParser.error("Class '" + mainClass + "' was not found or does not have public static void main(String[] args).", "Choose a compiled class with a valid main method.");
            }
            System.out.println("Running " + mainClass + "...");
            return new ProcessBuilder(ProjectBuilder.javaTool("java"), "-cp", buildDir.toString(), mainClass).inheritIO().start().waitFor();
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not start the Java application: " + e.getMessage(), "Install a JDK or Java runtime and make sure java is on PATH.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CommandParser.error("Application execution was interrupted.", null);
        }
    }

    private static List<String> findMainClasses(Path buildDir) throws IOException {
        List<String> candidates = new ArrayList<>();
        int classCount = 0;
        long totalClassBytes = 0;
        ProjectFileSafety.TreeSnapshot tree = ProjectFileSafety.inspectTree(buildDir, buildDir.getParent(), ProjectFileSafety.MAX_BUILD_TREE_BYTES);
        try (URLClassLoader loader = new URLClassLoader(new URL[]{buildDir.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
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

    private static boolean hasValidMain(Path buildDir, String className) throws IOException {
        try (URLClassLoader loader = new URLClassLoader(new URL[]{buildDir.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            return hasValidMain(loader, className);
        }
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
        if (!Files.exists(configPath, LinkOption.NOFOLLOW_LINKS)) return null;
        BasicFileAttributes attributes = Files.readAttributes(configPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(configPath, attributes);
        if (!attributes.isRegularFile()) throw new IOException("jnew.json must be a regular file.");
        if (attributes.size() > ProjectFileSafety.MAX_CONFIGURATION_BYTES) throw new IOException("jnew.json exceeds the 64 KiB size limit.");
        byte[] bytes;
        try (InputStream input = Files.newInputStream(configPath, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) ProjectFileSafety.MAX_CONFIGURATION_BYTES + 1);
        }
        if (bytes.length > ProjectFileSafety.MAX_CONFIGURATION_BYTES) throw new IOException("jnew.json exceeds the 64 KiB size limit.");
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            return new JsonMainClassParser(json).parse();
        } catch (CharacterCodingException e) {
            throw new IOException("jnew.json is not valid UTF-8.", e);
        }
    }

    /** Small strict JSON reader for the top-level config field; no dependency needed. */
    private static final class JsonMainClassParser {
        private static final int MAX_DEPTH = 32;
        private static final int MAX_STRING_CHARS = 8_192;
        private final String input;
        private int position;

        JsonMainClassParser(String input) { this.input = input; }

        String parse() throws IOException {
            whitespace();
            expect('{');
            whitespace();
            String mainClass = null;
            Set<String> keys = new HashSet<>();
            if (!take('}')) {
                while (true) {
                    whitespace();
                    String key = string();
                    if (!keys.add(key)) fail("duplicate object key '" + key + "'");
                    whitespace();
                    expect(':');
                    whitespace();
                    if (key.equals("mainClass")) {
                        if (peek() != '"') fail("mainClass must be a string");
                        mainClass = string();
                    } else {
                        value(1);
                    }
                    whitespace();
                    if (take('}')) break;
                    expect(',');
                }
            }
            whitespace();
            if (position != input.length()) fail("unexpected content after the JSON object");
            return mainClass;
        }

        private void value(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            whitespace();
            char c = peek();
            if (c == '"') { string(); return; }
            if (c == '{') { object(depth + 1); return; }
            if (c == '[') { array(depth + 1); return; }
            if (c == 't') { literal("true"); return; }
            if (c == 'f') { literal("false"); return; }
            if (c == 'n') { literal("null"); return; }
            number();
        }

        private void object(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            expect('{');
            whitespace();
            Set<String> keys = new HashSet<>();
            if (take('}')) return;
            while (true) {
                whitespace();
                String key = string();
                if (!keys.add(key)) fail("duplicate object key '" + key + "'");
                whitespace(); expect(':'); value(depth + 1); whitespace();
                if (take('}')) return;
                expect(',');
            }
        }

        private void array(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            expect('['); whitespace();
            if (take(']')) return;
            while (true) {
                value(depth + 1); whitespace();
                if (take(']')) return;
                expect(',');
            }
        }

        private String string() throws IOException {
            expect('"');
            StringBuilder result = new StringBuilder();
            while (position < input.length()) {
                char c = input.charAt(position++);
                if (c == '"') {
                    validateSurrogates(result);
                    return result.toString();
                }
                if (c < 0x20) fail("unescaped control character in string");
                if (c == '\\') {
                    if (position >= input.length()) fail("incomplete string escape");
                    char escape = input.charAt(position++);
                    switch (escape) {
                        case '"', '\\', '/' -> result.append(escape);
                        case 'b' -> result.append('\b');
                        case 'f' -> result.append('\f');
                        case 'n' -> result.append('\n');
                        case 'r' -> result.append('\r');
                        case 't' -> result.append('\t');
                        case 'u' -> result.append(unicodeEscape());
                        default -> fail("invalid string escape");
                    }
                } else {
                    result.append(c);
                }
                if (result.length() > MAX_STRING_CHARS) fail("JSON string exceeds " + MAX_STRING_CHARS + " characters");
            }
            fail("unterminated string");
            return null;
        }

        private char unicodeEscape() throws IOException {
            if (position + 4 > input.length()) fail("incomplete unicode escape");
            int codeUnit = 0;
            for (int i = 0; i < 4; i++) {
                char c = input.charAt(position++);
                int digit = c >= '0' && c <= '9' ? c - '0'
                        : c >= 'a' && c <= 'f' ? c - 'a' + 10
                        : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (digit < 0) fail("invalid unicode escape");
                codeUnit = (codeUnit << 4) | digit;
            }
            return (char) codeUnit;
        }

        private void validateSurrogates(StringBuilder value) throws IOException {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                        fail("unpaired unicode surrogate in string");
                    }
                    i++;
                } else if (Character.isLowSurrogate(c)) {
                    fail("unpaired unicode surrogate in string");
                }
            }
        }

        private void number() throws IOException {
            int start = position;
            take('-');
            if (take('0')) {
                if (isDigit(peek())) fail("leading zero in number");
            } else {
                digits(true);
            }
            if (take('.')) digits(true);
            if (take('e') || take('E')) {
                if (!take('+')) take('-');
                digits(true);
            }
            if (position == start) fail("invalid JSON value");
        }

        private void digits(boolean required) throws IOException {
            int start = position;
            while (isDigit(peek())) position++;
            if (required && position == start) fail("expected a digit");
        }

        private void literal(String literal) throws IOException {
            if (!input.startsWith(literal, position)) fail("invalid JSON value");
            position += literal.length();
        }

        private void whitespace() {
            while (position < input.length()) {
                char c = input.charAt(position);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') position++;
                else break;
            }
        }

        private char peek() { return position < input.length() ? input.charAt(position) : '\0'; }
        private boolean take(char expected) { if (peek() == expected) { position++; return true; } return false; }
        private void expect(char expected) throws IOException { if (!take(expected)) fail("expected '" + expected + "'"); }
        private void fail(String message) throws IOException { throw new IOException("Invalid jnew.json at character " + position + ": " + message + "."); }
        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    }
}
