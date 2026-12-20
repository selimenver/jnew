
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Set;

public final class ProjectGenerator {
    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
            "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
            "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
            "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp", "super",
            "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void", "volatile", "while",
            "true", "false", "null", "_", "var", "yield", "record", "sealed", "permits", "non-sealed",
            "module", "open", "opens", "exports", "requires", "transitive", "to", "uses", "provides", "with", "when"
    );

    private ProjectGenerator() { }

    public static void list() {
        System.out.println("Available templates:");
        System.out.println("  console  - Java application that prints Hello, World!");
        System.out.println("  library  - Reusable Java class with an example method");
        System.out.println("  web      - Loopback JTE website with an interactive counter");
    }

    public static int create(String template, String name) {
        return create(template, name, false);
    }

    public static int create(String template, String name, boolean initializeGit) {
        if (!Set.of("console", "library", "web").contains(template)) {
            return CommandParser.error("Unknown template '" + template + "'.", "Available templates: console, library, web.");
        }
        if (!isValidProjectName(name)) {
            return CommandParser.error("'" + name + "' is not a valid Java project name.", "Use a Java identifier (letters, digits, and underscores; do not start with a digit or use a keyword).");
        }
        Path parent = Path.of("").toAbsolutePath().normalize();
        Path root = parent.resolve(name);
        Path staging = null;
        try {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                return CommandParser.error("The path '" + root + "' already exists.", "Choose another project name; jnew does not overwrite existing files.");
            }
            if (initializeGit && !GitInitializer.isAvailable()) {
                return CommandParser.error("Git is unavailable, but --git was requested.", "Install Git and ensure git is on PATH, then retry.");
            }
            staging = Files.createTempDirectory(parent, ".jnew-project-");
            Files.createDirectory(staging.resolve("src"));
            switch (template) {
                case "console" -> writeConsole(staging);
                case "library" -> writeLibrary(staging, name);
                case "web" -> writeWeb(staging, name);
                default -> throw new IllegalStateException("Validated template was not handled.");
            }
            writeNew(staging.resolve(".gitignore"), "build/\n*.class\n");
            writeNew(staging.resolve("README.md"), readme(name, template));
            if (initializeGit) {
                try {
                    GitInitializer.initialize(staging);
                } catch (IOException e) {
                    return CommandParser.error("Git initialization failed: " + e.getMessage(), "The project was not published; resolve the Git issue and retry.");
                }
            }
            // No REPLACE_EXISTING: if another process creates the destination, the move fails.
            Files.move(staging, root);
            System.out.println("Created " + template + " project '" + CommandParser.safeDisplay(name) + "'.");
            return 0;
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return CommandParser.error("The path '" + root + "' already exists.", "Choose another project name; jnew does not overwrite existing files.");
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not create project '" + name + "': " + e.getMessage(), "Check that the destination is writable and try again.");
        } finally {
            // If publication failed, clean only our random staging directory without following links.
            try {
                if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(staging);
            } catch (IOException | SecurityException e) {
                System.err.println("Warning: could not remove temporary project files: " + e.getMessage());
            }
        }
    }

    static boolean isValidProjectName(String name) {
        if (name == null || name.isEmpty() || JAVA_KEYWORDS.contains(name)) return false;
        int first = name.codePointAt(0);
        if (!Character.isJavaIdentifierStart(first)) return false;
        for (int i = Character.charCount(first); i < name.length();) {
            int codePoint = name.codePointAt(i);
            if (!Character.isJavaIdentifierPart(codePoint)) return false;
            i += Character.charCount(codePoint);
        }
        return true;
    }

    private static void writeConsole(Path root) throws IOException {
        writeNew(root.resolve("src").resolve("Main.java"), """
                public class Main {
                    public static void main(String[] args) {
                        System.out.println("Hello, World!");
                    }
                }
                """);
    }

    private static void writeLibrary(Path root, String name) throws IOException {
        writeNew(root.resolve("src").resolve(name + ".java"), """
                /** Example API for the %s library. */
                public final class %s {
                    private %s() { }

                    public static String hello() {
                        return "Hello from %s!";
                    }
                }
                """.formatted(name, name, name, name));
    }

    private static void writeWeb(Path root, String name) throws IOException {
        Path source = root.resolve("src");
        Files.createDirectories(source.resolve("templates"));
        Files.createDirectories(source.resolve("public").resolve("static"));
        writeNew(source.resolve("Main.java"), """
                import com.sun.net.httpserver.Headers;
                import com.sun.net.httpserver.HttpExchange;
                import com.sun.net.httpserver.HttpServer;
                import gg.jte.ContentType;
                import gg.jte.TemplateEngine;
                import gg.jte.output.StringOutput;
                import gg.jte.resolve.ResourceCodeResolver;
                import java.io.IOException;
                import java.io.InputStream;
                import java.net.InetAddress;
                import java.net.InetSocketAddress;
                import java.nio.charset.StandardCharsets;
                import java.util.Map;
                import java.util.concurrent.ArrayBlockingQueue;
                import java.util.concurrent.ThreadPoolExecutor;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.atomic.AtomicInteger;

                public final class Main {
                    private static final AtomicInteger COUNTER = new AtomicInteger();
                    private static final ThreadLocal<Boolean> REJECTED_REQUEST = new ThreadLocal<>();
                    private static final String WEBSITE_TITLE = System.getProperty("jnew.web.title", "%s");
                    private static final TemplateEngine TEMPLATES = TemplateEngine.create(
                            new ResourceCodeResolver("templates"), ContentType.Html);

                    private Main() { }

                    public static void main(String[] args) throws IOException {
                        if (args.length > 1) throw new IllegalArgumentException("Usage: java Main [port]");
                        String configuredPort = args.length == 1 ? args[0] : System.getenv("PORT");
                        int port = configuredPort == null || configuredPort.isBlank() ? 0 : parsePort(configuredPort);
                        HttpServer server = HttpServer.create(
                                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 128);
                        ThreadPoolExecutor executor = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS,
                                new ArrayBlockingQueue<>(64), task -> {
                                    Thread worker = new Thread(task, "jnew-web-request");
                                    worker.setDaemon(true);
                                    return worker;
                                }, (task, pool) -> {
                                    if (pool.isShutdown()) return;
                                    REJECTED_REQUEST.set(Boolean.TRUE);
                                    try {
                                        task.run();
                                    } finally {
                                        REJECTED_REQUEST.remove();
                                    }
                                });
                        server.setExecutor(executor);
                        server.createContext("/", Main::handle);
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            server.stop(0);
                            executor.shutdown();
                            try {
                                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                                    executor.shutdownNow();
                                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                                        System.err.println("Web request workers did not stop after forced shutdown.");
                                    }
                                }
                            } catch (InterruptedException e) {
                                executor.shutdownNow();
                                Thread.currentThread().interrupt();
                            }
                        }, "jnew-web-shutdown"));
                        server.start();
                        System.out.println("Web server listening at http://127.0.0.1:"
                                + server.getAddress().getPort() + "/");
                    }

                    private static int parsePort(String value) {
                        final int port;
                        try {
                            port = Integer.parseInt(value);
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("Port must be an integer from 0 to 65535.", e);
                        }
                        if (port < 0 || port > 65_535) {
                            throw new IllegalArgumentException("Port must be an integer from 0 to 65535.");
                        }
                        return port;
                    }

                    private static void handle(HttpExchange exchange) throws IOException {
                        try {
                            if (Boolean.TRUE.equals(REJECTED_REQUEST.get())) {
                                exchange.getResponseHeaders().set("Retry-After", "1");
                                send(exchange, 503, "text/plain; charset=utf-8", "Server overloaded");
                                return;
                            }
                            delayForRegressionChecks();
                            String path = exchange.getRequestURI().getRawPath();
                            switch (path) {
                                case "/" -> {
                                    if (!requireGet(exchange)) return;
                                    StringOutput output = new StringOutput();
                                    TEMPLATES.render("index.kte", Map.of(
                                            "count", COUNTER.get(), "websiteTitle", WEBSITE_TITLE), output);
                                    send(exchange, 200, "text/html; charset=utf-8", output.toString());
                                }
                                case "/api/counter/increment" -> {
                                    if (!requireGet(exchange)) return;
                                    int count = COUNTER.updateAndGet(value -> value == Integer.MAX_VALUE ? value : value + 1);
                                    send(exchange, 200, "application/json; charset=utf-8", "{\\\"count\\\":" + count + "}");
                                }
                                case "/static/style.css" -> sendStatic(exchange, "GET", "/public/static/style.css", "text/css; charset=utf-8");
                                case "/static/app.js" -> sendStatic(exchange, "GET", "/public/static/app.js", "text/javascript; charset=utf-8");
                                default -> send(exchange, 404, "text/plain; charset=utf-8", "Not Found");
                            }
                        } catch (RuntimeException e) {
                            e.printStackTrace(System.err);
                            send(exchange, 500, "text/plain; charset=utf-8", "Internal Server Error");
                        } finally {
                            exchange.close();
                        }
                    }

                    private static void delayForRegressionChecks() throws IOException {
                        String value = System.getProperty("jnew.web.test.requestDelayMillis");
                        if (value == null) return;
                        final long delay;
                        try {
                            delay = Long.parseLong(value);
                        } catch (NumberFormatException e) {
                            throw new IOException("Invalid regression request delay.", e);
                        }
                        if (delay < 0 || delay > 5_000) throw new IOException("Regression request delay is out of range.");
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Request handling was interrupted.", e);
                        }
                    }

                    private static boolean requireGet(HttpExchange exchange) throws IOException {
                        if (exchange.getRequestMethod().equals("GET")) return true;
                        exchange.getResponseHeaders().set("Allow", "GET");
                        send(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
                        return false;
                    }

                    private static void sendStatic(HttpExchange exchange, String method, String resource,
                                                   String contentType) throws IOException {
                        if (!exchange.getRequestMethod().equals(method)) {
                            exchange.getResponseHeaders().set("Allow", method);
                            send(exchange, 405, "text/plain; charset=utf-8", "Method Not Allowed");
                            return;
                        }
                        try (InputStream input = Main.class.getResourceAsStream(resource)) {
                            if (input == null) {
                                send(exchange, 404, "text/plain; charset=utf-8", "Not Found");
                                return;
                            }
                            byte[] body = input.readAllBytes();
                            send(exchange, 200, contentType, body);
                        }
                    }

                    private static void send(HttpExchange exchange, int status, String contentType,
                                             String body) throws IOException {
                        send(exchange, status, contentType, body.getBytes(StandardCharsets.UTF_8));
                    }

                    private static void send(HttpExchange exchange, int status, String contentType,
                                             byte[] body) throws IOException {
                        Headers headers = exchange.getResponseHeaders();
                        headers.set("Content-Type", contentType);
                        headers.set("X-Content-Type-Options", "nosniff");
                        headers.set("Cache-Control", "no-store");
                        exchange.sendResponseHeaders(status, body.length);
                        exchange.getResponseBody().write(body);
                    }
                }
                """.formatted(name));
        writeNew(source.resolve("templates").resolve("index.kte"), """
                @param count: Int
                @param websiteTitle: String
                <!doctype html>
                <html lang="en">
                <head>
                    <meta charset="utf-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <meta name="theme-color" content="#f6f7fb">
                    <title>${websiteTitle} | Counter</title>
                    <link rel="stylesheet" href="/static/style.css">
                    <script src="/static/app.js" defer></script>
                </head>
                <body>
                    <main class="card">
                        <p class="eyebrow">A tiny JTE website</p>
                        <h1>Make it count.</h1>
                        <p class="intro">A button, a little JavaScript, and a counter kept safely on the server.</p>
                        <div class="counter" aria-live="polite">
                            <span id="count">${count}</span>
                            <span class="counter-label">clicks</span>
                        </div>
                        <button id="increment" type="button">Increment counter</button>
                        <p id="status" class="status" role="status" aria-live="polite"></p>
                        <p class="footnote">Your counter is stored by this running server.</p>
                    </main>
                </body>
                </html>
                """);
        writeNew(source.resolve("public").resolve("static").resolve("style.css"), """
                :root {
                    color-scheme: light;
                    font-family: Inter, ui-sans-serif, system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
                    color: #172033;
                    background: #f4f6fb;
                    font-synthesis: none;
                    text-rendering: optimizeLegibility;
                }

                * { box-sizing: border-box; }
                body { min-height: 100vh; margin: 0; display: grid; place-items: center; padding: 1.5rem; }
                .card { width: min(100%, 34rem); padding: clamp(2rem, 7vw, 4rem); border: 1px solid #e4e8f1; border-radius: 1.5rem; background: #fff; box-shadow: 0 1.5rem 5rem #25345a14; text-align: center; }
                .eyebrow { margin: 0 0 1rem; color: #5968d8; font-size: .78rem; font-weight: 750; letter-spacing: .12em; text-transform: uppercase; }
                h1 { margin: 0; font-size: clamp(2.4rem, 8vw, 4rem); letter-spacing: -.055em; }
                .intro { max-width: 25rem; margin: 1rem auto 2rem; color: #627087; line-height: 1.65; }
                .counter { display: flex; align-items: baseline; justify-content: center; gap: .65rem; margin: 1rem 0 1.5rem; }
                #count { color: #3948bd; font-size: clamp(4rem, 16vw, 6.5rem); font-variant-numeric: tabular-nums; font-weight: 800; letter-spacing: -.06em; }
                .counter-label { color: #7b879a; font-size: 1rem; }
                button { min-height: 3.25rem; padding: .8rem 1.4rem; border: 0; border-radius: .8rem; background: #4655d1; color: white; cursor: pointer; font: inherit; font-weight: 700; transition: background .15s, transform .15s; }
                button:hover { background: #3442b7; transform: translateY(-1px); }
                button:focus-visible { outline: 3px solid #aeb5ff; outline-offset: 3px; }
                button:disabled { cursor: wait; opacity: .7; }
                .status { min-height: 1.5rem; margin: 1rem 0 0; color: #a23838; font-size: .9rem; }
                .footnote { margin: 1rem 0 0; color: #8a95a7; font-size: .85rem; }
                @media (max-width: 30rem) { .card { border-radius: 1rem; } }
                """);
        writeNew(source.resolve("public").resolve("static").resolve("app.js"), """
                const button = document.querySelector("#increment");
                const counter = document.querySelector("#count");
                const status = document.querySelector("#status");

                button.addEventListener("click", async () => {
                    button.disabled = true;
                    status.textContent = "";
                    try {
                        const response = await fetch("/api/counter/increment", {
                            method: "GET",
                            headers: { Accept: "application/json" },
                            cache: "no-store"
                        });
                        if (!response.ok) throw new Error("The server could not update the counter.");
                        const result = await response.json();
                        counter.textContent = String(result.count);
                    } catch (error) {
                        status.textContent = error.message || "The counter could not be updated.";
                    } finally {
                        button.disabled = false;
                    }
                });
                """);
        writeNew(root.resolve("jnew.json"), """
                {
                  "name": "%s",
                  "mainClass": "Main",
                  "dependencies": {
                    "gg.jte:jte": "3.2.5",
                    "gg.jte:jte-kotlin": "3.2.5"
                  }
                }
                """.formatted(name));
    }

    private static void writeNew(Path file, String contents) throws IOException {
        Files.writeString(file, contents, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static void deleteTreeNoFollow(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String readme(String name, String template) {
        String description = switch (template) {
            case "console" -> "Run the application with `jnew run`. It prints `Hello, World!`.";
            case "library" -> "This library has no application entry point. Add it to another Java project's classpath, then call `" + name + ".hello()`.";
            case "web" -> "Run `jnew restore` once to download JTE 3.2.5 and its Kotlin-template compiler, then run `jnew run`. The server binds to `127.0.0.1` on an available port and prints its URL.";
            default -> throw new IllegalStateException("Validated template was not handled.");
        };
        String buildInstructions = template.equals("web")
                ? "Run `jnew restore` to download the declared JTE dependencies, then run `jnew build`."
                : "From this directory, run `jnew build` (or compile with `javac -d build src/*.java`).";
        return """
                # %s

                A Java %s project created with jnew.

                ## Build

                %s

                ## Run or use

                %s
                """.formatted(name, template, buildInstructions, description);
    }
}
