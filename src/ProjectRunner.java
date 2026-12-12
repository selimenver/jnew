
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class ProjectRunner {
    private static final Pattern MAIN_CLASS = Pattern.compile("\\\"mainClass\\\"\\s*:\\s*\\\"((?:\\\\.|[^\\\"\\\\])*)\\\"");

    private ProjectRunner() { }

    public static int run(String requestedMain) {
        int buildResult = ProjectBuilder.build();
        if (buildResult != 0) return buildResult;

        Path buildDir = Path.of("build").toAbsolutePath().normalize();
        String mainClass = requestedMain;
        if (mainClass == null) {
            try {
                mainClass = configuredMain(Path.of("jnew.json"));
            } catch (IOException e) {
                return CommandParser.error("Could not read jnew.json: " + e.getMessage(), "Fix or remove the mainClass setting, then retry.");
            }
        }
        if (mainClass == null) {
            List<String> candidates;
            try {
                candidates = findMainClasses(buildDir);
            } catch (IOException e) {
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
            return new ProcessBuilder("java", "-cp", buildDir.toString(), mainClass).inheritIO().start().waitFor();
        } catch (IOException e) {
            return CommandParser.error("Could not start the Java application: " + e.getMessage(), "Install a JDK or Java runtime and make sure java is on PATH.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CommandParser.error("Application execution was interrupted.", null);
        }
    }

    private static List<String> findMainClasses(Path buildDir) throws IOException {
        List<String> candidates = new ArrayList<>();
        try (Stream<Path> files = Files.walk(buildDir);
             URLClassLoader loader = new URLClassLoader(new URL[]{buildDir.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            files.filter(Files::isRegularFile).filter(file -> file.getFileName().toString().endsWith(".class"))
                    .forEach(file -> {
                        String name = buildDir.relativize(file).toString().replace(file.getFileSystem().getSeparator(), ".");
                        name = name.substring(0, name.length() - ".class".length());
                        if (hasValidMain(loader, name)) candidates.add(name);
                    });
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
        if (!Files.exists(configPath)) return null;
        String json = Files.readString(configPath);
        Matcher matcher = MAIN_CLASS.matcher(json);
        if (!matcher.find()) return null;
        return unescapeJsonString(matcher.group(1));
    }

    private static String unescapeJsonString(String value) throws IOException {
        StringBuilder decoded = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\') {
                decoded.append(c);
                continue;
            }
            if (++i >= value.length()) throw new IOException("invalid escape in mainClass string");
            char escape = value.charAt(i);
            switch (escape) {
                case '"', '\\', '/' -> decoded.append(escape);
                case 'b' -> decoded.append('\b');
                case 'f' -> decoded.append('\f');
                case 'n' -> decoded.append('\n');
                case 'r' -> decoded.append('\r');
                case 't' -> decoded.append('\t');
                case 'u' -> {
                    if (i + 4 >= value.length()) throw new IOException("invalid unicode escape in mainClass string");
                    try { decoded.append((char) Integer.parseInt(value.substring(i + 1, i + 5), 16)); }
                    catch (NumberFormatException e) { throw new IOException("invalid unicode escape in mainClass string", e); }
                    i += 4;
                }
                default -> throw new IOException("invalid escape in mainClass string");
            }
        }
        return decoded.toString();
    }
}
