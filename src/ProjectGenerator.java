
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
        System.out.println("  web      - Loopback Vaadin website with an interactive counter");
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
            if (template.equals("web")) {
                System.out.println("Next: change into '" + CommandParser.safeDisplay(name)
                        + "' and run 'jnew restore' before building or running.");
            }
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
        Path frontend = root.resolve("frontend");
        Files.createDirectories(frontend);
        writeNew(frontend.resolve("index.html"), """
                <!DOCTYPE html>
                <!--
                This file is auto-generated by Vaadin.
                -->

                <html>
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
                  <link rel="icon" href="data:,">
                  <style>
                    html, body, #outlet {
                      height: 100%;
                      width: 100%;
                      margin: 0;
                    }
                  </style>
                  <script type="module" crossorigin src="./VAADIN/build/indexhtml-Ccm0D51n.js"></script>
                  <link rel="modulepreload" crossorigin href="./VAADIN/build/commonjsHelpers-CUmg6egw.js">
                </head>
                <body>
                  <div id="outlet"></div>
                </body>
                </html>
                """);
        writeNew(source.resolve("Main.java"), """
                import com.vaadin.flow.di.LookupInitializer;
                import com.vaadin.flow.server.startup.LookupServletContainerInitializer;
                import com.vaadin.flow.server.startup.RouteRegistryInitializer;
                import com.vaadin.flow.server.startup.ServletContextListeners;
                import com.vaadin.flow.server.VaadinServlet;
                import java.net.BindException;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.util.Set;
                import org.apache.catalina.Context;
                import org.apache.catalina.LifecycleException;
                import org.apache.catalina.WebResourceRoot;
                import org.apache.catalina.connector.Connector;
                import org.apache.catalina.startup.Tomcat;
                import org.apache.catalina.webresources.StandardRoot;
                import org.apache.tomcat.websocket.server.WsSci;

                public final class Main {
                    private Main() { }

                    public static void main(String[] args) throws Exception {
                        if (args.length > 1) {
                            System.err.println("Usage: java Main [port]");
                            System.exit(2);
                            return;
                        }
                        String configuredPort = args.length == 1 ? args[0] : System.getenv("PORT");
                        final int port;
                        try {
                            port = configuredPort == null || configuredPort.isBlank() ? 0 : parsePort(configuredPort);
                        } catch (IllegalArgumentException e) {
                            System.err.println(e.getMessage());
                            System.exit(2);
                            return;
                        }
                        System.setProperty("vaadin.project.basedir", System.getProperty("user.dir"));

                        Path baseDirectory = Files.createTempDirectory("jnew-vaadin-");
                        Tomcat tomcat = new Tomcat();
                        tomcat.setBaseDir(baseDirectory.toString());
                        tomcat.setPort(port);
                        Connector connector = tomcat.getConnector();
                        connector.setPort(port);
                        connector.setThrowOnFailure(true);
                        connector.setProperty("address", "127.0.0.1");

                        Context context = tomcat.addContext("", baseDirectory.toString());
                        context.setParentClassLoader(Main.class.getClassLoader());
                        context.setIgnoreAnnotations(true);
                        context.addMimeMapping("js", "text/javascript");
                        tomcat.addServlet(context, "vaadin", new VaadinServlet());
                        context.addServletMappingDecoded("/*", "vaadin");
                        WebResourceRoot resources = new StandardRoot(context);
                        context.setResources(resources);
                        for (String entry : System.getProperty("java.class.path").split(
                                java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                            Path jar = Path.of(entry).toAbsolutePath().normalize();
                            if (jar.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar") && Files.isRegularFile(jar)) {
                                try (java.util.jar.JarFile archive = new java.util.jar.JarFile(jar.toFile())) {
                                    if (archive.stream().anyMatch(resource -> resource.getName().startsWith("META-INF/resources/"))) {
                                        resources.createWebResourceSet(WebResourceRoot.ResourceSetType.RESOURCE_JAR,
                                                "/", jar.toUri().toURL(), "/META-INF/resources");
                                    }
                                }
                            }
                        }
                        context.addServletContainerInitializer(new LookupServletContainerInitializer(),
                                Set.of(LookupInitializer.class));
                        context.addServletContainerInitializer(new RouteRegistryInitializer(), Set.of(CounterView.class));
                        context.addServletContainerInitializer(new WsSci(), null);
                        context.addApplicationListener(ServletContextListeners.class.getName());

                        try {
                            tomcat.start();
                        } catch (LifecycleException e) {
                            reportStartupFailure(port, e);
                            try {
                                tomcat.destroy();
                                Files.deleteIfExists(baseDirectory);
                            } catch (LifecycleException cleanupError) {
                                System.err.println("Tomcat cleanup after startup failure also failed: " + cleanupError.getMessage());
                            } catch (java.io.IOException cleanupError) {
                                System.err.println("Tomcat temporary directory cleanup also failed: " + cleanupError.getMessage());
                            }
                            System.exit(1);
                            return;
                        }

                        if (!connector.getState().isAvailable() || connector.getLocalPort() < 0) {
                            System.err.println("Could not bind Vaadin to 127.0.0.1:" + port
                                    + ". Choose another port with the PORT environment variable or the first argument.");
                            try {
                                tomcat.stop();
                                tomcat.destroy();
                                Files.deleteIfExists(baseDirectory);
                            } catch (Exception cleanupError) {
                                System.err.println("Tomcat cleanup after bind failure also failed: " + cleanupError.getMessage());
                            }
                            System.exit(1);
                            return;
                        }

                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            try {
                                tomcat.stop();
                                tomcat.destroy();
                                Files.deleteIfExists(baseDirectory);
                            } catch (Exception e) {
                                System.err.println("Vaadin server shutdown failed: " + e.getMessage());
                            }
                        }, "jnew-vaadin-shutdown"));
                        System.out.println("Vaadin server listening at http://127.0.0.1:"
                                + connector.getLocalPort() + "/");
                        tomcat.getServer().await();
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

                    private static void reportStartupFailure(int port, LifecycleException error) {
                        Throwable cause = error;
                        while (cause.getCause() != null) cause = cause.getCause();
                        if (cause instanceof BindException) {
                            System.err.println("Could not bind Vaadin to 127.0.0.1:" + port
                                    + ". Choose another port with the PORT environment variable or the first argument.");
                        } else {
                            System.err.println("Vaadin/Tomcat startup failed: "
                                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
                        }
                    }
                }
                """);
        writeNew(source.resolve("CounterView.java"), """
                import com.vaadin.flow.component.button.Button;
                import com.vaadin.flow.component.html.H1;
                import com.vaadin.flow.component.html.Span;
                import com.vaadin.flow.component.orderedlayout.VerticalLayout;
                import com.vaadin.flow.router.Route;
                import java.util.concurrent.atomic.AtomicInteger;

                @Route("")
                public final class CounterView extends VerticalLayout {
                    private static final AtomicInteger COUNTER = new AtomicInteger();
                    private final Span count = new Span(Integer.toString(COUNTER.get()));

                    public CounterView() {
                        setAlignItems(Alignment.CENTER);
                        setMaxWidth("32rem");
                        setPadding(true);
                        add(new H1("Welcome to Vaadin"));
                        add(new Span("A tiny server-side counter"));
                        add(count);
                        add(new Button("Increment", event -> {
                            int next = COUNTER.updateAndGet(value -> value == Integer.MAX_VALUE ? value : value + 1);
                            count.setText(Integer.toString(next));
                        }));
                    }
                }
                """);
        writeNew(root.resolve("jnew.json"), """
                {
                  "name": "%s",
                  "mainClass": "Main",
                  "dependencies": {
                    "com.vaadin:vaadin-core-internal": "24.10.15",
                    "com.vaadin:vaadin-dev-bundle": "24.10.15",
                    "com.vaadin:flow-push": "24.10.19",
                    "org.apache.tomcat.embed:tomcat-embed-core": "10.1.63",
                    "org.apache.tomcat.embed:tomcat-embed-websocket": "10.1.63",
                    "org.slf4j:slf4j-api": "2.0.19"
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
            case "web" -> "Run `jnew restore` once to download the pinned Vaadin Flow and Tomcat dependencies, then run `jnew run`. The server binds to `127.0.0.1` on an available port and prints its URL. The built-in components use Vaadin's precompiled frontend bundle; Node.js, npm, and Bun are not required.";
            default -> throw new IllegalStateException("Validated template was not handled.");
        };
        String buildInstructions = template.equals("web")
                ? "Run `jnew restore` to download the declared Vaadin/Tomcat dependencies, then run `jnew build`."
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
