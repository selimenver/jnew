import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Generation and end-to-end HTTP checks for the built-in web template. */
public final class WebTemplateRegressionChecks {
    private static final URI MAVEN_CENTRAL = URI.create("https://repo.maven.apache.org/maven2/");
    private static final AtomicInteger assertions = new AtomicInteger();

    private WebTemplateRegressionChecks() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("This regression check does not accept arguments.");
        Path buildDirectory = Path.of("build").toAbsolutePath().normalize();
        Files.createDirectories(buildDirectory);
        Path workspace = Files.createTempDirectory(buildDirectory, "web-template-regressions-");
        try {
            checkDiscovery(workspace);
            checkManagedResources(workspace);
            checkExistingTemplates(workspace);
            checkCompilerDiagnostics(workspace);
            Path webProject = generate(workspace, "MyWebsite", false);
            Path gitProject = generate(workspace, "GitWebsite", true);
            checkGeneratedProject(webProject);
            checkGitProject(gitProject);

            Path cache = workspace.resolve("cache");
            DependencyManager.configureForTests(cache, MAVEN_CENTRAL);
            checkRestoreAndBuild(webProject);
            checkHttpWebsite(webProject);
            checkJnewRun(webProject);
        } finally {
            DependencyManager.configureForTests(null, null);
            deleteTree(workspace);
        }
        System.out.println("Web template regression checks passed (" + assertions.get() + " assertions).");
    }

    private static void checkDiscovery(Path workspace) throws Exception {
        Captured list = runMain(workspace, "list");
        require(list.exitCode() == 0 && list.output().contains("web      - Loopback Vaadin website"),
                "The web template was not included in template discovery.");
        Captured help = runMain(workspace, "new", "--help");
        require(help.exitCode() == 0 && help.output().contains("new <console|library|web>"),
                "The web template was not included in new-command help.");
        Captured invalid = runMain(workspace, "new", "unknown", "-n", "InvalidTemplate");
        require(invalid.exitCode() != 0 && invalid.output().contains("console, library, web"),
                "Template validation did not list web as an available template.");
    }

    private static void checkExistingTemplates(Path workspace) throws Exception {
        Path console = generate(workspace, "ConsoleStillWorks", false, "console");
        require(Files.exists(console.resolve(Path.of("src", "Main.java"))), "Console template generation changed unexpectedly.");
        require(ProjectBuilder.build(console) == 0, "The existing console template no longer builds.");
        require(ProjectRunner.run(console, "Main") == 0, "The existing console template no longer runs.");

        Path library = generate(workspace, "LibraryStillWorks", false, "library");
        require(Files.exists(library.resolve(Path.of("src", "LibraryStillWorks.java"))), "Library template generation changed unexpectedly.");
        require(ProjectBuilder.build(library) == 0, "The existing library template no longer builds.");
    }

    private static void checkCompilerDiagnostics(Path workspace) throws Exception {
        Path missingDependencyProject = workspace.resolve("missing-jte-diagnostic");
        Files.createDirectories(missingDependencyProject.resolve("src"));
        Files.writeString(missingDependencyProject.resolve("jnew.json"), "{\"name\":\"MissingJte\"}\n");
        Files.writeString(missingDependencyProject.resolve(Path.of("src", "Main.java")), """
                import gg.jte.ContentType;
                import gg.jte.TemplateEngine;
                import gg.jte.output.StringOutput;
                import gg.jte.resolve.ResourceCodeResolver;

                public class Main {
                    private TemplateEngine engine;
                    private ContentType contentType;
                    private StringOutput output;
                    private ResourceCodeResolver resolver;
                    private UnknownApplicationType unrelated;
                }
                """);
        BuildCapture missingDependency = captureBuild(missingDependencyProject);
        require(missingDependency.exitCode() != 0
                        && missingDependency.output().contains("Missing dependencies:")
                        && missingDependency.output().contains("gg.jte (JTE)")
                        && missingDependency.output().contains("Main.java:")
                        && missingDependency.output().contains("Run 'jnew restore'"),
                "A missing JTE classpath was not summarized with an actionable restore instruction: "
                        + missingDependency.output());
        require(!missingDependency.output().contains("package gg.jte")
                        && missingDependency.output().indexOf("Missing dependencies:")
                        == missingDependency.output().lastIndexOf("Missing dependencies:")
                        && missingDependency.output().contains("Other compiler diagnostics:")
                        && missingDependency.output().contains("UnknownApplicationType"),
                "JTE diagnostics were not grouped or the unrelated compiler error was hidden: "
                        + missingDependency.output());

        Path syntaxProject = workspace.resolve("syntax-error-diagnostic");
        Files.createDirectories(syntaxProject.resolve("src"));
        Files.writeString(syntaxProject.resolve(Path.of("src", "Main.java")),
                "public class Main { void invalid() { int value = ; } }\n");
        BuildCapture syntaxError = captureBuild(syntaxProject);
        require(syntaxError.exitCode() != 0 && syntaxError.output().contains("Main.java:")
                        && syntaxError.output().contains("error:")
                        && syntaxError.output().contains("Compilation failed")
                        && !syntaxError.output().contains("Missing dependencies:"),
                "An ordinary Java syntax error was hidden or mislabeled as a missing dependency: "
                        + syntaxError.output());
    }

    private static BuildCapture captureBuild(Path project) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        int exitCode;
        try (PrintStream output = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setOut(output);
            System.setErr(output);
            exitCode = ProjectBuilder.build(project);
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return new BuildCapture(exitCode, captured.toString(StandardCharsets.UTF_8));
    }

    private static void checkManagedResources(Path workspace) throws Exception {
        Path project = workspace.resolve("managed-resource-project");
        Path source = project.resolve("src");
        Path template = source.resolve(Path.of("templates", "index.kte"));
        Path removedAsset = source.resolve(Path.of("public", "static", "removed.css"));
        Path updatedAsset = source.resolve(Path.of("public", "static", "updated.css"));
        Path replacedThenRemovedAsset = source.resolve(Path.of("public", "static", "replaced.css"));
        Path renamedAsset = source.resolve(Path.of("public", "static", "old-name.css"));
        Path renamedAssetTarget = source.resolve(Path.of("public", "static", "new-name.css"));
        Files.createDirectories(template.getParent());
        Files.createDirectories(removedAsset.getParent());
        Files.writeString(source.resolve("Main.java"), "public final class Main { public static void main(String[] args) { } }\n");
        Files.writeString(template, "template-before\n");
        Files.writeString(removedAsset, "removed-before\n");
        Files.writeString(updatedAsset, "old-source-content\n");
        Files.writeString(replacedThenRemovedAsset, "generated-before\n");
        Files.writeString(renamedAsset, "renamed-source-content\n");
        require(ProjectBuilder.build(project) == 0, "The resource-tracking fixture did not build initially.");

        Path build = project.resolve("build");
        Path builtTemplate = build.resolve(Path.of("templates", "index.kte"));
        Path builtRemovedAsset = build.resolve(Path.of("public", "static", "removed.css"));
        Path builtUpdatedAsset = build.resolve(Path.of("public", "static", "updated.css"));
        Path builtReplacedThenRemovedAsset = build.resolve(Path.of("public", "static", "replaced.css"));
        Path builtRenamedAsset = build.resolve(Path.of("public", "static", "old-name.css"));
        Path builtRenamedAssetTarget = build.resolve(Path.of("public", "static", "new-name.css"));
        Path userFile = build.resolve("user-created.txt");
        require(Files.isRegularFile(builtTemplate) && Files.isRegularFile(builtRemovedAsset)
                        && Files.isRegularFile(builtUpdatedAsset) && Files.isRegularFile(builtReplacedThenRemovedAsset)
                        && Files.isRegularFile(builtRenamedAsset),
                "The initial build did not stage its template and static assets.");
        Files.writeString(userFile, "preserve this user file\n");
        Files.writeString(builtUpdatedAsset, "user replacement of generated resource\n");
        Files.writeString(builtReplacedThenRemovedAsset, "user replacement\n");

        Files.delete(template);
        Files.delete(removedAsset);
        Files.delete(replacedThenRemovedAsset);
        Files.move(renamedAsset, renamedAssetTarget);
        Files.writeString(updatedAsset, "updated-source-content\n");
        require(ProjectBuilder.build(project) == 0, "The resource-tracking fixture did not rebuild after source changes.");
        require(!Files.exists(builtTemplate) && !Files.exists(builtRemovedAsset),
                "Deleted source-managed template or asset survived the rebuild.");
        require(!Files.exists(builtRenamedAsset) && Files.readString(builtRenamedAssetTarget).equals("renamed-source-content\n"),
                "A renamed source resource remained at its old path or was missing at its new path.");
        require(Files.readString(userFile).equals("preserve this user file\n"),
                "Unrelated user-created build files were not preserved.");
        require(Files.readString(builtUpdatedAsset).equals("updated-source-content\n"),
                "A changed source resource was not refreshed in build output.");
        require(Files.readString(builtReplacedThenRemovedAsset).equals("user replacement\n"),
                "A user-replaced managed output was not preserved after its source was removed.");

        BasicFileAttributes specialAttributes = new BasicFileAttributes() {
            @Override public java.nio.file.attribute.FileTime lastModifiedTime() { return java.nio.file.attribute.FileTime.fromMillis(0); }
            @Override public java.nio.file.attribute.FileTime lastAccessTime() { return java.nio.file.attribute.FileTime.fromMillis(0); }
            @Override public java.nio.file.attribute.FileTime creationTime() { return java.nio.file.attribute.FileTime.fromMillis(0); }
            @Override public boolean isRegularFile() { return false; }
            @Override public boolean isDirectory() { return false; }
            @Override public boolean isSymbolicLink() { return false; }
            @Override public boolean isOther() { return true; }
            @Override public long size() { return 0; }
            @Override public Object fileKey() { return null; }
        };
        boolean specialRejected = false;
        try {
            ProjectFileSafety.rejectSpecial(source.resolve("special-fixture"), specialAttributes);
        } catch (IOException expected) {
            specialRejected = true;
        }
        require(specialRejected, "The shared file-safety check stopped rejecting special files.");

        Path link = source.resolve("resource-link");
        try {
            Files.createSymbolicLink(link, userFile.toAbsolutePath());
            try {
                require(ProjectBuilder.build(project) != 0, "A source symlink was accepted during build.");
            } finally {
                Files.deleteIfExists(link);
            }
        } catch (UnsupportedOperationException | SecurityException | IOException unavailable) {
            Files.deleteIfExists(link);
            System.out.println("SKIP: source symlink build regression (symbolic-link creation unavailable: "
                    + unavailable.getMessage() + ").");
        }
    }

    private static Path generate(Path workspace, String name, boolean git) throws Exception {
        return generate(workspace, name, git, "web");
    }

    private static Path generate(Path workspace, String name, boolean git, String template) throws Exception {
        List<String> arguments = new ArrayList<>(List.of("new", template, "-n", name));
        if (git) arguments.add("--git");
        Captured result = runMain(workspace, arguments.toArray(String[]::new));
        require(result.exitCode() == 0 && result.output().contains("Created " + template + " project"),
                "jnew new " + template + " failed: " + result.output());
        if (template.equals("web")) {
            require(result.output().contains("run 'jnew restore' before building or running"),
                    "Web project creation did not explain that Vaadin dependencies must be restored.");
        }
        Path project = workspace.resolve(name);
        require(Files.isDirectory(project), "Template generation did not publish the requested project directory.");
        return project;
    }

    private static void checkGeneratedProject(Path project) throws IOException {
        for (Path relative : List.of(Path.of("jnew.json"), Path.of("src", "Main.java"),
                Path.of("src", "CounterView.java"), Path.of("frontend", "index.html"),
                Path.of(".gitignore"), Path.of("README.md"))) {
            require(Files.isRegularFile(project.resolve(relative)), "Generated web project is missing " + relative + ".");
        }
        require(!Files.exists(project.resolve(Path.of("src", "templates", "index.kte")))
                        && !Files.exists(project.resolve(Path.of("src", "public", "static")))
                        && !Files.exists(project.resolve(Path.of("src", "Main.java")).getParent().resolve("index.kte")),
                "Generated Vaadin project retained JTE templates or static assets.");
        Map<String, Object> config = ProjectConfiguration.read(project.resolve("jnew.json"));
        require("Main".equals(config.get("mainClass")), "Generated web configuration has the wrong mainClass.");
        require("MyWebsite".equals(config.get("name")), "Generated web configuration has the wrong project name.");
        Object value = config.get("dependencies");
        require(value instanceof Map<?, ?>, "Generated web configuration does not declare dependencies.");
        Map<?, ?> dependencies = (Map<?, ?>) value;
        require("24.10.15".equals(dependencies.get("com.vaadin:vaadin-core-internal"))
                        && "24.10.15".equals(dependencies.get("com.vaadin:vaadin-dev-bundle"))
                        && "24.10.19".equals(dependencies.get("com.vaadin:flow-push"))
                        && "10.1.63".equals(dependencies.get("org.apache.tomcat.embed:tomcat-embed-core"))
                        && "10.1.63".equals(dependencies.get("org.apache.tomcat.embed:tomcat-embed-websocket"))
                        && "2.0.19".equals(dependencies.get("org.slf4j:slf4j-api")) && dependencies.size() == 6,
                "Generated web configuration did not declare the verified Vaadin, push, frontend-bundle, Tomcat, and SLF4J versions.");
        require(!Files.exists(project.resolve("jnew.lock")),
                "Template generation unexpectedly created a lockfile before dependency restoration.");
        String mainSource = Files.readString(project.resolve(Path.of("src", "Main.java")));
        String viewSource = Files.readString(project.resolve(Path.of("src", "CounterView.java")));
        require(mainSource.contains("LookupServletContainerInitializer") && mainSource.contains("Tomcat")
                        && mainSource.contains("127.0.0.1") && !mainSource.contains("HttpServer")
                        && !mainSource.contains("gg.jte"),
                "Generated Main.java did not configure direct loopback Tomcat or retained raw HTTP/JTE code.");
        require(viewSource.contains("@Route(\"\")") && viewSource.contains("new Button")
                        && viewSource.contains("event ->") && viewSource.contains("AtomicInteger"),
                "Generated Vaadin view did not define a routed server-side counter button.");
        String index = Files.readString(project.resolve(Path.of("frontend", "index.html")));
        require(index.contains("id=\"outlet\"") && index.contains("indexhtml-Ccm0D51n.js")
                        && index.contains("commonjsHelpers-CUmg6egw.js") && !index.contains("node_modules"),
                "Generated frontend shell does not match the pinned, precompiled Vaadin bundle.");
        String readme = Files.readString(project.resolve("README.md"));
        require(readme.contains("jnew restore") && readme.contains("127.0.0.1")
                        && readme.contains("Node.js, npm, and Bun are not required"),
                "Generated web README omitted restore, loopback, or Node-free frontend instructions.");
    }

    private static void checkGitProject(Path project) throws Exception {
        if (!gitAvailable()) {
            System.out.println("SKIP: Git initialization checks (Git is unavailable).");
            return;
        }
        require(Files.isDirectory(project.resolve(".git")), "new web --git did not initialize a Git repository.");
        require(Files.isRegularFile(project.resolve(".gitignore")), "new web --git omitted .gitignore.");
        Captured status = runCommand(project, List.of("git", "status", "--porcelain"), project.resolve("git-status.log"), 10);
        require(status.exitCode() == 0, "Could not inspect the generated Git repository.");
        require(status.output().contains("?? README.md") && !status.output().contains("A  "),
                "Git initialization staged or committed generated files.");
        Captured log = runCommand(project, List.of("git", "log", "-1", "--oneline"), project.resolve("git-log.log"), 10);
        require(log.exitCode() != 0, "new web --git unexpectedly created a commit.");
    }

    private static void checkRestoreAndBuild(Path project) throws IOException {
        int restoreResult = CommandParser.execute(new String[]{"restore"}, project);
        require(restoreResult == 0, "Generated web project dependencies did not restore from Maven Central.");
        Map<String, Object> lock = ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock");
        require(lock.get("artifacts") instanceof Map<?, ?>, "Dependency restore did not publish an artifact lock.");
        Map<?, ?> artifacts = (Map<?, ?>) lock.get("artifacts");
        require(artifacts.containsKey("com.vaadin:vaadin-core-internal:24.10.15")
                        && artifacts.containsKey("com.vaadin:vaadin-dev-bundle:24.10.15")
                        && artifacts.containsKey("com.vaadin:flow-push:24.10.19")
                        && artifacts.containsKey("org.apache.tomcat.embed:tomcat-embed-core:10.1.63")
                        && artifacts.containsKey("org.apache.tomcat.embed:tomcat-embed-websocket:10.1.63")
                        && artifacts.containsKey("org.slf4j:slf4j-api:2.0.19")
                        && !artifacts.containsKey("org.slf4j:slf4j-api:1.7.35"),
                "Vaadin restore did not lock the component library, precompiled frontend, Tomcat, and pinned SLF4J graph.");

        require(CommandParser.execute(new String[]{"build"}, project) == 0,
                "jnew build did not compile the generated web project after dependency restoration.");
        require(Files.isRegularFile(project.resolve(Path.of("build", "Main.class")))
                        && Files.isRegularFile(project.resolve(Path.of("build", "CounterView.class"))),
                "Build did not compile the Vaadin bootstrap and @Route view.");
        require(Files.isRegularFile(project.resolve(Path.of("frontend", "index.html")))
                        && !Files.exists(project.resolve(Path.of("build", "templates", "index.kte"))),
                "Build removed the bundled Vaadin index shell or staged stale JTE resources.");
        Dependency devBundle = new Dependency("com.vaadin", "vaadin-dev-bundle", "24.10.15");
        Path devBundleJar = project.getParent().resolve("cache").resolve("artifacts")
                .resolve(devBundle.cacheRelativePath("jar"));
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(devBundleJar.toFile())) {
            java.util.jar.JarEntry bundledIndex = jar.getJarEntry("vaadin-dev-bundle/webapp/index.html");
            require(bundledIndex != null, "The locked Vaadin bundle did not provide its canonical index shell.");
            try (java.io.InputStream input = jar.getInputStream(bundledIndex)) {
                String bundledIndexText = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                String generatedIndexText = Files.readString(project.resolve(Path.of("frontend", "index.html")));
                require(generatedIndexText.contains("id=\"outlet\"")
                                && generatedIndexText.contains("indexhtml-Ccm0D51n.js")
                                && generatedIndexText.contains("commonjsHelpers-CUmg6egw.js")
                                && bundledIndexText.contains("indexhtml-Ccm0D51n.js")
                                && bundledIndexText.contains("commonjsHelpers-CUmg6egw.js"),
                        "Generated Vaadin index shell does not reference the matching checksum-verified bundle assets.");
            }
        }
    }

    private static void checkHttpWebsite(Path project) throws Exception {
        DependencyManager.StagedClassPath dependencies = DependencyManager.classPathForBuild(project);
        Process server = null;
        Path output = project.resolve("web-server.log");
        Path emptyPath = Files.createDirectories(project.resolve("test-path-without-frontend-tools"));
        Throwable failure = null;
        try {
            dependencies.verify();
            List<String> command = List.of(ProjectBuilder.javaTool("java"), "-cp",
                    DependencyManager.classPathString(project.resolve("build"), dependencies.paths()), "Main");
            ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("PORT", "0");
            builder.environment().put("PATH", emptyPath.toString());
            server = builder.start();
            dependencies.trackProcess(server);
            int port = awaitServerPort(server, output);
            URI base = URI.create("http://127.0.0.1:" + port + "/");
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

            HttpResponse<String> page = get(client, base);
            require(page.statusCode() == 200, "The web home page returned HTTP " + page.statusCode()
                    + " with body " + page.body() + "; server log: " + Files.readString(output, StandardCharsets.UTF_8));
            require(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"),
                    "Vaadin did not serve its root document with an HTML content type.");
            require(page.body().toLowerCase(java.util.Locale.ROOT).contains("vaadin")
                            && !page.body().contains("flow-build-info.json"),
                    "The root page did not bootstrap the bundled Vaadin frontend: " + page.body());

            Matcher script = Pattern.compile("(?i)<script[^>]+src=[\"']([^\"']+\\.js(?:\\?[^\"']*)?)[\"']")
                    .matcher(page.body());
            require(script.find(), "Vaadin's root page did not reference a JavaScript bundle: " + page.body());
            URI bundleUri = base.resolve(script.group(1).replace("&amp;", "&"));
            require(bundleUri.getHost().equals("127.0.0.1"), "Vaadin requested its frontend bundle from outside the local server.");
            HttpResponse<String> bundle = get(client, bundleUri);
            require(bundle.statusCode() == 200 && bundle.body().length() > 100
                            && bundle.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT).contains("javascript"),
                    "The precompiled Vaadin bundle was not served locally: URI " + bundleUri + ", HTTP "
                            + bundle.statusCode() + ", content-type " + bundle.headers().firstValue("Content-Type").orElse("")
                            + ", body length " + bundle.body().length() + ", body "
                            + bundle.body().substring(0, Math.min(300, bundle.body().length())));
            HttpResponse<String> pushAsset = get(client, base.resolve("VAADIN/static/push/vaadinPush.js"));
            require(pushAsset.statusCode() == 200 && pushAsset.body().length() > 100
                            && pushAsset.headers().firstValue("Content-Type").orElse("").toLowerCase(java.util.Locale.ROOT).contains("javascript"),
                    "Tomcat did not serve Flow Push's verified META-INF/resources JavaScript locally (HTTP "
                            + pushAsset.statusCode() + ").");
            checkBrowserCounter(base, project.getParent());
            require(!Files.exists(emptyPath.resolve("node.exe")) && !Files.exists(emptyPath.resolve("npm.cmd"))
                            && !Files.exists(emptyPath.resolve("bun.exe")),
                    "The isolated server path unexpectedly contains a frontend package manager.");
            require(server.isAlive(), "The Vaadin server exited after serving its root and frontend bundle: "
                    + Files.readString(output, StandardCharsets.UTF_8));
            try (java.net.ServerSocket probe = new java.net.ServerSocket()) {
                probe.setReuseAddress(false);
                probe.bind(new java.net.InetSocketAddress("127.0.0.1", port));
                throw new AssertionError("Vaadin printed port " + port + " but no process owns its loopback socket.");
            } catch (java.net.BindException expected) {
                require(true, "The Vaadin connector owns the reported loopback port.");
            }

            try (java.net.ServerSocket reservedPort = new java.net.ServerSocket()) {
                reservedPort.setReuseAddress(false);
                reservedPort.bind(new java.net.InetSocketAddress("127.0.0.1", 0));
                int conflictPort = reservedPort.getLocalPort();
                Path conflictOutput = project.resolve("vaadin-port-conflict.log");
                Process conflict = new ProcessBuilder(ProjectBuilder.javaTool("java"), "-cp",
                        DependencyManager.classPathString(project.resolve("build"), dependencies.paths()), "Main", Integer.toString(conflictPort))
                        .directory(project.toFile()).redirectErrorStream(true).redirectOutput(conflictOutput.toFile()).start();
                try {
                    if (!conflict.waitFor(15, TimeUnit.SECONDS)) {
                        throw new AssertionError("A Vaadin server with a port conflict did not exit within 15 seconds:\n"
                                + Files.readString(conflictOutput, StandardCharsets.UTF_8));
                    }
                    String conflictText = Files.readString(conflictOutput, StandardCharsets.UTF_8);
                    require(conflict.exitValue() != 0 && conflictText.contains("Could not bind Vaadin to 127.0.0.1:" + conflictPort),
                            "A Tomcat port conflict did not produce the actionable loopback diagnostic: " + conflictText);
                } finally {
                    if (conflict.isAlive()) require(terminateTestProcess(conflict), "The port-conflict Vaadin process could not be stopped.");
                    Files.deleteIfExists(conflictOutput);
                }
            }

            Path invalidPortOutput = project.resolve("vaadin-invalid-port.log");
            Process invalidPort = new ProcessBuilder(ProjectBuilder.javaTool("java"), "-cp",
                    DependencyManager.classPathString(project.resolve("build"), dependencies.paths()), "Main", "not-a-port")
                    .directory(project.toFile()).redirectErrorStream(true).redirectOutput(invalidPortOutput.toFile()).start();
            try {
                require(invalidPort.waitFor(5, TimeUnit.SECONDS), "Invalid Vaadin port validation did not finish promptly.");
                String invalidPortText = Files.readString(invalidPortOutput, StandardCharsets.UTF_8);
                require(invalidPort.exitValue() == 2 && invalidPortText.contains("Port must be an integer from 0 to 65535")
                                && !invalidPortText.contains("Exception in thread"),
                        "Invalid Vaadin port output was not concise and actionable: " + invalidPortText);
            } finally {
                if (invalidPort.isAlive()) require(terminateTestProcess(invalidPort), "The invalid-port Vaadin process could not be stopped.");
                Files.deleteIfExists(invalidPortOutput);
            }
        } catch (Exception e) {
            failure = e;
            if (Files.exists(output)) {
                try { System.err.println("Generated web server output: " + Files.readString(output, StandardCharsets.UTF_8)); }
                catch (IOException logFailure) { e.addSuppressed(logFailure); }
            }
            throw e;
        } catch (Error e) {
            failure = e;
            throw e;
        } finally {
            IOException cleanupFailure = cleanupServer(server, dependencies, output);
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
        require(server != null && !server.isAlive(), "The generated web server process remained active after shutdown.");
    }

    private static void checkBrowserCounter(URI application, Path workspace) throws Exception {
        Path browser = findBrowserExecutable();
        if (browser == null) {
            System.out.println("SKIP: browser counter interaction (Chrome/Chromium/Edge is unavailable).");
            return;
        }

        Path profile = Files.createDirectories(workspace.resolve("vaadin-browser-profile"));
        Path log = workspace.resolve("vaadin-browser.log");
        Path activePort = profile.resolve("DevToolsActivePort");
        Process browserProcess = new ProcessBuilder(browser.toString(), "--headless=new", "--disable-gpu",
                "--no-first-run", "--no-default-browser-check", "--disable-background-networking",
                "--remote-allow-origins=*", "--remote-debugging-port=0", "--user-data-dir=" + profile,
                "about:blank").redirectErrorStream(true).redirectOutput(log.toFile()).start();
        WebSocket socket = null;
        Throwable failure = null;
        try {
            long startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!Files.isRegularFile(activePort) && browserProcess.isAlive()
                    && System.nanoTime() < startupDeadline) Thread.sleep(50);
            require(Files.isRegularFile(activePort), "Headless browser did not publish its DevTools endpoint: "
                    + (Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "no browser output"));
            List<String> endpoint = Files.readAllLines(activePort, StandardCharsets.UTF_8);
            require(!endpoint.isEmpty() && endpoint.get(0).matches("[0-9]{1,5}"),
                    "Headless browser published a malformed DevTools port file.");
            int debugPort = Integer.parseInt(endpoint.get(0));
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            URI devTools = URI.create("http://127.0.0.1:" + debugPort);
            HttpRequest newPage = HttpRequest.newBuilder(devTools.resolve("/json/new?about:blank"))
                    .timeout(Duration.ofSeconds(5)).PUT(HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<String> target = client.send(newPage, HttpResponse.BodyHandlers.ofString());
            require(target.statusCode() == 200, "Could not create a headless browser page for Vaadin (HTTP "
                    + target.statusCode() + "): " + target.body());
            Matcher websocketUrl = Pattern.compile("\"webSocketDebuggerUrl\"\\s*:\\s*\"(ws://[^\"]+)\"")
                    .matcher(target.body());
            require(websocketUrl.find(), "The browser target did not provide a DevTools WebSocket URL: " + target.body());

            DevToolsListener listener = new DevToolsListener();
            socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create(websocketUrl.group(1)), listener).get(7, TimeUnit.SECONDS);
            devToolsCommand(socket, listener, "Page.enable", "{}");
            devToolsCommand(socket, listener, "Runtime.enable", "{}");
            devToolsCommand(socket, listener, "Page.navigate", "{\"url\":" + jsonString(application.toString()) + "}");

            String readyExpression = "Boolean(Array.from(document.querySelectorAll('vaadin-button'))"
                    + ".some(button => button.textContent.trim() === 'Increment') && "
                    + "Array.from(document.querySelectorAll('span')).some(span => span.textContent.trim() === '0'))";
            awaitBrowserBoolean(socket, listener, readyExpression, Duration.ofSeconds(20),
                    "Vaadin did not render the initial counter and increment button in the browser.");
            String clickExpression = "(() => { const button = Array.from(document.querySelectorAll('vaadin-button'))"
                    + ".find(item => item.textContent.trim() === 'Increment'); if (!button) return false; "
                    + "button.click(); return true; })()";
            require("true".equals(devToolsValue(devToolsCommand(socket, listener, "Runtime.evaluate",
                            evaluateParams(clickExpression)))),
                    "The browser could not activate the Vaadin increment button.");
            String incrementedExpression = "Array.from(document.querySelectorAll('span'))"
                    + ".some(span => span.textContent.trim() === '1')";
            awaitBrowserBoolean(socket, listener, incrementedExpression, Duration.ofSeconds(15),
                    "The Vaadin button event did not update the displayed server-side counter to 1.");
            System.out.println("Browser counter interaction passed using " + browser.getFileName() + ".");
        } catch (Exception | Error e) {
            failure = e;
            throw e;
        } finally {
            if (socket != null) {
                try { socket.sendClose(WebSocket.NORMAL_CLOSURE, "test complete").get(2, TimeUnit.SECONDS); }
                catch (Exception closeFailure) {
                    if (failure != null) failure.addSuppressed(closeFailure);
                }
            }
            IOException cleanupFailure = terminateBrowser(browserProcess);
            try {
                Files.deleteIfExists(log);
            } catch (IOException e) {
                if (cleanupFailure == null) cleanupFailure = e;
                else cleanupFailure.addSuppressed(e);
            }
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    private static Path findBrowserExecutable() {
        String configured = System.getenv("JNEW_BROWSER");
        if (configured != null && !configured.isBlank()) {
            Path candidate = Path.of(configured).toAbsolutePath().normalize();
            return Files.isRegularFile(candidate) ? candidate : null;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        List<String> names = windows ? List.of("chrome.exe", "msedge.exe")
                : List.of("google-chrome", "chromium", "chromium-browser", "microsoft-edge");
        if (windows) {
            for (String root : new String[]{System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)")}) {
                if (root == null || root.isBlank()) continue;
                for (String relative : List.of("Google\\Chrome\\Application\\chrome.exe",
                        "Microsoft\\Edge\\Application\\msedge.exe")) {
                    Path candidate = Path.of(root).resolve(relative);
                    if (Files.isRegularFile(candidate)) return candidate;
                }
            }
        }
        String path = System.getenv("PATH");
        if (path == null) return null;
        for (String directory : path.split(Pattern.quote(java.io.File.pathSeparator))) {
            if (directory.isBlank()) continue;
            for (String name : names) {
                Path candidate = Path.of(directory).resolve(name);
                if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) return candidate;
            }
        }
        return null;
    }

    private static void awaitBrowserBoolean(WebSocket socket, DevToolsListener listener, String expression,
                                            Duration timeout, String message) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if ("true".equals(devToolsValue(devToolsCommand(socket, listener, "Runtime.evaluate",
                    evaluateParams(expression))))) return;
            Thread.sleep(100);
        }
        throw new AssertionError(message);
    }

    private static String evaluateParams(String expression) {
        return "{\"expression\":" + jsonString(expression) + ",\"returnByValue\":true}";
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private static String devToolsValue(String response) throws IOException {
        if (response.contains("\"exceptionDetails\"")) throw new IOException("Browser JavaScript evaluation failed: " + response);
        Matcher value = Pattern.compile("\\\"value\\\":(\\\"(?:\\\\.|[^\\\"])*\\\"|-?[0-9]+(?:\\.[0-9]+)?|true|false|null)")
                .matcher(response);
        if (!value.find()) throw new IOException("Browser command returned no value: " + response);
        String result = value.group(1);
        return result.startsWith("\"") && result.endsWith("\"")
                ? result.substring(1, result.length() - 1) : result;
    }

    private static String devToolsCommand(WebSocket socket, DevToolsListener listener,
                                          String method, String params) throws Exception {
        long id = listener.nextId();
        CompletableFuture<String> response = listener.expect(id);
        String command = "{\"id\":" + id + ",\"method\":" + jsonString(method) + ",\"params\":" + params + "}";
        socket.sendText(command, true).get(5, TimeUnit.SECONDS);
        String result = response.get(10, TimeUnit.SECONDS);
        if (result.contains("\"error\"")) throw new IOException("Browser command " + method + " failed: " + result);
        return result;
    }

    private static IOException terminateBrowser(Process process) {
        List<ProcessHandle> descendants = process.toHandle().descendants().toList();
        for (ProcessHandle child : descendants) child.destroy();
        process.destroy();
        try {
            long gracefulDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < gracefulDeadline
                    && (process.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive))) Thread.sleep(50);
            if (process.isAlive()) process.destroyForcibly();
            for (ProcessHandle child : descendants) {
                if (child.isAlive()) child.destroyForcibly();
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) return new IOException("Headless browser process did not terminate.");
            long forcedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < forcedDeadline && descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                Thread.sleep(50);
            }
            if (descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                return new IOException("A headless browser child process did not terminate.");
            }
            return null;
        } catch (InterruptedException e) {
            for (ProcessHandle child : descendants) child.destroyForcibly();
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new IOException("Interrupted while stopping the headless browser.", e);
        }
    }

    private static final class DevToolsListener implements WebSocket.Listener {
        private final AtomicLong ids = new AtomicLong();
        private final Map<Long, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
        private final StringBuilder fragments = new StringBuilder();

        long nextId() { return ids.incrementAndGet(); }

        CompletableFuture<String> expect(long id) {
            CompletableFuture<String> future = new CompletableFuture<>();
            pending.put(id, future);
            return future;
        }

        @Override public void onOpen(WebSocket webSocket) { webSocket.request(1); }

        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            String message = null;
            synchronized (fragments) {
                fragments.append(data);
                if (last) {
                    message = fragments.toString();
                    fragments.setLength(0);
                }
            }
            if (message != null) {
                Matcher id = Pattern.compile("\\\"id\\\":([0-9]+)").matcher(message);
                if (id.find()) {
                    CompletableFuture<String> future = pending.remove(Long.parseLong(id.group(1)));
                    if (future != null) future.complete(message);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override public void onError(WebSocket webSocket, Throwable error) {
            pending.values().forEach(future -> future.completeExceptionally(error));
        }
    }


    private static IOException cleanupServer(Process server, DependencyManager.StagedClassPath dependencies, Path output) {
        IOException failure = null;
        if (server != null) {
            if (!terminateTestProcess(server)) {
                failure = new IOException("HTTP test server process " + server.pid()
                        + " did not terminate within the bounded shutdown waits.");
            }
        }
        if (dependencies != null) {
            try {
                dependencies.close();
            } catch (IOException e) {
                String message = e.getMessage() == null ? "" : e.getMessage();
                if (message.contains("Safe handle-relative staging cleanup is unavailable")
                        || message.contains("reliable filesystem file key")) {
                    System.err.println("Expected dependency staging retention: " + message);
                } else if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        try {
            Files.deleteIfExists(output);
        } catch (IOException e) {
            if (failure == null) failure = e;
            else failure.addSuppressed(e);
        }
        return failure;
    }

    private static void checkJnewRun(Path project) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        AtomicBoolean interruptRestored = new AtomicBoolean();
        AtomicReference<Throwable> runnerFailure = new AtomicReference<>();
        AtomicReference<Process> childProcess = new AtomicReference<>();
        ProjectRunner.setProcessStartObserverForTests(childProcess::set);
        Thread runner = new Thread(() -> {
            try {
                result.set(CommandParser.execute(new String[]{"run"}, project));
            } catch (Throwable failure) {
                runnerFailure.set(failure);
            } finally {
                interruptRestored.set(Thread.currentThread().isInterrupted());
            }
        }, "web-template-run-regression");
        runner.setDaemon(true);
        boolean serverWasRunning = false;
        boolean childExitedByRunner = false;
        long childPid = -1;
        Throwable failure = null;
        try (PrintStream capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            System.setErr(capture);
            runner.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (runner.isAlive() && System.nanoTime() < deadline) {
                Process process = childProcess.get();
                if (process != null && process.isAlive()) {
                    childPid = process.pid();
                    Thread.sleep(500);
                    serverWasRunning = process.isAlive();
                    break;
                }
                Thread.sleep(50);
            }
            if (runner.isAlive()) runner.interrupt();
            runner.join(10_000);
        } catch (Exception | Error e) {
            failure = e;
            throw e;
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            ProjectRunner.setProcessStartObserverForTests(null);
            if (runner.isAlive()) {
                runner.interrupt();
                runner.join(10_000);
            }
            Throwable cleanupFailure = null;
            if (runner.isAlive()) cleanupFailure = new IOException("Interrupted jnew run worker did not stop within 10 seconds.");
            try {
                Process process = childProcess.get();
                if (process != null) {
                    if (childPid <= 0) childPid = process.pid();
                    childExitedByRunner = !process.isAlive();
                    if (!childExitedByRunner && !terminateTestProcess(process)) {
                        throw new IOException("Could not terminate generated web child JVM " + process.pid() + ".");
                    }
                }
            } catch (Exception | Error e) {
                if (cleanupFailure == null) cleanupFailure = e;
                else cleanupFailure.addSuppressed(e);
            }
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else if (cleanupFailure instanceof Exception e) throw e;
                else throw (Error) cleanupFailure;
            }
        }
        require(serverWasRunning, "jnew run did not keep the generated web server alive after startup.");
        require(!runner.isAlive(), "The interrupted jnew run did not finish within the bounded test timeout.");
        require(childExitedByRunner, "The web child JVM was still alive when jnew run completed; emergency test cleanup was required.");
        require(result.get() != Integer.MIN_VALUE && result.get() != 0,
                "The interrupted jnew run did not report its interruption result.");
        require(interruptRestored.get(), "jnew run did not restore the worker thread's interrupt status.");
        if (runnerFailure.get() != null) throw new AssertionError("jnew run worker failed unexpectedly.", runnerFailure.get());
        require(childPid > 0 && awaitProcessExit(childPid, 5_000),
                "The generated web child JVM " + childPid + " remained active after interrupted-run cleanup.");
    }

    private static HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int increment(HttpClient client, URI base) throws Exception {
        HttpResponse<String> response = get(client, base.resolve("api/counter/increment"));
        require(response.statusCode() == 200, "The counter endpoint did not return HTTP 200.");
        require(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"),
                "The counter endpoint did not return JSON.");
        return counterValue(response.body());
    }

    private static int counterValue(String json) {
        Matcher matcher = Pattern.compile("\\\"count\\\":([0-9]+)").matcher(json);
        if (!matcher.find()) throw new AssertionError("Counter response was not a count JSON object: " + json);
        return Integer.parseInt(matcher.group(1));
    }

    private static int awaitServerPort(Process server, Path output) throws Exception {
        Pattern ready = Pattern.compile("Vaadin server listening at http://127\\.0\\.0\\.1:([0-9]+)/");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (server.isAlive() && System.nanoTime() < deadline) {
            Matcher matcher = ready.matcher(Files.readString(output, StandardCharsets.UTF_8));
            if (matcher.find()) return Integer.parseInt(matcher.group(1));
            Thread.sleep(50);
        }
        throw new AssertionError("Generated web server did not start: " + Files.readString(output, StandardCharsets.UTF_8));
    }

    private static boolean awaitProcessExit(long pid, long timeoutMillis) throws Exception {
        var handle = ProcessHandle.of(pid);
        if (handle.isEmpty() || !handle.get().isAlive()) return true;
        try {
            handle.get().onExit().get(timeoutMillis, TimeUnit.MILLISECONDS);
            return !handle.get().isAlive();
        } catch (java.util.concurrent.TimeoutException e) {
            return false;
        }
    }

    private static Captured runMain(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(ProjectBuilder.javaTool("java"), "-cp", absoluteClassPath(), "Main"));
        command.addAll(Arrays.asList(arguments));
        return runCommand(directory, command, directory.resolve("command-" + System.nanoTime() + ".log"), 30);
    }

    private static String absoluteClassPath() {
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        return Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(java.io.File.pathSeparator), -1))
                .map(entry -> entry.isEmpty() ? workingDirectory.toString()
                        : Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
    }

    private static Captured runCommand(Path directory, List<String> command, Path output, int timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(output.toFile()).start();
        final boolean completed;
        try {
            completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            if (!terminateTestProcess(process)) {
                e.addSuppressed(new IOException("Test command child " + process.pid() + " remained active after forced termination."));
            }
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!completed) {
            boolean terminated = terminateTestProcess(process);
            String status = terminated ? "The timed-out child was terminated." : "The child remains active with PID " + process.pid() + ".";
            throw new AssertionError("Command exceeded its " + timeoutSeconds + " second test timeout; " + status + " Command: " + command);
        }
        String text = Files.exists(output) ? Files.readString(output, StandardCharsets.UTF_8) : "";
        Files.deleteIfExists(output);
        return new Captured(process.exitValue(), text);
    }

    private static boolean terminateTestProcess(Process process) {
        ProjectRunner.ProcessTermination termination = ProjectRunner.terminateProcess(process, 1_000, 5_000);
        boolean interrupted = termination.interrupted();
        boolean stopped = termination.terminated() && !process.isAlive();
        if (!stopped) {
            try {
                process.destroyForcibly();
                stopped = process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                process.destroyForcibly();
                try {
                    stopped = process.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException secondInterruption) {
                    interrupted = true;
                    process.destroyForcibly();
                    stopped = !process.isAlive();
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return stopped && !process.isAlive();
    }

    private static boolean gitAvailable() throws Exception {
        Process process;
        try {
            process = new ProcessBuilder("git", "--version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            return false;
        }
        try {
            if (process.waitFor(5, TimeUnit.SECONDS)) return process.exitValue() == 0;
            if (!terminateTestProcess(process)) {
                throw new IOException("git --version timed out and child process " + process.pid() + " remains active.");
            }
            return false;
        } catch (InterruptedException e) {
            if (process.isAlive() && !terminateTestProcess(process)) {
                e.addSuppressed(new IOException("git --version child process " + process.pid() + " remains active."));
            }
            Thread.currentThread().interrupt();
            throw e;
        }
    }

    private static void require(boolean condition, String message) {
        assertions.incrementAndGet();
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private record Captured(int exitCode, String output) { }
    private record BuildCapture(int exitCode, String output) { }
}