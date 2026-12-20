import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Strict, dependency-free JSON handling for project configuration and lockfiles. */
final class ProjectConfiguration {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_STRING_CHARS = 8_192;

    private ProjectConfiguration() { }

    static Map<String, Object> read(Path file) throws IOException {
        return read(file, ProjectFileSafety.MAX_CONFIGURATION_BYTES, "jnew.json");
    }

    static Map<String, Object> read(Path file, long maximumBytes, String description) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return new LinkedHashMap<>();
        var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(file, attributes);
        if (!attributes.isRegularFile()) throw new IOException(description + " must be a regular file.");
        if (attributes.size() > maximumBytes) throw new IOException(sizeLimitMessage(description, maximumBytes));
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) maximumBytes + 1);
        }
        if (bytes.length > maximumBytes) throw new IOException(sizeLimitMessage(description, maximumBytes));
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            Object value = new JsonParser(json, description).parse();
            if (!(value instanceof Map<?, ?> object)) throw new IOException(description + " must contain a JSON object.");
            @SuppressWarnings("unchecked") Map<String, Object> result = (Map<String, Object>) object;
            return result;
        } catch (CharacterCodingException e) {
            throw new IOException(description + " is not valid UTF-8.", e);
        }
    }

    static void write(Path file, Map<String, Object> object, String description) throws IOException {
        String json = writeValue(object) + "\n";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > ProjectFileSafety.MAX_CONFIGURATION_BYTES) {
            throw new IOException(sizeLimitMessage(description, ProjectFileSafety.MAX_CONFIGURATION_BYTES));
        }
        Path target = file.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The project directory is not available for " + description + ".");
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(target, attributes);
            if (!attributes.isRegularFile()) throw new IOException(description + " must be a regular file.");
        }
        Path temporary = parent.resolve(".jnew-config-" + UUID.randomUUID() + ".tmp");
        try {
            Files.write(temporary, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            var attributes = Files.readAttributes(temporary, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(temporary, attributes);
            if (!attributes.isRegularFile() || attributes.size() != bytes.length) {
                throw new IOException("Could not safely stage " + description + ".");
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                try { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
                catch (IOException collision) {
                    if (!acceptIdenticalConcurrentWrite(temporary, target)) throw collision;
                }
            } catch (IOException collision) {
                if (!acceptIdenticalConcurrentWrite(temporary, target)) throw collision;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String sizeLimitMessage(String description, long maximumBytes) {
        if (maximumBytes % 1024 == 0) {
            return description + " exceeds the " + (maximumBytes / 1024) + " KiB (" + maximumBytes + " bytes) size limit.";
        }
        return description + " exceeds the " + maximumBytes + " byte size limit.";
    }

    private static boolean acceptIdenticalConcurrentWrite(Path temporary, Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(target, attributes);
            if (attributes.isRegularFile() && Files.mismatch(temporary, target) == -1L) {
                Files.delete(temporary);
                return true;
            }
        }
        return false;
    }

    private static String writeValue(Object value) throws IOException {
        if (value == null) return "null";
        if (value instanceof String text) return quote(text);
        if (value instanceof Boolean || value instanceof BigDecimal) return value.toString();
        if (value instanceof JsonNumber number) return number.text();
        if (value instanceof Map<?, ?> object) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IOException("JSON object keys must be strings.");
                sorted.put(key, entry.getValue());
            }
            StringBuilder result = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) result.append(',');
                result.append("\n").append("  ").append(quote(entry.getKey())).append(": ").append(writeValue(entry.getValue()));
                first = false;
            }
            if (!first) result.append("\n");
            return result.append('}').toString();
        }
        if (value instanceof List<?> array) {
            StringBuilder result = new StringBuilder("[");
            for (int i = 0; i < array.size(); i++) {
                if (i > 0) result.append(", ");
                result.append(writeValue(array.get(i)));
            }
            return result.append(']').toString();
        }
        throw new IOException("Unsupported JSON value type: " + value.getClass().getName());
    }

    private static String quote(String text) throws IOException {
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (c < 0x20) result.append(String.format(java.util.Locale.ROOT, "\\u%04X", (int) c));
                    else result.append(c);
                }
            }
        }
        return result.append('"').toString();
    }

    private static final class JsonParser {
        private final String input;
        private final String description;
        private int position;

        JsonParser(String input, String description) {
            this.input = input;
            this.description = description;
        }

        Object parse() throws IOException {
            whitespace();
            Object result = object(0);
            whitespace();
            if (position != input.length()) fail("unexpected content after the JSON value");
            return result;
        }

        private Object value(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            whitespace();
            return switch (peek()) {
                case '"' -> string();
                case '{' -> object(depth + 1);
                case '[' -> array(depth + 1);
                case 't' -> { literal("true"); yield Boolean.TRUE; }
                case 'f' -> { literal("false"); yield Boolean.FALSE; }
                case 'n' -> { literal("null"); yield null; }
                default -> number();
            };
        }

        private Map<String, Object> object(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            expect('{');
            whitespace();
            Map<String, Object> object = new LinkedHashMap<>();
            if (take('}')) return object;
            while (true) {
                whitespace();
                String key = string();
                if (object.containsKey(key)) fail("duplicate object key '" + key + "'");
                whitespace();
                expect(':');
                object.put(key, value(depth + 1));
                whitespace();
                if (take('}')) return object;
                expect(',');
            }
        }

        private List<Object> array(int depth) throws IOException {
            if (depth > MAX_DEPTH) fail("JSON nesting exceeds " + MAX_DEPTH + " levels");
            expect('[');
            whitespace();
            List<Object> array = new ArrayList<>();
            if (take(']')) return array;
            while (true) {
                array.add(value(depth + 1));
                whitespace();
                if (take(']')) return array;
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
                } else result.append(c);
                if (result.length() > MAX_STRING_CHARS) fail("JSON string exceeds " + MAX_STRING_CHARS + " characters");
            }
            fail("unterminated string");
            return null;
        }

        private JsonNumber number() throws IOException {
            int start = position;
            take('-');
            if (take('0')) {
                if (isDigit(peek())) fail("leading zero in number");
            } else digits(true);
            if (take('.')) digits(true);
            if (take('e') || take('E')) {
                if (!take('+')) take('-');
                digits(true);
            }
            if (position == start) fail("invalid JSON value");
            return new JsonNumber(input.substring(start, position));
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
                    if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) fail("unpaired unicode surrogate in string");
                    i++;
                } else if (Character.isLowSurrogate(c)) fail("unpaired unicode surrogate in string");
            }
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
        private void fail(String message) throws IOException { throw new IOException("Invalid " + description + " at character " + position + ": " + message + "."); }
        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    }

    static record JsonNumber(String text) { }
}