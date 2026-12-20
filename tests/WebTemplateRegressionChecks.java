import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
            Path webProject = generate(workspace, "MyWebsite", false);
            Path gitProject = generate(workspace, "GitWebsite", true);
            checkGeneratedProject(webProject);
            checkGitProject(gitProject);

            Path cache = workspace.resolve("cache");
            DependencyManager.configureForTests(cache, MAVEN_CENTRAL);
            checkRestoreAndBuild(webProject);
            checkHttpWebsite(webProject);
            checkExecutorSaturation(webProject);
            checkJnewRun(webProject);
        } finally {
            DependencyManager.configureForTests(null, null);
            deleteTree(workspace);
        }
        System.out.println("Web template regression checks passed (" + assertions.get() + " assertions).");
    }

    private static void checkDiscovery(Path workspace) throws Exception {
        Captured list = runMain(workspace, "list");
        require(list.exitCode() == 0 && list.output().contains("web      - Loopback JTE website"),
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
        Path project = workspace.resolve(name);
        require(Files.isDirectory(project), "Template generation did not publish the requested project directory.");
        return project;
    }

    private static void checkGeneratedProject(Path project) throws IOException {
        for (Path relative : List.of(Path.of("jnew.json"), Path.of("src", "Main.java"),
                Path.of("src", "templates", "index.kte"), Path.of("src", "public", "static", "style.css"),
                Path.of("src", "public", "static", "app.js"), Path.of(".gitignore"), Path.of("README.md"))) {
            require(Files.isRegularFile(project.resolve(relative)), "Generated web project is missing " + relative + ".");
        }
        Map<String, Object> config = ProjectConfiguration.read(project.resolve("jnew.json"));
        require("Main".equals(config.get("mainClass")), "Generated web configuration has the wrong mainClass.");
        require("MyWebsite".equals(config.get("name")), "Generated web configuration has the wrong project name.");
        Object value = config.get("dependencies");
        require(value instanceof Map<?, ?>, "Generated web configuration does not declare dependencies.");
        Map<?, ?> dependencies = (Map<?, ?>) value;
        require("3.2.5".equals(dependencies.get("gg.jte:jte"))
                        && "3.2.5".equals(dependencies.get("gg.jte:jte-kotlin")) && dependencies.size() == 2,
                "Generated web configuration did not declare JTE and its .kte support at version 3.2.5.");
        require(!Files.exists(project.resolve("jnew.lock")),
                "Template generation unexpectedly created a lockfile before dependency restoration.");
        String readme = Files.readString(project.resolve("README.md"));
        require(readme.contains("jnew restore") && readme.contains("127.0.0.1"),
                "Generated web README omitted restore or loopback startup instructions.");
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
        require(artifacts.containsKey("gg.jte:jte-runtime:3.2.5")
                        && artifacts.containsKey("gg.jte:jte-extension-api:3.2.5")
                        && artifacts.containsKey("gg.jte:jte-kotlin:3.2.5")
                        && artifacts.containsKey("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.20"),
                "JTE restore did not lock its verified runtime and .kte compiler dependency graph.");

        require(CommandParser.execute(new String[]{"build"}, project) == 0,
                "jnew build did not compile the generated web project after dependency restoration.");
        for (Path resource : List.of(Path.of("templates", "index.kte"), Path.of("public", "static", "style.css"),
                Path.of("public", "static", "app.js"))) {
            require(Files.isRegularFile(project.resolve("build").resolve(resource)),
                    "Build did not publish runtime classpath resource " + resource + ".");
            require(Arrays.equals(Files.readAllBytes(project.resolve("src").resolve(resource)),
                            Files.readAllBytes(project.resolve("build").resolve(resource))),
                    "Build changed the contents of classpath resource " + resource + ".");
        }
    }

    private static void checkHttpWebsite(Path project) throws Exception {
        DependencyManager.StagedClassPath dependencies = DependencyManager.classPathForBuild(project);
        Process server = null;
        Path output = project.resolve("web-server.log");
        Throwable failure = null;
        try {
            dependencies.verify();
            List<String> command = List.of(ProjectBuilder.javaTool("java"), "-Djnew.web.title=<script>alert(1)</script>", "-cp",
                    DependencyManager.classPathString(project.resolve("build"), dependencies.paths()), "Main");
            ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("PORT", "0");
            server = builder.start();
            dependencies.trackProcess(server);
            int port = awaitServerPort(server, output);
            URI base = URI.create("http://127.0.0.1:" + port + "/");
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

            HttpResponse<String> page = get(client, base);
            require(page.statusCode() == 200, "The web home page returned HTTP " + page.statusCode()
                    + " with body " + page.body() + "; server log: " + Files.readString(output, StandardCharsets.UTF_8));
            require(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"),
                    "The web home page did not use an HTML content type.");
            require(page.body().contains("Make it count.") && page.body().contains("id=\"count\">0"),
                    "JTE did not render the home page and initial server-side counter value.");
            require(page.body().contains("&lt;script&gt;alert(1)&lt;/script&gt; | Counter")
                            && !page.body().contains("<script>alert(1)</script>"),
                    "JTE did not escape the dynamic title in HTML context.");

            HttpResponse<String> css = get(client, base.resolve("static/style.css"));
            require(css.statusCode() == 200 && css.headers().firstValue("Content-Type").orElse("").startsWith("text/css"),
                    "The CSS asset did not return successfully with a CSS content type.");
            require(css.body().contains("@media") && css.body().contains(".card"), "The CSS asset was not served from the classpath.");

            HttpResponse<String> javascript = get(client, base.resolve("static/app.js"));
            require(javascript.statusCode() == 200
                            && javascript.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"),
                    "The JavaScript asset did not return successfully with a JavaScript content type.");
            require(javascript.body().contains("fetch(") && javascript.body().contains("/api/counter/increment"),
                    "The JavaScript asset did not use fetch to call the counter endpoint.");

            require(increment(client, base) == 1, "The first server counter increment did not return 1.");
            require(increment(client, base) == 2, "Sequential server counter increments lost state.");
            int concurrentIncrements = 48;
            List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
            CountDownLatch requestsReady = new CountDownLatch(concurrentIncrements);
            CountDownLatch startRequests = new CountDownLatch(1);
            ExecutorService requestWorkers = Executors.newFixedThreadPool(concurrentIncrements);
            try {
                for (int i = 0; i < concurrentIncrements; i++) {
                    HttpRequest request = HttpRequest.newBuilder(base.resolve("api/counter/increment"))
                            .timeout(Duration.ofSeconds(10)).GET().build();
                    responses.add(CompletableFuture.supplyAsync(() -> {
                        requestsReady.countDown();
                        try {
                            if (!startRequests.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Request barrier timed out.");
                            return client.send(request, HttpResponse.BodyHandlers.ofString());
                        } catch (Exception e) {
                            throw new java.util.concurrent.CompletionException(e);
                        }
                    }, requestWorkers));
                }
                require(requestsReady.await(5, TimeUnit.SECONDS), "Concurrent counter clients did not reach the start barrier.");
                startRequests.countDown();
                CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
            } finally {
                startRequests.countDown();
                requestWorkers.shutdownNow();
                require(requestWorkers.awaitTermination(5, TimeUnit.SECONDS), "Concurrent HTTP request workers did not stop.");
            }
            Set<Integer> values = new HashSet<>();
            for (CompletableFuture<HttpResponse<String>> response : responses) {
                HttpResponse<String> result = response.join();
                require(result.statusCode() == 200, "A concurrent increment did not return HTTP 200.");
                values.add(counterValue(result.body()));
            }
            Set<Integer> expected = new HashSet<>();
            for (int value = 3; value <= concurrentIncrements + 2; value++) expected.add(value);
            require(values.equals(expected), "Concurrent counter increments were lost or returned duplicate values.");
            HttpResponse<String> updatedPage = get(client, base);
            require(updatedPage.body().contains("id=\"count\">" + (concurrentIncrements + 2)),
                    "The rendered page did not reflect the server-side counter after concurrent updates.");

            HttpResponse<String> missing = get(client, base.resolve("not-a-route"));
            require(missing.statusCode() == 404, "An unknown path did not return HTTP 404.");
            HttpRequest postHome = HttpRequest.newBuilder(base).POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<String> invalidMethod = client.send(postHome, HttpResponse.BodyHandlers.ofString());
            require(invalidMethod.statusCode() == 405 && "GET".equals(invalidMethod.headers().firstValue("Allow").orElse("")),
                    "An invalid home-page method did not return HTTP 405 with Allow: GET.");
            HttpRequest postIncrement = HttpRequest.newBuilder(base.resolve("api/counter/increment"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            require(client.send(postIncrement, HttpResponse.BodyHandlers.ofString()).statusCode() == 405,
                    "An invalid counter method did not return HTTP 405.");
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

    private static void checkExecutorSaturation(Path project) throws Exception {
        DependencyManager.StagedClassPath dependencies = DependencyManager.classPathForBuild(project);
        Process server = null;
        ExecutorService requestWorkers = null;
        Path output = project.resolve("web-server-saturation.log");
        Throwable failure = null;
        try {
            dependencies.verify();
            List<String> command = List.of(ProjectBuilder.javaTool("java"), "-Djnew.web.test.requestDelayMillis=1000", "-cp",
                    DependencyManager.classPathString(project.resolve("build"), dependencies.paths()), "Main");
            ProcessBuilder builder = new ProcessBuilder(command).directory(project.toFile())
                    .redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("PORT", "0");
            server = builder.start();
            dependencies.trackProcess(server);
            int port = awaitServerPort(server, output);
            URI endpoint = URI.create("http://127.0.0.1:" + port + "/api/counter/increment");
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            int requestCount = 96;
            CountDownLatch requestsReady = new CountDownLatch(requestCount);
            CountDownLatch startRequests = new CountDownLatch(1);
            requestWorkers = Executors.newFixedThreadPool(requestCount);
            List<Future<HttpResponse<String>>> responses = new ArrayList<>();
            for (int i = 0; i < requestCount; i++) {
                HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20)).GET().build();
                responses.add(requestWorkers.submit(() -> {
                    requestsReady.countDown();
                    if (!startRequests.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Saturation barrier timed out.");
                    return client.send(request, HttpResponse.BodyHandlers.ofString());
                }));
            }
            require(requestsReady.await(10, TimeUnit.SECONDS), "Saturation clients did not reach the start barrier.");
            startRequests.countDown();
            int rejected = 0;
            for (Future<HttpResponse<String>> response : responses) {
                HttpResponse<String> result = response.get(25, TimeUnit.SECONDS);
                require(result.statusCode() == 200 || result.statusCode() == 503,
                        "An overloaded request returned unexpected HTTP " + result.statusCode() + ".");
                if (result.statusCode() == 503) {
                    rejected++;
                    require("1".equals(result.headers().firstValue("Retry-After").orElse("")),
                            "An overloaded response omitted Retry-After: 1.");
                }
            }
            require(rejected > 0, "A synchronized request burst did not exercise bounded-executor rejection.");
            HttpClient recoveredClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            require(increment(recoveredClient, URI.create("http://127.0.0.1:" + port + "/")) > 0,
                    "The server did not recover after executor saturation.");
        } catch (Exception e) {
            failure = e;
            if (Files.exists(output)) {
                try { System.err.println("Saturated web server output: " + Files.readString(output, StandardCharsets.UTF_8)); }
                catch (IOException logFailure) { e.addSuppressed(logFailure); }
            }
            throw e;
        } catch (Error e) {
            failure = e;
            throw e;
        } finally {
            IOException cleanupFailure = cleanupServer(server, dependencies, output);
            if (requestWorkers != null) {
                requestWorkers.shutdownNow();
                try {
                    if (!requestWorkers.awaitTermination(5, TimeUnit.SECONDS)) {
                        IOException workerFailure = new IOException("HTTP saturation test workers did not stop.");
                        if (cleanupFailure == null) cleanupFailure = workerFailure;
                        else cleanupFailure.addSuppressed(workerFailure);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    IOException workerFailure = new IOException("Interrupted while stopping HTTP saturation test workers.", e);
                    if (cleanupFailure == null) cleanupFailure = workerFailure;
                    else cleanupFailure.addSuppressed(workerFailure);
                }
            }
            if (cleanupFailure != null) {
                if (failure != null) failure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
        require(server != null && !server.isAlive(), "The saturated web server process remained active after shutdown.");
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
        Pattern ready = Pattern.compile("Web server listening at http://127\\.0\\.0\\.1:([0-9]+)/");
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
}