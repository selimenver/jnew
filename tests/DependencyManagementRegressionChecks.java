import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.ToolProvider;

/** Local-repository regression checks for native project dependency management. */
public final class DependencyManagementRegressionChecks {
    private static final AtomicInteger assertionCount = new AtomicInteger();

    private DependencyManagementRegressionChecks() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("real-central-jte")) {
            checkRealJteFromCentral();
            return;
        }
        if (args.length == 1 && args[0].equals("real-central-vaadin")) {
            checkRealVaadinFromCentral();
            return;
        }
        if (args.length == 1 && args[0].equals("cross-process-only")) {
            Path workspace = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "cross-process-restore-regressions-");
            try (TestRepository repository = new TestRepository()) {
                Path cache = workspace.resolve("cache");
                DependencyManager.configureForTests(cache, repository.address());
                for (int attempt = 0; attempt < 10; attempt++) {
                    checkCrossProcessConcurrentRestore(workspace, repository, cache, "-" + attempt);
                }
            } finally {
                DependencyManager.configureForTests(null, null);
                deleteTree(workspace);
            }
            System.out.println("Cross-process dependency restore checks passed (" + assertionCount.get() + " assertions).");
            return;
        }
        if (args.length == 4 && args[0].equals("restore-worker")) {
            DependencyManager.configureForTests(Path.of(args[1]), URI.create(args[2]));
            System.exit(DependencyManager.restore(Path.of(args[3])));
        }
        if (args.length != 0) throw new IllegalArgumentException("Unknown regression check mode.");
        Path workspace = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "dependency-regressions-");
        try (TestRepository repository = new TestRepository()) {
            Path cache = workspace.resolve("cache");
            DependencyManager.configureForTests(cache, repository.address());
            checkDependencyAddRestoreAndReuse(workspace, repository, cache);
            checkTransitiveCompilationAndExecution(workspace, repository);
            checkRunResultOrdering(workspace, cache);
            checkInterruptedRunLifecycle(workspace, cache);
            checkForcedTerminationAndCleanup(workspace);
            checkStagedCleanupSafety(workspace);
            checkConcurrentDependencyRuns(workspace, cache);
            checkAddRemoveAndConfigPreservation(workspace, repository);
            checkJteRuntimeGraph(workspace, repository);
            checkWildcardExclusions(workspace, repository);
            checkInvalidCoordinates(workspace);
            checkMissingArtifact(workspace);
            checkDependencyManagementBoms(workspace, repository);
            checkDirectVersionConflicts(workspace, repository);
            checkUnsupportedInheritedDependencies(workspace, repository);
            checkDuplicatePomMetadata(workspace, repository);
            checkUnsupportedPomSemantics(workspace, repository);
            checkPomStructuralLimits(workspace, repository);
            checkRootPomCoordinates(workspace, repository);
            checkParentPomMemoization(workspace, repository);
            checkJarStructureValidation(workspace, repository, cache);
            checkInterruptedRestore(workspace, repository, cache);
            checkRepositoryResponseFailures(workspace, repository, cache);
            checkConcurrentRestores(workspace, repository, cache);
            checkCrossProcessConcurrentRestore(workspace, repository, cache, "");
            checkCorruptLockFile(workspace);
            checkChecksumFailureRollsBack(workspace, repository);
            checkManifestClassPath(workspace, repository, cache);
            checkAggregateRestoreLimits(workspace, repository, cache);
            checkOfflineAndMissingCacheErrors(workspace, repository, cache);
            checkLockConsistency(workspace, repository);
            checkDeterministicLockSerialization(workspace);
            checkUnsafeCacheDirectories(workspace, repository);
            checkProjectsWithoutDependencies(workspace);
            checkPlatformClassPathSeparator();
        } finally {
            DependencyManager.configureForTests(null, null);
            deleteTree(workspace);
        }
        System.out.println("Dependency management regression checks passed (" + assertionCount.get() + " assertions).");
    }

    private static void checkRealJteFromCentral() throws Exception {
        Path workspace = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "jte-central-regression-");
        try {
            DependencyManager.configureForTests(workspace.resolve("cache"), URI.create("https://repo.maven.apache.org/maven2/"));
            Path project = project(workspace, "jte-project");
            Dependency jte = new Dependency("gg.jte", "jte", "3.2.5");
            writeProjectConfig(project, Map.of(jte.key(), jte.version()));
            require(DependencyManager.restore(project) == 0, "Could not restore JTE 3.2.5 from Maven Central.");
            Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
            require(artifacts.size() == 3 && artifacts.containsKey("gg.jte:jte-runtime:3.2.5")
                            && artifacts.containsKey("gg.jte:jte-extension-api:3.2.5"),
                    "Maven Central JTE metadata resolved an unexpected runtime graph.");
        } finally {
            DependencyManager.configureForTests(null, null);
            deleteTree(workspace);
        }
        System.out.println("Live Maven Central JTE dependency check passed.");
    }

    private static void checkRealVaadinFromCentral() throws Exception {
        Path workspace = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "vaadin-central-regression-");
        try {
            DependencyManager.configureForTests(workspace.resolve("cache"), URI.create("https://repo.maven.apache.org/maven2/"));
            Path project = project(workspace, "vaadin-project");
            writeProjectConfig(project, Map.of(
                    "com.vaadin:vaadin-core-internal", "24.10.15",
                    "com.vaadin:vaadin-dev-bundle", "24.10.15",
                    "com.vaadin:flow-push", "24.10.19",
                    "org.apache.tomcat.embed:tomcat-embed-core", "10.1.63",
                    "org.apache.tomcat.embed:tomcat-embed-websocket", "10.1.63",
                    "org.slf4j:slf4j-api", "2.0.19"));
            require(DependencyManager.restore(project) == 0, "Could not restore the pinned Vaadin/Tomcat/frontend-bundle graph from Maven Central.");
            Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 4 * 1024 * 1024, "jnew.lock").get("artifacts");
            require(artifacts.containsKey("com.vaadin:vaadin-core-internal:24.10.15")
                            && artifacts.containsKey("com.vaadin:vaadin-dev-bundle:24.10.15")
                            && artifacts.containsKey("com.vaadin:flow-push:24.10.19")
                            && artifacts.containsKey("org.apache.tomcat.embed:tomcat-embed-core:10.1.63")
                            && artifacts.containsKey("org.apache.tomcat.embed:tomcat-embed-websocket:10.1.63")
                            && artifacts.containsKey("org.slf4j:slf4j-api:2.0.19")
                            && !artifacts.containsKey("org.slf4j:slf4j-api:1.7.35"),
                    "The Vaadin/Tomcat lockfile omitted a pinned root artifact or retained the conflicting SLF4J version.");
            inspectVaadinFrontendArtifacts(workspace.resolve("cache"), artifacts);
            checkVaadinNodeFreeStartup(workspace, project);
            System.out.println("Live Maven Central Vaadin/Tomcat dependency check passed (" + artifacts.size() + " artifacts).");
        } finally {
            DependencyManager.configureForTests(null, null);
            deleteTree(workspace);
        }
    }

    private static void inspectVaadinFrontendArtifacts(Path cache, Map<?, ?> artifacts) throws Exception {
        List<String> resources = new java.util.ArrayList<>();
        List<String> devBundleEntries = new java.util.ArrayList<>();
        for (Object value : artifacts.keySet()) {
            if (!(value instanceof String coordinate)) continue;
            Dependency dependency = Dependency.parse(coordinate);
            Path jarPath = cache.resolve("artifacts").resolve(dependency.cacheRelativePath("jar"));
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile(jarPath.toFile())) {
                jar.stream().map(java.util.jar.JarEntry::getName)
                        .filter(name -> name.equalsIgnoreCase("index.html")
                                || name.endsWith("/index.html")
                                || name.contains("flow-build-info.json")
                                || name.toLowerCase(java.util.Locale.ROOT).contains("vaadin-bundle")
                                || name.contains("META-INF/VAADIN/build/"))
                        .limit(12).forEach(name -> resources.add(coordinate + "!/" + name));
                if (coordinate.equals("com.vaadin:vaadin-dev-bundle:24.10.15")) {
                    jar.stream().map(java.util.jar.JarEntry::getName)
                            .filter(name -> name.startsWith("vaadin-dev-bundle/webapp/"))
                            .limit(100).forEach(name -> devBundleEntries.add(name));
                }
            }
        }
        System.out.println("Precompiled Vaadin resource entries: " + resources);
        System.out.println("Vaadin development bundle webapp entries: " + devBundleEntries);
    }

    private static void checkVaadinNodeFreeStartup(Path workspace, Path project) throws Exception {
        Path frontend = Files.createDirectories(project.resolve("frontend"));
        Files.writeString(frontend.resolve("index.html"), """
                <!DOCTYPE html>
                <!--
                This file is auto-generated by Vaadin.
                -->

                <html>
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
                  <link rel="icon" href="data:,">
                  <style>html, body, #outlet { height: 100%; width: 100%; margin: 0; }</style>
                  <script type="module" crossorigin src="./VAADIN/build/indexhtml-Ccm0D51n.js"></script>
                  <link rel="modulepreload" crossorigin href="./VAADIN/build/commonjsHelpers-CUmg6egw.js">
                </head>
                <body><div id="outlet"></div></body>
                </html>
                """, StandardCharsets.UTF_8);
        Path sources = project.resolve("src");
        Files.createDirectories(sources);
        Files.writeString(sources.resolve("Main.java"), """
                import com.vaadin.flow.di.LookupInitializer;
                import com.vaadin.flow.server.startup.LookupServletContainerInitializer;
                import com.vaadin.flow.server.startup.RouteRegistryInitializer;
                import com.vaadin.flow.server.startup.ServletContextListeners;
                import com.vaadin.flow.server.VaadinServlet;
                import java.nio.file.Files;
                import org.apache.catalina.Context;
                import org.apache.catalina.connector.Connector;
                import org.apache.catalina.startup.Tomcat;
                import org.apache.catalina.WebResourceRoot;
                import org.apache.catalina.webresources.StandardRoot;
                import org.apache.tomcat.websocket.server.WsSci;

                public final class Main {
                    public static void main(String[] args) throws Exception {
                        System.setProperty("vaadin.project.basedir", System.getProperty("user.dir"));
                        var base = Files.createTempDirectory("jnew-vaadin-probe-");
                        Tomcat tomcat = new Tomcat();
                        tomcat.setBaseDir(base.toString());
                        tomcat.setPort(0);
                        Connector connector = tomcat.getConnector();
                        connector.setProperty("address", "127.0.0.1");
                        Context context = tomcat.addContext("", base.toString());
                        context.setParentClassLoader(Main.class.getClassLoader());
                        context.setIgnoreAnnotations(true);
                        context.addMimeMapping("js", "text/javascript");
                        tomcat.addServlet(context, "vaadin", new VaadinServlet());
                        context.addServletMappingDecoded("/*", "vaadin");
                        WebResourceRoot resources = new StandardRoot(context);
                        context.setResources(resources);
                        for (String entry : System.getProperty("java.class.path").split(
                                java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                            java.nio.file.Path jar = java.nio.file.Path.of(entry).toAbsolutePath().normalize();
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
                                java.util.Set.of(LookupInitializer.class));
                        context.addServletContainerInitializer(new RouteRegistryInitializer(), java.util.Set.of(CounterView.class));
                        context.addServletContainerInitializer(new WsSci(), null);
                        context.addApplicationListener(ServletContextListeners.class.getName());
                        tomcat.start();
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            try { tomcat.stop(); tomcat.destroy(); } catch (Exception ignored) { }
                        }));
                        System.out.println("VAADIN_PROBE_PORT=" + connector.getLocalPort());
                        tomcat.getServer().await();
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(sources.resolve("CounterView.java"), """
                import com.vaadin.flow.component.button.Button;
                import com.vaadin.flow.component.html.H1;
                import com.vaadin.flow.component.html.Span;
                import com.vaadin.flow.component.orderedlayout.VerticalLayout;
                import com.vaadin.flow.router.Route;
                import java.util.concurrent.atomic.AtomicInteger;

                @Route("")
                public final class CounterView extends VerticalLayout {
                    private static final AtomicInteger COUNTER = new AtomicInteger();
                    private final Span count = new Span("0");
                    public CounterView() {
                        add(new H1("Welcome from the bundled Vaadin frontend"), count,
                                new Button("Increment", event -> count.setText(Integer.toString(COUNTER.incrementAndGet()))));
                    }
                }
                """, StandardCharsets.UTF_8);
        require(ProjectBuilder.build(project) == 0, "The minimal Vaadin probe did not compile against the locked classpath.");

        Path emptyPath = Files.createDirectory(workspace.resolve("no-node-npm-bun"));
        Path log = workspace.resolve("vaadin-no-node-server.log");
        DependencyManager.StagedClassPath classPath = DependencyManager.classPathForBuild(project);
        Process server = null;
        IOException cleanupFailure = null;
        try {
            classPath.verify();
            String classPathArgument = DependencyManager.classPathString(project.resolve("build"), classPath.paths());
            ProcessBuilder processBuilder = new ProcessBuilder(ProjectBuilder.javaTool("java"), "-cp", classPathArgument, "Main", "0")
                    .directory(project.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
            processBuilder.environment().put("PATH", emptyPath.toString());
            processBuilder.environment().put("PORT", "0");
            server = processBuilder.start();
            classPath.trackProcess(server);

            int port = -1;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline && server.isAlive()) {
                if (Files.exists(log)) {
                    String output = Files.readString(log, StandardCharsets.UTF_8);
                    java.util.regex.Matcher match = java.util.regex.Pattern.compile("VAADIN_PROBE_PORT=(\\d+)").matcher(output);
                    if (match.find()) {
                        port = Integer.parseInt(match.group(1));
                        break;
                    }
                    if (output.contains("flow-build-info.json") || output.contains("frontend bundle")) {
                        throw new AssertionError("Vaadin requested frontend preparation despite the locked bundle:\n" + output);
                    }
                }
                Thread.sleep(100);
            }
            if (port < 0) {
                String output = Files.exists(log) ? Files.readString(log, StandardCharsets.UTF_8) : "<no server output>";
                throw new AssertionError("Vaadin did not start within 30 seconds with Node/npm/Bun unavailable:\n"
                        + output + "\nChild JVM thread dump:\n" + vaadinProbeThreadDump(server));
            }
            require(!Files.exists(emptyPath.resolve("node.exe")) && !Files.exists(emptyPath.resolve("npm.cmd"))
                            && !Files.exists(emptyPath.resolve("bun.exe")),
                    "The isolated server PATH unexpectedly contains a frontend package manager.");
            java.net.HttpURLConnection connection = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:" + port + "/").openConnection();
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(10_000);
            try {
                int status = connection.getResponseCode();
                java.io.InputStream response = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                String body = response == null ? "" : new String(response.readAllBytes(), StandardCharsets.UTF_8);
                require(status == 200 && body.toLowerCase(java.util.Locale.ROOT).contains("vaadin"),
                        "The no-Node Vaadin root route did not serve its frontend bootstrap (HTTP " + status + "): " + body);
                require(!body.contains("flow-build-info.json") && !body.contains("Could not find frontend"),
                        "The Vaadin root response reports missing frontend preparation.");
            } finally {
                connection.disconnect();
            }
            java.net.HttpURLConnection pushAsset = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:" + port + "/VAADIN/static/push/vaadinPush.js").openConnection();
            pushAsset.setConnectTimeout(5_000);
            pushAsset.setReadTimeout(10_000);
            try {
                require(pushAsset.getResponseCode() == 200
                                && pushAsset.getContentType() != null
                                && pushAsset.getContentType().toLowerCase(java.util.Locale.ROOT).contains("javascript"),
                        "Flow Push's verified META-INF/resources asset was not mounted by embedded Tomcat.");
            } finally {
                pushAsset.disconnect();
            }
        } finally {
            if (server != null && server.isAlive()) {
                server.destroy();
                if (!server.waitFor(5, TimeUnit.SECONDS)) {
                    server.destroyForcibly();
                    require(server.waitFor(5, TimeUnit.SECONDS), "Vaadin probe server did not stop after forced termination.");
                }
            }
            if (server != null) require(!server.isAlive(), "Vaadin probe JVM remained alive after cleanup.");
            try {
                classPath.close();
            } catch (IOException e) {
                cleanupFailure = e;
            }
            if (cleanupFailure != null) {
                require(cleanupFailure.getMessage() != null && cleanupFailure.getMessage().contains("SecureDirectoryStream"),
                        "Vaadin probe staging cleanup failed for an unexpected reason: " + cleanupFailure.getMessage());
                System.out.println("Staged Vaadin probe JARs retained by the provider's fail-closed cleanup policy.");
            }
        }
    }

    private static String vaadinProbeThreadDump(Process process) {
        String executable = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")
                ? "jcmd.exe" : "jcmd";
        Path jcmd = Path.of(System.getProperty("java.home"), "bin", executable);
        if (!Files.isExecutable(jcmd)) return "jcmd is unavailable.";
        try {
            Process dump = new ProcessBuilder(jcmd.toString(), Long.toString(process.pid()), "Thread.print")
                    .redirectErrorStream(true).start();
            if (!dump.waitFor(5, TimeUnit.SECONDS)) {
                dump.destroyForcibly();
                return "jcmd Thread.print timed out.";
            }
            return new String(dump.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return "Could not capture child thread dump: " + e.getMessage();
        }
    }

    private static void checkDependencyAddRestoreAndReuse(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency api = new Dependency("org.example", "app-api", "1.0");
        Dependency bridge = new Dependency("org.example", "bridge", "1.0");
        Dependency helper = new Dependency("org.example", "helper", "1.0");
        repository.addPom(api, pom(api, dependencyXml(bridge, "compile", "")));
        repository.addPom(bridge, pom(bridge, dependencyXml(helper, "runtime", "")));
        repository.addPom(helper, pom(helper, ""));
        repository.addJar(api, emptyJar());
        repository.addJar(bridge, emptyJar());
        repository.addJar(helper, jarWithGreeting(workspace));

        Path project = project(workspace, "add-restore-reuse");
        int addResult = CommandParser.execute(new String[]{"add", api.coordinate()}, project);
        require(addResult == 0, "jnew add failed for a valid dependency graph.");
        String publicationMode = DependencyManager.publicationModeForTests();
        require(publicationMode.equals("SecureDirectoryStream") || publicationMode.equals("path-based fallback"),
                "Cache publication did not record the SecureDirectoryStream or fallback branch.");
        System.out.println("Dependency cache publication branch exercised: " + publicationMode + ".");
        Map<String, Object> lock = ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock");
        Map<?, ?> lockedArtifacts = (Map<?, ?>) lock.get("artifacts");
        require(lockedArtifacts.size() == 3, "Restore did not lock the complete transitive dependency graph.");
        require(lockedArtifacts.containsKey(helper.coordinate()), "The transitive runtime dependency is missing from jnew.lock.");

        int requestsBeforeRestore = repository.totalRequests();
        require(CommandParser.execute(new String[]{"restore"}, project) == 0, "jnew restore failed with a complete verified cache.");
        require(repository.totalRequests() == requestsBeforeRestore, "A verified lock/cache restore unexpectedly used the network.");

        Path secondProject = project(workspace, "cache-reuse");
        writeProjectConfig(secondProject, Map.of(api.key(), api.version()));
        int artifactRequestsBefore = repository.count(api.repositoryPath("jar"))
                + repository.count(bridge.repositoryPath("jar")) + repository.count(helper.repositoryPath("jar"));
        require(DependencyManager.restore(secondProject) == 0, "A second project could not reuse verified cached JARs.");
        int artifactRequestsAfter = repository.count(api.repositoryPath("jar"))
                + repository.count(bridge.repositoryPath("jar")) + repository.count(helper.repositoryPath("jar"));
        require(artifactRequestsAfter == artifactRequestsBefore, "Cached JAR files were downloaded again.");

        Dependency noChecksum = new Dependency("org.example", "no-checksum", "1.0");
        repository.addPom(noChecksum, pom(noChecksum, ""));
        repository.addJar(noChecksum, emptyJar());
        repository.noChecksum(noChecksum.repositoryPath("jar"));
        Path firstNoChecksumProject = project(workspace, "no-checksum-first");
        require(CommandParser.execute(new String[]{"add", noChecksum.coordinate()}, firstNoChecksumProject) == 0,
                "A dependency without a repository checksum could not be cached.");
        Path secondNoChecksumProject = project(workspace, "no-checksum-second");
        writeProjectConfig(secondNoChecksumProject, Map.of(noChecksum.key(), noChecksum.version()));
        int requestsBeforeReuse = repository.count(noChecksum.repositoryPath("jar"))
                + repository.count(noChecksum.repositoryPath("jar") + ".sha256");
        require(DependencyManager.restore(secondNoChecksumProject) == 0, "A locally verified dependency without a repository checksum was not reused.");
        int requestsAfterReuse = repository.count(noChecksum.repositoryPath("jar"))
                + repository.count(noChecksum.repositoryPath("jar") + ".sha256");
        require(requestsAfterReuse == requestsBeforeReuse, "A cached JAR without a repository checksum was downloaded again.");
        require(CommandParser.execute(new String[]{"deps", "list"}, project) == 0, "jnew deps list failed.");
    }

    private static void checkTransitiveCompilationAndExecution(Path workspace, TestRepository repository) throws Exception {
        Path project = workspace.resolve("add-restore-reuse");
        Files.writeString(project.resolve("src").resolve("Main.java"),
                "public class Main { public static void main(String[] args) { "
                        + "if (!\"from-transitive\".equals(example.Greeting.value())) throw new AssertionError(); } }\n",
                StandardCharsets.UTF_8);
        require(stagedClassPathSize(project) == 3, "The locked classpath omitted transitive JAR files.");
        require(CommandParser.execute(new String[]{"build"}, project) == 0, "jnew build did not compile against restored dependency JARs.");
        verifyStagingAfterOperation(workspace.resolve("cache"), "The build did not follow the provider's staged-cleanup policy.");
        int[] runResult = {Integer.MIN_VALUE};
        String runOutput = capture(() -> runResult[0] = CommandParser.execute(new String[]{"run", "--main", "Main"}, project));
        require(runOutput.contains("Running Main"), "jnew run did not launch the dependency-backed application.");
        require(runResult[0] == 0, "jnew run did not preserve the successful application's exit result.");
        if (!safeStagingCleanupAvailable(workspace.resolve("cache"))) {
            require(runOutput.contains("Warning: Staged dependency cleanup also failed")
                            && runOutput.contains("deliberately retained")
                            && runOutput.contains(workspace.resolve("cache").toString()),
                    "jnew run did not report the retained dependency staging path separately from its successful result.");
        }
        verifyStagingAfterOperation(workspace.resolve("cache"), "The run did not follow the provider's staged-cleanup policy.");
    }

    private static void checkRunResultOrdering(Path workspace, Path cache) throws Exception {
        Path template = workspace.resolve("add-restore-reuse");
        checkBuildCleanupFailure(workspace, cache, template);
        Path nonzero = dependencyRunProject(workspace, template, "run-exit-17", dependencyExitApplicationSource(17, false));
        require(ProjectRunner.run(nonzero, "Main") == 17, "Successful staged cleanup changed the application's exit code 17.");
        verifyStagingAfterOperation(cache, "Exit code 17 run did not follow the provider's staged-cleanup policy.");

        Path nonzeroCleanupFailure = dependencyRunProject(workspace, template, "run-exit-17-cleanup-failure",
                dependencyExitApplicationSource(17, true));
        int[] nonzeroResult = {Integer.MIN_VALUE};
        String nonzeroOutput = capture(() -> nonzeroResult[0] = ProjectRunner.run(nonzeroCleanupFailure, "Main"));
        require(nonzeroResult[0] == 17, "Cleanup failure replaced the application's exit code 17.");
        require(nonzeroOutput.contains("Staged dependency cleanup also failed"), "Nonzero exit plus cleanup failure was not reported.");
        require(stagingDirectories(cache).stream().anyMatch(path -> Files.exists(path.resolve("cleanup-marker"), LinkOption.NOFOLLOW_LINKS)),
                "The deliberate cleanup failure did not retain its staging directory.");
        deleteStagingDirectories(cache);

        Path successfulCleanupFailure = dependencyRunProject(workspace, template, "run-success-cleanup-failure",
                dependencyExitApplicationSource(0, true));
        int[] successResult = {Integer.MIN_VALUE};
        String successOutput = capture(() -> successResult[0] = ProjectRunner.run(successfulCleanupFailure, "Main"));
        require(successResult[0] == 0, "Cleanup failure replaced the successful application's exit code.");
        require(successOutput.contains("Staged dependency cleanup also failed after application exit code 0"),
                "Successful application cleanup failure was not reported separately.");
        require(stagingDirectories(cache).stream().anyMatch(path -> Files.exists(path.resolve("cleanup-marker"), LinkOption.NOFOLLOW_LINKS)),
                "The successful-app cleanup failure did not retain its staging directory.");
        deleteStagingDirectories(cache);

        Path interrupted = dependencyRunProject(workspace, template, "run-interrupted-cleanup-failure",
                runningDependencyApplicationSource(100, true));
        RunAttempt attempt = new RunAttempt(interrupted, "interrupted-cleanup-failure");
        int[] interruptedResult = {Integer.MIN_VALUE};
        String interruptedOutput = capture(() -> {
            attempt.start();
            try {
                awaitFile(interrupted.resolve("dependency-loaded.marker"), 30_000,
                        "The interrupted cleanup-failure application did not load its dependency.");
                attempt.childPid();
                attempt.interruptAndJoin(10_000);
                attempt.verifyInterruptedResult();
                interruptedResult[0] = attempt.result.get();
                return interruptedResult[0];
            } finally {
                attempt.cleanup(10_000);
            }
        });
        require(interruptedResult[0] == 2, "Cleanup failure replaced the interruption result.");
        require(interruptedOutput.contains("Application execution was interrupted."), "Interrupted execution result was not reported.");
        require(interruptedOutput.contains("Staged dependency cleanup also failed"), "Cleanup failure after interruption was not reported.");
        require(awaitProcessExit(attempt.childPid.get(), 3_000), "Interrupted cleanup-failure child remained active.");
        require(stagingDirectories(cache).stream().anyMatch(path -> Files.exists(path.resolve("cleanup-marker"), LinkOption.NOFOLLOW_LINKS)),
                "The interrupted cleanup failure did not retain its staging directory.");
        deleteStagingDirectories(cache);
    }

    private static void checkBuildCleanupFailure(Path workspace, Path cache, Path template) throws Exception {
        Path project = dependencyRunProject(workspace, template, "build-cleanup-failure",
                dependencyExitApplicationSource(0, false));
        List<Path> existingStagingDirectories = stagingDirectories(cache);
        AtomicReference<Path> retainedDirectory = new AtomicReference<>();
        Map<String, String> originalJarHashes = new LinkedHashMap<>();
        DependencyManager.setStagingCleanupUnavailableHookForTests(() -> {
            Path created = stagingDirectories(cache).stream()
                    .filter(directory -> !existingStagingDirectories.contains(directory))
                    .findFirst().orElseThrow(() -> new IOException("The build did not create a dependency staging directory."));
            retainedDirectory.set(created);
            try (var entries = Files.list(created)) {
                for (Path jar : entries.filter(path -> path.getFileName().toString().endsWith(".jar")).toList()) {
                    originalJarHashes.put(jar.getFileName().toString(), TestRepository.hash(Files.readAllBytes(jar)));
                }
            }
        });
        int[] buildResult = {Integer.MIN_VALUE};
        String output;
        try {
            output = capture(() -> buildResult[0] = ProjectBuilder.build(project));
        } finally {
            DependencyManager.setStagingCleanupUnavailableHookForTests(null);
        }
        Path retained = retainedDirectory.get();
        require(buildResult[0] == 0, "A staged dependency cleanup failure changed a successful build result.");
        require(output.contains("Build succeeded") && output.contains("Warning: staged dependency cleanup failed"),
                "A successful build did not report its cleanup failure as a warning.");
        require(output.contains("deliberately retained") && retained != null && output.contains(retained.toString()),
                "The build warning did not explain deliberate retention and identify its path.");
        require(!originalJarHashes.isEmpty(), "The build cleanup fixture did not capture staged JARs.");
        for (Map.Entry<String, String> jar : originalJarHashes.entrySet()) {
            Path retainedJar = retained.resolve(jar.getKey());
            require(Files.isRegularFile(retainedJar, LinkOption.NOFOLLOW_LINKS)
                            && TestRepository.hash(Files.readAllBytes(retainedJar)).equals(jar.getValue()),
                    "A staged dependency JAR changed or disappeared after cleanup was refused: " + retainedJar);
        }
        deleteTree(retained);
        System.out.println("Build cleanup failure warning and retained-JAR integrity checks passed.");
    }

    private static Path dependencyRunProject(Path workspace, Path template, String name, String source) throws IOException {
        Path project = project(workspace, name);
        Files.copy(template.resolve("jnew.json"), project.resolve("jnew.json"));
        Files.copy(template.resolve("jnew.lock"), project.resolve("jnew.lock"));
        Files.writeString(project.resolve("src").resolve("Main.java"), source, StandardCharsets.UTF_8);
        return project;
    }

    private static String dependencyExitApplicationSource(int exitCode, boolean leaveCleanupMarker) {
        return "import java.nio.file.Files; import java.nio.file.Path; "
                + "public class Main { public static void main(String[] args) throws Exception { "
                + (leaveCleanupMarker ? cleanupMarkerSource() : "")
                + "System.exit(" + exitCode + "); } }\n";
    }

    private static String cleanupMarkerSource() {
        return "for (String entry : System.getProperty(\"java.class.path\").split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) { "
                + "Path candidate = Path.of(entry); if (candidate.getFileName().toString().endsWith(\".jar\")) { "
                + "Files.writeString(candidate.getParent().resolve(\"cleanup-marker\"), \"retain\"); break; } } ";
    }

    private static void deleteStagingDirectories(Path cache) throws IOException {
        for (Path staging : stagingDirectories(cache)) deleteTree(staging);
    }

    private static void checkInterruptedRunLifecycle(Path workspace, Path cache) throws Exception {
        Path project = workspace.resolve("add-restore-reuse");
        Path pidFile = project.resolve("child.pid");
        Path loadedFile = project.resolve("dependency-loaded.marker");
        Files.deleteIfExists(pidFile);
        Files.deleteIfExists(loadedFile);
        Files.writeString(project.resolve("src").resolve("Main.java"), runningDependencyApplicationSource(500), StandardCharsets.UTF_8);

        RunAttempt attempt = new RunAttempt(project, "interruption");
        attempt.start();
        try {
            awaitFile(loadedFile, 30_000, "The test JVM did not load the staged dependency after its delay.");
            long childPid = attempt.childPid();
            require(!stagingDirectories(cache).isEmpty(), "The dependency-backed run had no live staged classpath directory.");
            attempt.interruptAndJoin(10_000);
            attempt.verifyInterruptedResult();
            require(awaitProcessExit(childPid, 3_000), "The interrupted JVM remained active after ProjectRunner returned.");
            verifyStagingAfterOperation(cache, "Interrupted run did not follow the provider's staged-cleanup policy.");
        } finally {
            attempt.cleanup(10_000);
        }
    }

    private static void checkForcedTerminationAndCleanup(Path workspace) throws Exception {
        TestProcess process = new TestProcess();
        ProjectRunner.ProcessTermination termination = ProjectRunner.terminateProcess(process, 40, 100);
        require(termination.terminated() && !termination.interrupted(), "Forced termination did not confirm child-process exit.");
        require(process.destroyCalled && process.destroyForciblyCalled && process.timedWaitCalls > 0,
                "Process termination did not use bounded graceful and forced termination paths.");

        TestProcess compilerProcess = new TestProcess();
        ProjectRunner.ProcessTermination compilerTermination = ProjectBuilder.stopProcess(compilerProcess, 40, 100);
        require(compilerTermination.terminated() && compilerProcess.destroyCalled && compilerProcess.destroyForciblyCalled,
                "Compiler termination did not reuse bounded graceful and forced termination.");
        TestProcess unconfirmedCompiler = new TestProcess(false);
        long stopStarted = System.nanoTime();
        ProjectRunner.ProcessTermination unconfirmed = ProjectBuilder.stopProcess(unconfirmedCompiler, 40, 60);
        long stopMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted);
        require(!unconfirmed.terminated() && stopMillis < 2_000 && unconfirmedCompiler.destroyForciblyCalled,
                "Compiler termination was unbounded or falsely reported an unconfirmed process exit.");

        Path staging = Files.createDirectory(workspace.resolve(".jnew-classpath-cleanup-guard"));
        Path jar = staging.resolve("dependency-0.jar");
        Files.write(jar, new byte[]{1, 2, 3});
        boolean handleRelativeCleanupAvailable = safeStagingCleanupAvailable(workspace);
        TestProcess activeProcess = new TestProcess();
        DependencyManager.StagedClassPath classPath = new DependencyManager.StagedClassPath(staging, List.of(jar), List.of("0".repeat(64)));
        classPath.trackProcess(activeProcess);
        IOException cleanupFailure = null;
        try { classPath.close(); }
        catch (IOException e) { cleanupFailure = e; }
        require(cleanupFailure != null && cleanupFailure.getMessage().contains("still active")
                        && cleanupFailure.getMessage().contains(staging.toString()),
                "Cleanup did not clearly report and retain an active process's staging directory.");
        require(Files.exists(jar, LinkOption.NOFOLLOW_LINKS), "Cleanup deleted a JAR while its child process was active.");
        activeProcess.destroyForcibly();
        IOException postExitCleanupFailure = null;
        try { classPath.close(); }
        catch (IOException e) { postExitCleanupFailure = e; }
        if (handleRelativeCleanupAvailable) {
            require(postExitCleanupFailure == null && !Files.exists(staging, LinkOption.NOFOLLOW_LINKS),
                    "Handle-relative staging cleanup did not succeed after process exit.");
        } else {
            require(postExitCleanupFailure != null && Files.exists(jar, LinkOption.NOFOLLOW_LINKS),
                    "Unsupported staging cleanup did not fail closed after process exit.");
            deleteTree(staging);
        }

        Path compilerStaging = Files.createDirectory(workspace.resolve(".jnew-classpath-compiler-guard"));
        Path compilerJar = Files.write(compilerStaging.resolve("dependency-0.jar"), new byte[]{3, 2, 1});
        DependencyManager.StagedClassPath compilerClassPath = new DependencyManager.StagedClassPath(compilerStaging,
                List.of(compilerJar), List.of("0".repeat(64)));
        compilerClassPath.trackProcess(unconfirmedCompiler);
        IOException compilerCleanupFailure = null;
        try { compilerClassPath.close(); }
        catch (IOException e) { compilerCleanupFailure = e; }
        require(compilerCleanupFailure != null && Files.exists(compilerJar, LinkOption.NOFOLLOW_LINKS),
                "Staged dependency JARs were removed while compiler termination remained unconfirmed.");
        unconfirmedCompiler.exitForTest();
        try { compilerClassPath.close(); }
        catch (IOException e) {
            if (!e.getMessage().contains("Safe handle-relative staging cleanup is unavailable")
                    && !e.getMessage().contains("reliable filesystem file key")) throw e;
        }
        if (Files.exists(compilerStaging, LinkOption.NOFOLLOW_LINKS)) deleteTree(compilerStaging);

        Path outside = Files.write(workspace.resolve("outside-staged-path.jar"), new byte[]{4, 5, 6});
        Path guardedStaging = Files.createDirectory(workspace.resolve(".jnew-classpath-path-guard"));
        DependencyManager.StagedClassPath guarded = new DependencyManager.StagedClassPath(guardedStaging, List.of(outside), List.of("0".repeat(64)));
        IOException pathFailure = null;
        try { guarded.close(); }
        catch (IOException e) { pathFailure = e; }
        require(pathFailure != null && Files.exists(outside, LinkOption.NOFOLLOW_LINKS),
                "Cleanup removed a JAR outside the staging directory or failed to report the invalid path.");
        Files.delete(outside);

        checkStagingDirectoryReplacement(workspace);
    }

    private static void checkStagingDirectoryReplacement(Path workspace) throws Exception {
        Path staging = Files.createDirectory(workspace.resolve(".jnew-classpath-replacement"));
        Path jar = Files.write(staging.resolve("dependency-0.jar"), new byte[]{7, 8, 9});
        var attributes = Files.readAttributes(staging, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        DependencyManager.StagedClassPath classPath = new DependencyManager.StagedClassPath(staging, List.of(jar),
                List.of("0".repeat(64)), new DependencyManager.StagingIdentity(attributes.fileKey()));
        Path movedOriginal = workspace.resolve(".jnew-classpath-replacement-original");
        try {
            Files.move(staging, movedOriginal);
            Files.createDirectory(staging);
            Path replacementSentinel = Files.writeString(staging.resolve("replacement-sentinel"), "keep");
            IOException replacementFailure = null;
            try { classPath.close(); }
            catch (IOException e) { replacementFailure = e; }
            require(replacementFailure != null, "Cleanup did not reject a replaced staging directory.");
            if (!secureDirectoryStreamAvailable(workspace)) {
                require(replacementFailure.getMessage().contains("Safe handle-relative staging cleanup is unavailable"),
                        "A provider without secure directory handles did not fail closed without path-based deletion.");
            } else if (attributes.fileKey() == null) {
                require(replacementFailure.getMessage().contains("reliable filesystem file key"),
                        "Cleanup did not fail closed when the staging directory has no reliable identity.");
            } else {
                require(replacementFailure.getMessage().contains("identity changed"),
                        "Cleanup did not reject a replaced staging directory by file-key identity.");
            }
            require(Files.exists(replacementSentinel, LinkOption.NOFOLLOW_LINKS),
                    "Cleanup deleted content from a replacement staging directory.");
            require(Files.exists(movedOriginal.resolve(jar.getFileName()), LinkOption.NOFOLLOW_LINKS),
                    "Cleanup followed the staging path replacement instead of preserving the operation's original directory.");
        } finally {
            deleteTree(staging);
            deleteTree(movedOriginal);
        }
        System.out.println("Staging directory replacement rejection check passed.");
    }

    private static void checkStagedCleanupSafety(Path workspace) throws Exception {
        Path staging = Files.createDirectory(workspace.resolve(".jnew-classpath-provider-cleanup"));
        Path jar = Files.write(staging.resolve("dependency-0.jar"), new byte[]{1, 3, 5});
        boolean secureDirectoryStream;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(workspace)) {
            secureDirectoryStream = stream instanceof SecureDirectoryStream<?>;
        }
        boolean reliableFileKey = Files.readAttributes(staging, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS).fileKey() != null;
        DependencyManager.StagedClassPath classPath = new DependencyManager.StagedClassPath(staging, List.of(jar),
                List.of("0".repeat(64)));
        IOException cleanupFailure = null;
        try { classPath.close(); }
        catch (IOException e) { cleanupFailure = e; }
        if (secureDirectoryStream && reliableFileKey) {
            require(cleanupFailure == null, "SecureDirectoryStream cleanup failed: " + cleanupFailure);
            require(!Files.exists(staging, LinkOption.NOFOLLOW_LINKS), "Handle-relative cleanup left the staging directory behind.");
            System.out.println("Staged dependency cleanup exercised SecureDirectoryStream.");
        } else {
            String expectedReason = secureDirectoryStream
                    ? "reliable filesystem file key"
                    : "Safe handle-relative staging cleanup is unavailable";
            require(cleanupFailure != null && cleanupFailure.getMessage().contains(expectedReason)
                            && cleanupFailure.getMessage().contains(staging.toString()),
                    "Provider without all safe-cleanup capabilities did not report why it retained staging.");
            require(Files.exists(jar, LinkOption.NOFOLLOW_LINKS), "Unsupported provider deleted staged content instead of retaining it.");
            System.out.println("Staged cleanup capabilities: SecureDirectoryStream=" + secureDirectoryStream
                    + ", reliable fileKey=" + reliableFileKey + "; cleanup retained the staging directory.");
        }
        deleteTree(staging);

        checkMissingStagingIdentity(workspace);
        checkStagingSymlinkSwap(workspace);
    }

    private static void checkMissingStagingIdentity(Path workspace) throws Exception {
        Path staging = Files.createDirectory(workspace.resolve(".jnew-classpath-no-file-key"));
        Path jar = Files.write(staging.resolve("dependency-0.jar"), new byte[]{2, 4, 6});
        var attributes = Files.readAttributes(staging, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        DependencyManager.StagingIdentity unreliableIdentity = new DependencyManager.StagingIdentity(null);
        require(!unreliableIdentity.matches(attributes), "A missing file key was treated as a reliable staging identity.");
        DependencyManager.StagedClassPath classPath = new DependencyManager.StagedClassPath(staging, List.of(jar),
                List.of("0".repeat(64)), unreliableIdentity);
        IOException cleanupFailure = null;
        try { classPath.close(); }
        catch (IOException e) { cleanupFailure = e; }
        String expectedReason = secureDirectoryStreamAvailable(workspace)
                ? "reliable filesystem file key"
                : "Safe handle-relative staging cleanup is unavailable";
        require(cleanupFailure != null && cleanupFailure.getMessage().contains(expectedReason)
                        && cleanupFailure.getMessage().contains(staging.toString()),
                "Cleanup did not fail closed and report the path when reliable identity is missing.");
        require(Files.exists(jar, LinkOption.NOFOLLOW_LINKS), "Cleanup deleted staged content with an unreliable identity.");
        deleteTree(staging);
        System.out.println("Missing staging file-key identity fail-closed check passed.");
    }

    private static void checkStagingSymlinkSwap(Path workspace) throws Exception {
        Path staging = Files.createDirectory(workspace.resolve(".jnew-classpath-symlink-swap"));
        Path jar = Files.write(staging.resolve("dependency-0.jar"), new byte[]{7, 8, 9});
        Path movedOriginal = workspace.resolve(".jnew-classpath-symlink-swap-original");
        Path outside = Files.createDirectory(workspace.resolve("outside-staging-sentinel"));
        Path outsideSentinel = Files.write(outside.resolve("dependency-0.jar"), new byte[]{11, 12, 13});
        DependencyManager.StagedClassPath classPath = new DependencyManager.StagedClassPath(staging, List.of(jar),
                List.of("0".repeat(64)));
        boolean[] linkCreated = {false};
        try {
            DependencyManager.setStagingCleanupUnavailableHookForTests(() -> {
                Files.move(staging, movedOriginal);
                try {
                    Files.createSymbolicLink(staging, outside);
                    linkCreated[0] = true;
                } catch (IOException | UnsupportedOperationException | SecurityException symbolicLinkFailure) {
                    if (isWindows()) {
                        try {
                            linkCreated[0] = createDirectoryJunction(staging, outside);
                        } catch (IOException junctionFailure) {
                            symbolicLinkFailure.addSuppressed(junctionFailure);
                        }
                    }
                    if (!linkCreated[0]) {
                        Files.createDirectory(staging);
                        Files.writeString(staging.resolve("replacement-marker"), "retained", StandardCharsets.UTF_8);
                        System.out.println("ENVIRONMENTAL LIMITATION: could not create a directory symlink/junction for the cleanup race fixture; "
                                + "the deterministic unsupported-provider seam used a replacement directory instead ("
                                + symbolicLinkFailure.getMessage() + ").");
                    }
                }
            });
            IOException cleanupFailure = null;
            try { classPath.close(); }
            catch (IOException e) { cleanupFailure = e; }
            require(cleanupFailure != null && cleanupFailure.getMessage().contains("Safe handle-relative staging cleanup is unavailable")
                            && cleanupFailure.getMessage().contains(staging.toString()),
                    "Unsupported cleanup did not fail closed with the path after the deterministic replacement.");
            require(Files.exists(outsideSentinel, LinkOption.NOFOLLOW_LINKS)
                            && Arrays.equals(Files.readAllBytes(outsideSentinel), new byte[]{11, 12, 13}),
                    "The cleanup seam deleted or modified the outside dependency-0.jar sentinel.");
            require(Files.exists(movedOriginal.resolve(jar.getFileName()), LinkOption.NOFOLLOW_LINKS),
                    "The cleanup seam deleted staged content from the original directory after path replacement.");
            require(Files.exists(staging, LinkOption.NOFOLLOW_LINKS), "The replaced staging path was not retained after cleanup refusal.");
            if (linkCreated[0]) {
                require(Files.isSymbolicLink(staging) || isWindows(), "The deterministic staging replacement was not a directory symlink.");
                System.out.println("Deterministic directory-link replacement retained the outside sentinel and original staged JAR.");
            } else {
                require(Files.exists(staging.resolve("replacement-marker"), LinkOption.NOFOLLOW_LINKS),
                        "The replacement directory was not retained by the unsupported-provider seam.");
            }
        } finally {
            DependencyManager.setStagingCleanupUnavailableHookForTests(null);
            if (linkCreated[0]) Files.deleteIfExists(staging);
            else deleteTree(staging);
            deleteTree(movedOriginal);
            deleteTree(outside);
        }
    }

    private static boolean createDirectoryJunction(Path link, Path target) throws IOException {
        String command = "mklink /J \"" + link + "\" \"" + target + "\"";
        Process junction = new ProcessBuilder("cmd.exe", "/c", command).redirectErrorStream(true).start();
        try {
            if (!junction.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                junction.destroyForcibly();
                if (!junction.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IOException("Directory-junction fixture process did not exit after forced termination.");
                }
                return false;
            }
            String output = new String(junction.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (junction.exitValue() != 0) throw new IOException("Could not create the directory junction: " + output);
            return Files.exists(link, LinkOption.NOFOLLOW_LINKS);
        } catch (InterruptedException e) {
            junction.destroyForcibly();
            try {
                if (!junction.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    e.addSuppressed(new IOException("Directory-junction fixture process did not exit after forced termination."));
                }
            } catch (InterruptedException terminationInterrupted) {
                e.addSuppressed(terminationInterrupted);
            }
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while creating the directory-junction regression fixture.", e);
        }
    }

    private static void checkConcurrentDependencyRuns(Path workspace, Path cache) throws Exception {
        Path template = workspace.resolve("add-restore-reuse");
        RunAttempt first = concurrentRunProject(workspace, template, "concurrent-run-a");
        RunAttempt second = concurrentRunProject(workspace, template, "concurrent-run-b");
        first.start();
        second.start();
        try {
            awaitFile(first.project.resolve("dependency-loaded.marker"), 30_000,
                    "The first concurrent run did not load its dependency.");
            awaitFile(second.project.resolve("dependency-loaded.marker"), 30_000,
                    "The second concurrent run did not load its dependency.");
            long firstPid = first.childPid();
            long secondPid = second.childPid();
            require(firstPid != secondPid, "Concurrent runs unexpectedly launched the same JVM process.");
            List<Path> staging = stagingDirectories(cache);
            require(staging.size() >= 2, "Concurrent dependency-backed runs did not hold independent staging directories.");
            require(!staging.get(0).equals(staging.get(1)), "Concurrent runs shared a staging directory.");

            first.interrupt();
            second.interrupt();
            first.join(10_000);
            second.join(10_000);
            first.verifyInterruptedResult();
            second.verifyInterruptedResult();
            require(awaitProcessExit(firstPid, 3_000) && awaitProcessExit(secondPid, 3_000),
                    "A concurrent dependency-backed child remained active after interruption.");
            verifyStagingAfterOperation(cache, "Concurrent runs did not follow the provider's staged-cleanup policy.");
        } finally {
            first.cleanup(10_000);
            second.cleanup(10_000);
        }
    }

    private static RunAttempt concurrentRunProject(Path workspace, Path template, String name) throws IOException {
        Path project = project(workspace, name);
        Files.copy(template.resolve("jnew.json"), project.resolve("jnew.json"));
        Files.copy(template.resolve("jnew.lock"), project.resolve("jnew.lock"));
        Files.writeString(project.resolve("src").resolve("Main.java"), runningDependencyApplicationSource(500), StandardCharsets.UTF_8);
        return new RunAttempt(project, name);
    }

    private static String runningDependencyApplicationSource(long loadDelayMillis) {
        return runningDependencyApplicationSource(loadDelayMillis, false);
    }

    private static String runningDependencyApplicationSource(long loadDelayMillis, boolean leaveCleanupMarker) {
        return "import java.nio.file.Files; import java.nio.file.Path; "
                + "public class Main { public static void main(String[] args) throws Exception { "
                + "Files.writeString(Path.of(\"child.pid\"), Long.toString(ProcessHandle.current().pid())); "
                + "Thread.sleep(" + loadDelayMillis + "); Class<?> type = Class.forName(\"example.Greeting\"); "
                + "type.getMethod(\"value\").invoke(null); "
                + (leaveCleanupMarker ? cleanupMarkerSource() : "")
                + "Files.writeString(Path.of(\"dependency-loaded.marker\"), \"loaded\"); "
                + "Thread.sleep(30000); } }\n";
    }

    private static void awaitFile(Path file, long timeoutMillis, String message) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
            Thread.sleep(25);
        }
        throw new AssertionError(message);
    }

    private static boolean awaitProcessExit(long pid, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true)) return true;
            Thread.sleep(25);
        }
        return ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true);
    }

    private static void forceProcessExit(long pid, long timeoutMillis) throws InterruptedException {
        ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
        awaitProcessExit(pid, timeoutMillis);
    }

    private static List<Path> stagingDirectories(Path cache) throws IOException {
        if (!Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS)) return List.of();
        try (var entries = Files.list(cache)) {
            return entries.filter(path -> path.getFileName().toString().startsWith(".jnew-classpath-")
                            && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .toList();
        }
    }

    private static final class RunAttempt {
        private final Path project;
        private final AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        private final AtomicBoolean interrupted = new AtomicBoolean();
        private final AtomicLong childPid = new AtomicLong(-1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread worker;

        RunAttempt(Path project, String label) {
            this.project = project;
            worker = new Thread(() -> {
                try { result.set(ProjectRunner.run(project, "Main")); }
                catch (Throwable e) { failure.set(e); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            }, "dependency-run-" + label);
            worker.setDaemon(true);
        }

        void start() { worker.start(); }
        boolean isAlive() { return worker.isAlive(); }
        void interrupt() { worker.interrupt(); }

        void interruptAndJoin(long timeoutMillis) throws InterruptedException {
            interrupt();
            join(timeoutMillis);
        }

        void join(long timeoutMillis) throws InterruptedException {
            worker.join(timeoutMillis);
            require(!worker.isAlive(), "ProjectRunner worker did not finish within the bounded timeout.");
        }

        long childPid() throws IOException {
            long pid = Long.parseLong(Files.readString(project.resolve("child.pid"), StandardCharsets.UTF_8));
            childPid.set(pid);
            return pid;
        }

        void verifyInterruptedResult() {
            require(failure.get() == null, "ProjectRunner worker failed unexpectedly: " + failure.get());
            require(result.get() != Integer.MIN_VALUE && result.get() != 0, "ProjectRunner did not report an interrupted application run.");
            require(interrupted.get(), "ProjectRunner did not restore the worker's interrupt status.");
        }

        void cleanup(long timeoutMillis) throws Exception {
            if (worker.isAlive()) {
                worker.interrupt();
                worker.join(timeoutMillis);
            }
            require(!worker.isAlive(), "ProjectRunner worker could not be stopped during bounded test cleanup.");
            long pid = childPid.get();
            Path pidFile = project.resolve("child.pid");
            if (pid <= 0 && Files.isRegularFile(pidFile, LinkOption.NOFOLLOW_LINKS)) {
                pid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8));
            }
            if (pid > 0) forceProcessExit(pid, 3_000);
        }
    }

    private static final class TestProcess extends Process {
        private volatile boolean alive = true;
        private final boolean forceTerminates;
        private boolean destroyCalled;
        private boolean destroyForciblyCalled;
        private int timedWaitCalls;

        TestProcess() { this(true); }
        TestProcess(boolean forceTerminates) { this.forceTerminates = forceTerminates; }

        @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        @Override public int waitFor() { throw new AssertionError("Termination must not use an unbounded wait."); }

        @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
            timedWaitCalls++;
            long sleepNanos = Math.min(unit.toNanos(timeout), java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10));
            if (sleepNanos > 0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(sleepNanos);
            return !alive;
        }

        @Override public int exitValue() {
            if (alive) throw new IllegalThreadStateException("Process is still active.");
            return 0;
        }

        @Override public void destroy() {
            destroyCalled = true;
        }

        @Override public Process destroyForcibly() {
            destroyForciblyCalled = true;
            if (forceTerminates) alive = false;
            return this;
        }

        @Override public boolean isAlive() { return alive; }
        void exitForTest() { alive = false; }
    }

    private static void checkAddRemoveAndConfigPreservation(Path workspace, TestRepository repository) throws Exception {
        Dependency dependency = new Dependency("org.example", "app-api", "1.0");
        Dependency helper = new Dependency("org.example", "helper", "1.0");
        Path project = project(workspace, "add-remove");
        Map<String, Object> config = new TreeMap<>();
        config.put("name", "PreservedProjectName");
        config.put("mainClass", "Main");
        config.put("custom", Map.of("flag", true));
        config.put("largeNumber", new ProjectConfiguration.JsonNumber("1e999999999999999999999999"));
        ProjectConfiguration.write(project.resolve("jnew.json"), config, "jnew.json");
        require(CommandParser.execute(new String[]{"add", dependency.coordinate()}, project) == 0, "Adding a dependency to an existing config failed.");
        Map<String, Object> updated = ProjectConfiguration.read(project.resolve("jnew.json"));
        require("PreservedProjectName".equals(updated.get("name")), "Adding a dependency discarded an existing config field.");
        require(updated.containsKey("custom"), "Adding a dependency discarded an unknown config field.");
        require("1e999999999999999999999999".equals(((ProjectConfiguration.JsonNumber) updated.get("largeNumber")).text()),
                "Adding a dependency changed a valid unknown JSON number.");
        require(CommandParser.execute(new String[]{"add", helper.coordinate()}, project) == 0, "Adding a second direct dependency failed.");
        require(CommandParser.execute(new String[]{"remove", dependency.key()}, project) == 0, "Removing a dependency failed.");
        require(stagedClassPathSize(project) == 1, "Removing one dependency removed artifacts still needed by another root.");
        require(CommandParser.execute(new String[]{"remove", helper.key()}, project) == 0, "Removing the last dependency failed.");
        require(stagedClassPathIsEmpty(project), "Removed dependencies remained on the build classpath.");
        Map<?, ?> remainingRoots = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("roots");
        require(remainingRoots.isEmpty(), "Removing the last direct dependency left a stale lock root.");
    }

    private static void checkJteRuntimeGraph(Path workspace, TestRepository repository) throws Exception {
        Dependency jte = new Dependency("gg.jte", "jte", "3.2.5");
        Dependency runtime = new Dependency("gg.jte", "jte-runtime", "3.2.5");
        Dependency extension = new Dependency("gg.jte", "jte-extension-api", "3.2.5");
        Dependency parent = new Dependency("gg.jte", "jte-parent", "3.2.5");
        repository.addPom(parent, pom(parent, ""));
        repository.addPom(jte, "<project><parent><groupId>gg.jte</groupId><artifactId>jte-parent</artifactId><version>3.2.5</version></parent>"
                + "<artifactId>jte</artifactId><dependencies><dependency><groupId>gg.jte</groupId><artifactId>jte-runtime</artifactId>"
                + "<version>${project.version}</version></dependency><dependency><groupId>gg.jte</groupId><artifactId>jte-extension-api</artifactId>"
                + "<version>${project.version}</version></dependency></dependencies></project>");
        repository.addPom(runtime, pom(runtime, ""));
        repository.addPom(extension, pom(extension, dependencyXml(runtime, "compile", "")));
        repository.addJar(jte, emptyJar());
        repository.addJar(runtime, emptyJar());
        repository.addJar(extension, emptyJar());
        Path project = project(workspace, "jte-graph");
        require(CommandParser.execute(new String[]{"add", jte.coordinate()}, project) == 0, "JTE dependency graph did not resolve.");
        Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(artifacts.size() == 3 && artifacts.containsKey(runtime.coordinate()) && artifacts.containsKey(extension.coordinate()),
                "The JTE runtime or extension API dependency was omitted.");
    }

    private static void checkWildcardExclusions(Path workspace, TestRepository repository) throws Exception {
        Dependency root = new Dependency("org.example", "wildcard-exclusion-root", "1.0");
        Dependency direct = new Dependency("org.example", "wildcard-exclusion-direct", "1.0");
        Dependency excluded = new Dependency("org.example", "wildcard-exclusion-transitive", "1.0");
        String directDependency = "<dependency><groupId>" + direct.groupId() + "</groupId><artifactId>" + direct.artifactId()
                + "</artifactId><version>" + direct.version() + "</version><exclusions><exclusion><groupId>*</groupId>"
                + "<artifactId>*</artifactId></exclusion></exclusions></dependency>";
        repository.addPom(root, pom(root, directDependency));
        repository.addJar(root, emptyJar());
        repository.addJar(direct, emptyJar());
        repository.addPom(direct, pom(direct, dependencyXml(excluded, "runtime", "")));
        Path project = project(workspace, "wildcard-exclusions");
        writeProjectConfig(project, Map.of(root.key(), root.version()));
        require(DependencyManager.restore(project) == 0, "A Maven wildcard exclusion was rejected.");
        Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(artifacts.containsKey(root.coordinate()) && artifacts.containsKey(direct.coordinate())
                        && !artifacts.containsKey(excluded.coordinate()) && artifacts.size() == 2,
                "A wildcard exclusion removed its declared child or failed to exclude that child's transitive dependencies.");
        require(repository.count(direct.repositoryPath("pom")) == 0,
                "An all-artifact wildcard exclusion unnecessarily resolved the excluded child's POM.");
    }

    private static void checkInvalidCoordinates(Path workspace) throws Exception {
        Path project = project(workspace, "invalid-coordinates");
        for (String coordinate : List.of("org.example", "../escape:artifact:1.0", "org.example:bad:[1,2)",
                "org.example:bad:LATEST", "org.example:bad:1.0-SNAPSHOT")) {
            require(CommandParser.execute(new String[]{"add", coordinate}, project) != 0, "Invalid coordinate was accepted: " + coordinate);
        }
        require(!Files.exists(project.resolve("jnew.json")), "Invalid coordinates modified jnew.json.");
    }

    private static void checkMissingArtifact(Path workspace) throws Exception {
        Dependency dependency = new Dependency("org.example", "missing", "1.0");
        Path project = project(workspace, "missing-artifact");
        String output = capture(() -> CommandParser.execute(new String[]{"add", dependency.coordinate()}, project));
        require(output.contains("does not contain POM"), "A missing artifact did not produce a useful repository error.");
        require(!Files.exists(project.resolve("jnew.json")), "A missing artifact left a dependency declaration behind.");
    }

    private static void checkDependencyManagementBoms(Path workspace, TestRepository repository) throws Exception {
        Dependency bom = new Dependency("org.example", "fixture-bom", "1.0");
        Dependency managed = new Dependency("org.other", "managed-api", "2.1");
        String managedEntry = "<dependency><groupId>org.other</groupId><artifactId>managed-api</artifactId>"
                + "<version>2.1</version></dependency>";
        String bomManagement = "<dependencyManagement><dependencies>" + managedEntry + "</dependencies></dependencyManagement>";
        repository.addPom(bom, pom(bom, "").replace("</project>", "<packaging>pom</packaging>" + bomManagement + "</project>"));
        repository.addPom(managed, pom(managed, ""));
        repository.addJar(managed, emptyJar());

        Dependency root = new Dependency("org.example", "uses-fixture-bom", "1.0");
        String importedManagement = "<dependencyManagement><dependencies><dependency>"
                + "<groupId>org.example</groupId><artifactId>fixture-bom</artifactId><version>1.0</version>"
                + "<type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>";
        String versionlessManaged = "<dependency><groupId>org.other</groupId><artifactId>managed-api</artifactId></dependency>";
        repository.addPom(root, pom(root, versionlessManaged).replace("</project>", importedManagement + "</project>"));
        repository.addJar(root, emptyJar());
        Path project = project(workspace, "imported-bom");
        writeProjectConfig(project, Map.of(root.key(), root.version()));
        require(DependencyManager.restore(project) == 0, "A fixed-version BOM did not resolve its managed compile dependency.");
        Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(artifacts.containsKey(managed.coordinate()), "A BOM-managed dependency was omitted from the lockfile.");

        Dependency parent = new Dependency("org.example", "bom-managed-parent", "1.0");
        Dependency child = new Dependency("org.example", "bom-managed-child", "1.0");
        repository.addPom(parent, pom(parent, "").replace("</project>", "<packaging>pom</packaging>"
                + importedManagement + "</project>"));
        repository.addPom(child, "<project><parent><groupId>org.example</groupId><artifactId>bom-managed-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>bom-managed-child</artifactId><dependencies>"
                + versionlessManaged + "</dependencies></project>");
        repository.addJar(child, emptyJar());
        Path inheritedProject = project(workspace, "parent-bom-managed");
        writeProjectConfig(inheritedProject, Map.of(child.key(), child.version()));
        require(DependencyManager.restore(inheritedProject) == 0,
                "A dependency-management BOM imported by a validated parent did not apply to the child POM.");
        Map<?, ?> inheritedArtifacts = (Map<?, ?>) ProjectConfiguration.read(inheritedProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(inheritedArtifacts.containsKey(managed.coordinate()), "Parent BOM version management was not inherited.");

        Dependency unmanagedRoot = new Dependency("org.example", "unmanaged-versionless", "1.0");
        repository.addPom(unmanagedRoot, pom(unmanagedRoot,
                "<dependency><groupId>org.other</groupId><artifactId>unmanaged-api</artifactId></dependency>")
                .replace("</project>", importedManagement + "</project>"));
        Path unmanagedProject = project(workspace, "unmanaged-versionless");
        String output = capture(() -> CommandParser.execute(new String[]{"add", unmanagedRoot.coordinate()}, unmanagedProject));
        require(output.contains("no explicit resolvable groupId, artifactId, or version")
                        && !Files.exists(unmanagedProject.resolve("jnew.lock")),
                "A dependency without a version in its imported BOM was not rejected fail-closed: " + output);
    }

    private static void checkDirectVersionConflicts(Path workspace, TestRepository repository) throws Exception {
        Dependency rootA = new Dependency("org.example", "conflict-root-a", "1.0");
        Dependency rootB = new Dependency("org.example", "conflict-root-b", "1.0");
        Dependency oldVersion = new Dependency("org.example", "shared-api", "1.0");
        Dependency pinnedVersion = new Dependency("org.example", "shared-api", "2.0");
        repository.addPom(rootA, pom(rootA, dependencyXml(oldVersion, "compile", "")));
        repository.addPom(rootB, pom(rootB, dependencyXml(pinnedVersion, "runtime", "")));
        repository.addPom(oldVersion, pom(oldVersion, ""));
        repository.addPom(pinnedVersion, pom(pinnedVersion, ""));
        for (Dependency dependency : List.of(rootA, rootB, oldVersion, pinnedVersion)) repository.addJar(dependency, emptyJar());

        Path conflictProject = project(workspace, "unpinned-version-conflict");
        writeProjectConfig(conflictProject, Map.of(rootA.key(), rootA.version(), rootB.key(), rootB.version()));
        String conflict = capture(() -> DependencyManager.restore(conflictProject));
        require(conflict.contains("Conflicting fixed versions") && !Files.exists(conflictProject.resolve("jnew.lock")),
                "An unpinned transitive version conflict was not rejected.");

        Path pinnedProject = project(workspace, "direct-version-conflict-pin");
        writeProjectConfig(pinnedProject, Map.of(rootA.key(), rootA.version(), rootB.key(), rootB.version(),
                pinnedVersion.key(), pinnedVersion.version()));
        require(DependencyManager.restore(pinnedProject) == 0, "A direct fixed version pin did not resolve the transitive conflict.");
        Map<?, ?> artifacts = (Map<?, ?>) ProjectConfiguration.read(pinnedProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(artifacts.containsKey(pinnedVersion.coordinate()) && !artifacts.containsKey(oldVersion.coordinate()),
                "The explicit direct version pin did not become the sole locked artifact version.");
    }

    private static void checkUnsupportedInheritedDependencies(Path workspace, TestRepository repository) throws Exception {
        Dependency parent = new Dependency("org.example", "runtime-parent", "1.0");
        Dependency inherited = new Dependency("org.example", "parent-runtime", "1.0");
        Dependency child = new Dependency("org.example", "parented", "1.0");
        repository.addPom(parent, pom(parent, dependencyXml(inherited, "compile", "")));
        repository.addPom(inherited, pom(inherited, ""));
        repository.addJar(inherited, emptyJar());
        repository.addPom(child, "<project><parent><groupId>org.example</groupId><artifactId>runtime-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>parented</artifactId></project>");
        repository.addJar(child, emptyJar());
        Path parentProject = project(workspace, "inherited-runtime");
        require(CommandParser.execute(new String[]{"add", child.coordinate()}, parentProject) == 0,
                "An explicit parent compile dependency was not resolved.");
        Map<?, ?> inheritedArtifacts = (Map<?, ?>) ProjectConfiguration.read(parentProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(inheritedArtifacts.containsKey(inherited.coordinate()), "An inherited parent dependency was omitted from the lockfile.");

        Dependency versionlessParent = new Dependency("org.example", "versionless-parent", "1.0");
        Dependency versionlessChild = new Dependency("org.example", "versionless-parent-child", "1.0");
        repository.addPom(versionlessParent, "<project><groupId>org.example</groupId><artifactId>versionless-parent</artifactId>"
                + "<version>1.0</version><packaging>pom</packaging><dependencies><dependency>"
                + "<groupId>org.other</groupId><artifactId>parent-managed-dependency</artifactId></dependency>"
                + "</dependencies></project>");
        repository.addPom(versionlessChild, "<project><parent><groupId>org.example</groupId><artifactId>versionless-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>versionless-parent-child</artifactId></project>");
        Path versionlessParentProject = project(workspace, "versionless-parent-dependency");
        String versionlessOutput = capture(() -> CommandParser.execute(new String[]{"add", versionlessChild.coordinate()}, versionlessParentProject));
        require(versionlessOutput.contains("no explicit resolvable groupId, artifactId, or version"),
                "A parent dependency without an explicit version was not rejected: " + versionlessOutput);
        require(!Files.exists(versionlessParentProject.resolve("jnew.json"))
                        && !Files.exists(versionlessParentProject.resolve("jnew.lock")),
                "A versionless parent dependency published configuration or lock data.");

        Dependency profiled = new Dependency("org.example", "profiled", "1.0");
        repository.addPom(profiled, pom(profiled, "")
                .replace("</project>", "<profiles><profile><id>runtime</id><dependencies>"
                        + dependencyXml(inherited, "runtime", "") + "</dependencies></profile></profiles></project>"));
        repository.addJar(profiled, emptyJar());
        Path profileProject = project(workspace, "profile-dependency");
        require(CommandParser.execute(new String[]{"add", profiled.coordinate()}, profileProject) == 0,
                "A dependency-bearing inactive profile blocked the default dependency graph.");
        Map<?, ?> profileArtifacts = (Map<?, ?>) ProjectConfiguration.read(profileProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(profileArtifacts.size() == 1 && profileArtifacts.containsKey(profiled.coordinate()),
                "An inactive Maven profile contributed dependencies to the default graph.");

        Dependency activatedProfile = new Dependency("org.example", "activated-profiled", "1.0");
        repository.addPom(activatedProfile, pom(activatedProfile, "")
                .replace("</project>", "<profiles><profile><id>runtime</id><activation><activeByDefault>true</activeByDefault>"
                        + "</activation><dependencies>" + dependencyXml(inherited, "runtime", "")
                        + "</dependencies></profile></profiles></project>"));
        Path activatedProfileProject = project(workspace, "activated-profile-dependency");
        String profileOutput = capture(() -> CommandParser.execute(new String[]{"add", activatedProfile.coordinate()}, activatedProfileProject));
        require(profileOutput.contains("activated or conditional Maven profile"), "An activated profile dependency was silently omitted.");
        require(!Files.exists(activatedProfileProject.resolve("jnew.json")), "An activated profile dependency modified jnew.json.");

        Dependency parentA = new Dependency("org.example", "parent-cycle-a", "1.0");
        Dependency parentB = new Dependency("org.example", "parent-cycle-b", "1.0");
        Dependency childOfCycle = new Dependency("org.example", "child-of-parent-cycle", "1.0");
        repository.addPom(parentA, "<project><groupId>org.example</groupId><artifactId>parent-cycle-a</artifactId><version>1.0</version>"
                + "<parent><groupId>org.example</groupId><artifactId>parent-cycle-b</artifactId><version>1.0</version></parent></project>");
        repository.addPom(parentB, "<project><groupId>org.example</groupId><artifactId>parent-cycle-b</artifactId><version>1.0</version>"
                + "<parent><groupId>org.example</groupId><artifactId>parent-cycle-a</artifactId><version>1.0</version></parent></project>");
        repository.addPom(childOfCycle, "<project><parent><groupId>org.example</groupId><artifactId>parent-cycle-a</artifactId>"
                + "<version>1.0</version></parent><artifactId>child-of-parent-cycle</artifactId></project>");
        Path parentCycleProject = project(workspace, "parent-pom-cycle");
        String parentCycleOutput = capture(() -> CommandParser.execute(new String[]{"add", childOfCycle.coordinate()}, parentCycleProject));
        require(parentCycleOutput.contains("POM parent cycle detected"), "A cyclic Maven parent chain was not rejected.");
        require(!Files.exists(parentCycleProject.resolve("jnew.lock")), "A cyclic parent POM chain published a lockfile.");

        Dependency nonJar = new Dependency("org.example", "pom-packaging", "1.0");
        requirePomRejected(workspace, repository, "pom-packaging", nonJar,
                pom(nonJar, "").replace("<dependencies>", "<packaging>pom</packaging><dependencies>"), "packaging 'pom'");
    }

    private static void checkDuplicatePomMetadata(Path workspace, TestRepository repository) throws Exception {
        Dependency omitted = new Dependency("org.example", "duplicate-section-transitive", "1.0");
        Dependency duplicateSections = new Dependency("org.example", "duplicate-sections", "1.0");
        repository.addPom(duplicateSections, "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>"
                + "<artifactId>duplicate-sections</artifactId><version>1.0</version><dependencies></dependencies><dependencies>"
                + dependencyXml(omitted, "runtime", "") + "</dependencies></project>");
        Path sectionsProject = project(workspace, "duplicate-pom-sections");
        String sectionsOutput = capture(() -> CommandParser.execute(new String[]{"add", duplicateSections.coordinate()}, sectionsProject));
        require(sectionsOutput.contains("Duplicate <dependencies>"), "Duplicate POM dependency sections were silently selected or omitted.");
        require(!Files.exists(sectionsProject.resolve("jnew.json")) && !Files.exists(sectionsProject.resolve("jnew.lock")),
                "A duplicate POM section left configuration or lock data behind.");

        Map<String, String> values = Map.of("groupId", "org.other", "artifactId", "field-helper", "version", "1.0",
                "scope", "compile", "optional", "false");
        for (Map.Entry<String, String> field : values.entrySet()) {
            Dependency root = new Dependency("org.example", "duplicate-" + field.getKey(), "1.0");
            String pair = "<" + field.getKey() + ">" + field.getValue() + "</" + field.getKey() + ">";
            String dependency = "<dependency><groupId>org.other</groupId><artifactId>field-helper</artifactId><version>1.0</version>"
                    + "<scope>compile</scope><optional>false</optional>" + pair + "</dependency>";
            String pom = pom(root, dependency).replace(pair, pair + pair);
            repository.addPom(root, pom);
            Path fieldProject = project(workspace, "duplicate-pom-field-" + field.getKey());
            String fieldOutput = capture(() -> CommandParser.execute(new String[]{"add", root.coordinate()}, fieldProject));
            require(fieldOutput.contains("Duplicate <" + field.getKey() + ">"),
                    "Duplicate POM dependency field was not rejected: " + field.getKey());
            require(!Files.exists(fieldProject.resolve("jnew.lock")), "A duplicate dependency field wrote a lockfile.");
        }

        Dependency parent = new Dependency("org.example", "duplicate-parent", "1.0");
        Dependency child = new Dependency("org.example", "parent-with-duplicate-sections", "1.0");
        repository.addPom(parent, "<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>"
                + "<artifactId>duplicate-parent</artifactId><version>1.0</version><dependencies></dependencies><dependencies>"
                + dependencyXml(omitted, "runtime", "") + "</dependencies></project>");
        repository.addPom(child, "<project><parent><groupId>org.example</groupId><artifactId>duplicate-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>parent-with-duplicate-sections</artifactId></project>");
        Path parentProject = project(workspace, "duplicate-parent-pom-sections");
        String parentOutput = capture(() -> CommandParser.execute(new String[]{"add", child.coordinate()}, parentProject));
        require(parentOutput.contains("Malformed or unsupported parent POM") && parentOutput.contains("Duplicate <dependencies>"),
                "Duplicate sections in a parent POM were not identified as malformed metadata.");
        require(!Files.exists(parentProject.resolve("jnew.lock")), "A duplicate parent POM section wrote a lockfile.");

        Dependency malformedParent = new Dependency("org.example", "parent-with-duplicate-field", "1.0");
        Dependency childWithMalformedParent = new Dependency("org.example", "child-of-duplicate-field", "1.0");
        String duplicateParentDependency = "<dependency><groupId>org.other</groupId><groupId>org.other</groupId>"
                + "<artifactId>parent-helper</artifactId><version>1.0</version></dependency>";
        repository.addPom(malformedParent, pom(malformedParent, duplicateParentDependency));
        repository.addPom(childWithMalformedParent, "<project><parent><groupId>org.example</groupId>"
                + "<artifactId>parent-with-duplicate-field</artifactId><version>1.0</version></parent>"
                + "<artifactId>child-of-duplicate-field</artifactId></project>");
        Path duplicateParentFieldProject = project(workspace, "duplicate-parent-dependency-field");
        String duplicateParentFieldOutput = capture(() -> CommandParser.execute(
                new String[]{"add", childWithMalformedParent.coordinate()}, duplicateParentFieldProject));
        require(duplicateParentFieldOutput.contains("parent POM") && duplicateParentFieldOutput.contains("Duplicate <groupId>"),
                "A duplicate dependency field in a parent POM was not rejected.");
        require(!Files.exists(duplicateParentFieldProject.resolve("jnew.lock")),
                "A duplicate parent dependency field wrote a lockfile.");
    }

    private static void checkUnsupportedPomSemantics(Path workspace, TestRepository repository) throws Exception {
        Dependency helper = new Dependency("org.other", "unsupported-helper", "1.0");
        String basicDependency = dependencyXml(helper, "compile", "");
        requirePomRejected(workspace, repository, "dependency-management", new Dependency("org.example", "uses-management", "1.0"),
                pom(new Dependency("org.example", "uses-management", "1.0"), "")
                        .replace("</project>", "<dependencyManagement><dependencies><dependency><groupId>org.example</groupId>"
                                + "<artifactId>wrong-import-type</artifactId><version>1.0</version><type>jar</type><scope>import</scope>"
                                + "</dependency></dependencies></dependencyManagement></project>"),
                "unsupported dependency-management import");
        requirePomRejected(workspace, repository, "unsupported-scope", new Dependency("org.example", "uses-unknown-scope", "1.0"),
                pom(new Dependency("org.example", "uses-unknown-scope", "1.0"), dependencyXml(helper, "import", "")), "Unsupported dependency scope");
        requirePomRejected(workspace, repository, "invalid-optional", new Dependency("org.example", "uses-invalid-optional", "1.0"),
                pom(new Dependency("org.example", "uses-invalid-optional", "1.0"), dependencyXml(helper, "runtime", "<optional>maybe</optional>")),
                "optional value must be true or false");
        requirePomRejected(workspace, repository, "system-scope", new Dependency("org.example", "uses-system-scope", "1.0"),
                pom(new Dependency("org.example", "uses-system-scope", "1.0"), dependencyXml(helper, "system", "")), "System-scoped dependencies");
        requirePomRejected(workspace, repository, "pom-type", new Dependency("org.example", "uses-pom-type", "1.0"),
                pom(new Dependency("org.example", "uses-pom-type", "1.0"), dependencyXml(helper, "runtime", "<type>pom</type>")),
                "POM-type runtime dependencies");
        Dependency mismatched = new Dependency("org.example", "mismatched-pom", "1.0");
        requirePomRejected(workspace, repository, "mismatched-pom", mismatched,
                pom(mismatched, "").replace("<groupId>org.example</groupId>", "<groupId>org.other</groupId>"), "do not match requested coordinates");
        Dependency duplicate = new Dependency("org.example", "duplicate-runtime-entry", "1.0");
        requirePomRejected(workspace, repository, "duplicate-runtime-entry", duplicate,
                pom(duplicate, basicDependency + basicDependency), "Duplicate dependency");

        Dependency cycleA = new Dependency("org.example", "cycle-a", "1.0");
        Dependency cycleB = new Dependency("org.example", "cycle-b", "1.0");
        repository.addPom(cycleA, pom(cycleA, dependencyXml(cycleB, "compile", "")));
        repository.addPom(cycleB, pom(cycleB, dependencyXml(cycleA, "runtime", "")));
        repository.addJar(cycleA, emptyJar());
        repository.addJar(cycleB, emptyJar());
        Path cycleProject = project(workspace, "dependency-cycle");
        writeProjectConfig(cycleProject, Map.of(cycleA.key(), cycleA.version()));
        require(DependencyManager.restore(cycleProject) == 0, "A finite dependency cycle was not resolved without recursion overflow.");
        Map<?, ?> cycleArtifacts = (Map<?, ?>) ProjectConfiguration.read(cycleProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").get("artifacts");
        require(cycleArtifacts.size() == 2, "Dependency cycle resolution omitted or duplicated an artifact.");
    }

    private static void requirePomRejected(Path workspace, TestRepository repository, String name, Dependency root,
                                           String pom, String expectedMessage) throws Exception {
        repository.addPom(root, pom);
        Path project = project(workspace, "malformed-pom-" + name);
        String output = capture(() -> CommandParser.execute(new String[]{"add", root.coordinate()}, project));
        require(output.contains(expectedMessage), "Malformed POM case '" + name + "' was not rejected with the expected error: " + output);
        require(!Files.exists(project.resolve("jnew.json")) && !Files.exists(project.resolve("jnew.lock")),
                "Rejected POM case '" + name + "' left project dependency files behind.");
    }

    private static void checkPomStructuralLimits(Path workspace, TestRepository repository) throws Exception {
        Dependency atLimit = new Dependency("org.example", "at-limit-pom", "1.0");
        StringBuilder permittedElements = new StringBuilder(240_000);
        appendSmallElements(permittedElements, 0, 49_994);
        repository.addPom(atLimit, pom(atLimit, "").replace("</project>", permittedElements + "</project>"));
        repository.addJar(atLimit, emptyJar());
        Path atLimitProject = project(workspace, "pom-at-element-limit");
        int atLimitResult = CommandParser.execute(new String[]{"add", atLimit.coordinate()}, atLimitProject);
        require(atLimitResult == 0 && Files.exists(atLimitProject.resolve("jnew.lock")),
                "A POM containing exactly 50,000 elements was not accepted.");

        Dependency deep = new Dependency("org.example", "deep-pom", "1.0");
        String nested = "<x>".repeat(130) + "</x>".repeat(130);
        repository.addPom(deep, pom(deep, "").replace("</project>", nested + "</project>"));
        Path deepProject = project(workspace, "malformed-pom-deep");
        String deepOutput = capture(() -> CommandParser.execute(new String[]{"add", deep.coordinate()}, deepProject));
        require(deepOutput.contains("depth") || deepOutput.contains("nesting exceeds"),
                "An over-deep POM was not rejected by the structural bound: " + deepOutput);
        require(!Files.exists(deepProject.resolve("jnew.json")) && !Files.exists(deepProject.resolve("jnew.lock")),
                "An over-deep POM left project dependency files behind.");

        Dependency attributed = new Dependency("org.example", "attributed-pom", "1.0");
        StringBuilder attributes = new StringBuilder();
        for (int i = 0; i < 65; i++) attributes.append(" attr").append(i).append("=\"v\"");
        requirePomRejected(workspace, repository, "attribute-limit", attributed,
                pom(attributed, "").replace("<project>", "<project" + attributes + ">"), "attribute");

        Dependency crowded = new Dependency("org.example", "crowded-pom", "1.0");
        StringBuilder manyElements = new StringBuilder(240_000);
        appendSmallElements(manyElements, 0, 50_010);
        repository.addPom(crowded, pom(crowded, "").replace("</project>", manyElements + "<broken</project>"));
        Path crowdedProject = project(workspace, "malformed-pom-crowded");
        String crowdedOutput = capture(() -> CommandParser.execute(new String[]{"add", crowded.coordinate()}, crowdedProject));
        require(crowdedOutput.contains("more than 50000 elements"),
                "An oversized sibling-element POM was not stopped at the element limit during parsing: " + crowdedOutput);
        require(!Files.exists(crowdedProject.resolve("jnew.json")) && !Files.exists(crowdedProject.resolve("jnew.lock")),
                "An oversized POM left project dependency files behind.");

        Dependency malformed = new Dependency("org.example", "malformed-xml", "1.0");
        requirePomRejected(workspace, repository, "malformed-xml", malformed,
                "<project><groupId>org.example</groupId><artifactId>malformed-xml</artifactId><version>1.0</version>",
                "Could not safely parse POM");

        Dependency dtd = new Dependency("org.example", "doctype-pom", "1.0");
        requirePomRejected(workspace, repository, "doctype", dtd,
                "<!DOCTYPE project [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><project><groupId>org.example</groupId>"
                        + "<artifactId>doctype-pom</artifactId><version>1.0</version><dependencies>&xxe;</dependencies></project>",
                "DOCTYPE");
    }

    private static void appendSmallElements(StringBuilder target, int first, int count) {
        for (int i = first; i < first + count; i++) target.append("<x").append(i).append("/>");
    }

    private static void checkRootPomCoordinates(Path workspace, TestRepository repository) throws Exception {
        Dependency missingGroup = new Dependency("org.example", "missing-root-group", "1.0");
        requirePomRejected(workspace, repository, "missing-root-group", missingGroup,
                pom(missingGroup, "").replace("<groupId>org.example</groupId>", ""), "missing groupId or version");

        Dependency missingVersion = new Dependency("org.example", "missing-root-version", "1.0");
        requirePomRejected(workspace, repository, "missing-root-version", missingVersion,
                pom(missingVersion, "").replace("<version>1.0</version>", ""), "missing groupId or version");

        Dependency parent = new Dependency("org.example", "coordinate-parent", "1.0");
        Dependency inherited = new Dependency("org.example", "coordinate-inheritance", "1.0");
        repository.addPom(parent, pom(parent, ""));
        repository.addPom(inherited, "<project><parent><groupId>org.example</groupId><artifactId>coordinate-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>coordinate-inheritance</artifactId></project>");
        repository.addJar(inherited, emptyJar());
        Path inheritedProject = project(workspace, "valid-parent-coordinate-inheritance");
        writeProjectConfig(inheritedProject, Map.of(inherited.key(), inherited.version()));
        require(DependencyManager.restore(inheritedProject) == 0,
                "A root POM with valid parent-based groupId/version inheritance was rejected.");

        Dependency mismatchedArtifact = new Dependency("org.example", "requested-artifact-coordinate", "1.0");
        requirePomRejected(workspace, repository, "mismatched-artifact-coordinate", mismatchedArtifact,
                pom(mismatchedArtifact, "").replace("<artifactId>requested-artifact-coordinate</artifactId>",
                        "<artifactId>different-artifact-coordinate</artifactId>"),
                "does not match requested artifact");
    }

    private static void checkJarStructureValidation(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency invalid = new Dependency("org.example", "invalid-jar", "1.0");
        repository.addPom(invalid, pom(invalid, ""));
        repository.addJar(invalid, new byte[]{1, 2, 3, 4});
        Path invalidProject = project(workspace, "invalid-jar");
        writeProjectConfig(invalidProject, Map.of(invalid.key(), invalid.version()));
        String invalidOutput = capture(() -> DependencyManager.restore(invalidProject));
        require(invalidOutput.contains("not a valid bounded JAR"), "A non-ZIP artifact was accepted as a JAR.");
        require(!Files.exists(invalidProject.resolve("jnew.lock")), "An invalid JAR was included in a published lockfile.");
        require(!Files.exists(cache.resolve("artifacts").resolve(invalid.cacheRelativePath("jar"))),
                "An invalid JAR was published into the dependency cache.");

        Dependency traversal = new Dependency("org.example", "unsafe-entry-jar", "1.0");
        repository.addPom(traversal, pom(traversal, ""));
        repository.addJar(traversal, jarWithEntry("../outside.txt", new byte[]{9, 8, 7}));
        Path traversalProject = project(workspace, "unsafe-entry-jar");
        writeProjectConfig(traversalProject, Map.of(traversal.key(), traversal.version()));
        String traversalOutput = capture(() -> DependencyManager.restore(traversalProject));
        require(traversalOutput.contains("unsafe JAR entry name"), "A traversal-like JAR entry was accepted.");
        require(!Files.exists(traversalProject.resolve("jnew.lock")), "An unsafe-entry JAR was included in a published lockfile.");

        Dependency expanded = new Dependency("org.example", "expanded-entry-jar", "1.0");
        repository.addPom(expanded, pom(expanded, ""));
        repository.addJar(expanded, jarWithExpandedEntry(128L * 1024 * 1024 + 1));
        Path expandedProject = project(workspace, "expanded-entry-jar");
        writeProjectConfig(expandedProject, Map.of(expanded.key(), expanded.version()));
        String expandedOutput = capture(() -> DependencyManager.restore(expandedProject));
        require(expandedOutput.contains("supported limits"), "An over-limit expanded JAR entry was accepted.");
        require(!Files.exists(expandedProject.resolve("jnew.lock")), "An over-limit JAR was included in a published lockfile.");

        Dependency manyEntries = new Dependency("org.example", "too-many-jar-entries", "1.0");
        repository.addPom(manyEntries, pom(manyEntries, ""));
        byte[] entryCountHeader = emptyJar();
        ByteBuffer.wrap(entryCountHeader).order(ByteOrder.LITTLE_ENDIAN).putShort(8, (short) 60_001).putShort(10, (short) 60_001);
        repository.addJar(manyEntries, entryCountHeader);
        Path manyEntriesProject = project(workspace, "too-many-jar-entries");
        writeProjectConfig(manyEntriesProject, Map.of(manyEntries.key(), manyEntries.version()));
        String countOutput = capture(() -> DependencyManager.restore(manyEntriesProject));
        require(countOutput.contains("JAR entry limit"), "An excessive ZIP central-directory entry count was not rejected before JarFile parsing.");

        Dependency largeCentral = new Dependency("org.example", "oversized-central-directory", "1.0");
        repository.addPom(largeCentral, pom(largeCentral, ""));
        byte[] centralSizeHeader = emptyJar();
        ByteBuffer.wrap(centralSizeHeader).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(12, 32 * 1024 * 1024 + 1);
        repository.addJar(largeCentral, centralSizeHeader);
        Path largeCentralProject = project(workspace, "oversized-central-directory");
        writeProjectConfig(largeCentralProject, Map.of(largeCentral.key(), largeCentral.version()));
        String centralOutput = capture(() -> DependencyManager.restore(largeCentralProject));
        require(centralOutput.contains("ZIP central-directory limit"), "An oversized ZIP central directory was not rejected before JarFile parsing.");

        Dependency zip64Extra = new Dependency("org.example", "zip64-extra-field", "1.0");
        repository.addPom(zip64Extra, pom(zip64Extra, ""));
        repository.addJar(zip64Extra, jarWithZip64CentralDirectoryExtra());
        Path zip64Project = project(workspace, "zip64-central-extra-field");
        writeProjectConfig(zip64Project, Map.of(zip64Extra.key(), zip64Extra.version()));
        String zip64Output = capture(() -> DependencyManager.restore(zip64Project));
        require(zip64Output.contains("ZIP64 metadata"),
                "ZIP64 central-directory extra-field metadata was accepted: " + zip64Output);
        require(!Files.exists(zip64Project.resolve("jnew.lock")), "A ZIP64 artifact was included in a published lockfile.");

        Dependency malformedExtra = new Dependency("org.example", "malformed-central-extra", "1.0");
        repository.addPom(malformedExtra, pom(malformedExtra, ""));
        repository.addJar(malformedExtra, jarWithCentralDirectoryExtra(new byte[]{0x34, 0x12, 1, 0}));
        Path malformedExtraProject = project(workspace, "malformed-central-extra");
        writeProjectConfig(malformedExtraProject, Map.of(malformedExtra.key(), malformedExtra.version()));
        String malformedExtraOutput = capture(() -> DependencyManager.restore(malformedExtraProject));
        require(malformedExtraOutput.contains("truncated ZIP central-directory extra field"),
                "A ZIP extra field whose declared length exceeded its bounds was accepted: " + malformedExtraOutput);

        Dependency truncatedRecord = new Dependency("org.example", "truncated-central-record", "1.0");
        repository.addPom(truncatedRecord, pom(truncatedRecord, ""));
        byte[] truncatedRecordJar = jarWithEntry("entry.txt", new byte[]{1});
        ByteBuffer truncatedRecordBytes = ByteBuffer.wrap(truncatedRecordJar).order(ByteOrder.LITTLE_ENDIAN);
        int truncatedEndRecord = truncatedRecordJar.length - 22;
        int truncatedCentralOffset = truncatedRecordBytes.getInt(truncatedEndRecord + 16);
        truncatedRecordBytes.putShort(truncatedCentralOffset + 28, (short) 0x7FFF);
        repository.addJar(truncatedRecord, truncatedRecordJar);
        Path truncatedRecordProject = project(workspace, "truncated-central-record");
        writeProjectConfig(truncatedRecordProject, Map.of(truncatedRecord.key(), truncatedRecord.version()));
        String truncatedRecordOutput = capture(() -> DependencyManager.restore(truncatedRecordProject));
        require(truncatedRecordOutput.contains("truncated ZIP central-directory record"),
                "A ZIP central-directory record with a truncated name was accepted: " + truncatedRecordOutput);
    }

    private static void checkInterruptedRestore(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency dependency = new Dependency("org.example", "interrupted-restore", "1.0");
        String jarPath = dependency.repositoryPath("jar");
        repository.addPom(dependency, pom(dependency, ""));
        byte[] jarBytes = emptyJar();
        repository.addJar(dependency, jarBytes);
        Path project = project(workspace, "interrupted-restore");
        writeProjectConfig(project, Map.of(dependency.key(), dependency.version()));
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        repository.blockAfterPrefix(jarPath, jarBytes, Math.min(8, jarBytes.length - 1), requestStarted, releaseResponse);
        Path artifactDirectory = cache.resolve("artifacts").resolve(dependency.cacheRelativePath("jar")).getParent();
        AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        AtomicBoolean interruptRestored = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try { result.set(DependencyManager.restore(project)); }
            catch (Throwable e) { failure.set(e); }
            finally { interruptRestored.set(Thread.currentThread().isInterrupted()); }
        }, "dependency-restore-interruption-test");
        worker.start();
        try {
            require(requestStarted.await(5, TimeUnit.SECONDS), "Interrupted restore did not reach the blocked JAR response.");
            require(awaitPartialDownload(artifactDirectory, 5_000), "The blocked JAR response did not create a partial cache download for the interruption test.");
            worker.interrupt();
            releaseResponse.countDown();
            worker.join(10_000);
            require(!worker.isAlive(), "Interrupted restore worker did not stop within the bounded timeout.");
            require(failure.get() == null, "Interrupted restore escaped unexpectedly: " + failure.get());
            require(result.get() != Integer.MIN_VALUE && result.get() != 0, "Interrupted restore did not report failure.");
            require(interruptRestored.get(), "Interrupted restore did not preserve the worker interrupt status.");
            require(!Files.exists(project.resolve("jnew.lock")), "Interrupted restore published an incomplete lockfile.");
            if (Files.isDirectory(artifactDirectory, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.list(artifactDirectory)) {
                    require(files.noneMatch(path -> path.getFileName().toString().endsWith(".download")),
                            "Interrupted JAR download left its partial temporary file behind.");
                }
            }
        } finally {
            releaseResponse.countDown();
            worker.join(10_000);
            DependencyManager.configureForTests(cache, repository.address());
        }
    }

    private static boolean awaitPartialDownload(Path directory, long timeoutMillis) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() - deadline < 0) {
            if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.list(directory)) {
                    for (Path file : files.toList()) {
                        if (file.getFileName().toString().endsWith(".download") && Files.size(file) > 0) return true;
                    }
                }
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static void checkRepositoryResponseFailures(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency redirected = new Dependency("org.example", "redirected-pom", "1.0");
        String redirectedPath = redirected.repositoryPath("pom");
        String redirectTarget = "redirect-target/" + redirected.artifactId() + ".pom";
        repository.redirect(redirectedPath, "/" + redirectTarget);
        Path redirectProject = project(workspace, "redirected-pom");
        writeProjectConfig(redirectProject, Map.of(redirected.key(), redirected.version()));
        String redirectOutput = capture(() -> DependencyManager.restore(redirectProject));
        require(redirectOutput.contains("HTTP 302"), "A repository redirect was followed or reported unclearly.");
        require(repository.count(redirectTarget) == 0 && !Files.exists(redirectProject.resolve("jnew.lock")),
                "A redirect target was contacted or a redirect failure published a lockfile.");

        Dependency oversized = new Dependency("org.example", "oversized-pom", "1.0");
        byte[] oversizedPom = new byte[4 * 1024 * 1024 + 1];
        Arrays.fill(oversizedPom, (byte) 'x');
        repository.addRaw(oversized.repositoryPath("pom"), oversizedPom);
        Path oversizedProject = project(workspace, "oversized-pom");
        writeProjectConfig(oversizedProject, Map.of(oversized.key(), oversized.version()));
        String oversizedOutput = capture(() -> DependencyManager.restore(oversizedProject));
        require(oversizedOutput.contains("exceeds the 4194304 byte download limit"), "An oversized POM response was not rejected by the response-size bound: " + oversizedOutput);
        require(!Files.exists(oversizedProject.resolve("jnew.lock")), "An oversized POM response published a lockfile.");

        Dependency truncated = new Dependency("org.example", "truncated-jar", "1.0");
        byte[] completeJar = jarWithGreeting(workspace);
        repository.addPom(truncated, pom(truncated, ""));
        repository.truncated(truncated.repositoryPath("jar"), Arrays.copyOf(completeJar, completeJar.length / 2), completeJar.length);
        Path truncatedProject = project(workspace, "truncated-jar");
        writeProjectConfig(truncatedProject, Map.of(truncated.key(), truncated.version()));
        String truncatedOutput = capture(() -> DependencyManager.restore(truncatedProject));
        require(truncatedOutput.contains("Could not restore dependencies"), "A truncated JAR download was accepted.");
        require(!Files.exists(truncatedProject.resolve("jnew.lock")), "A truncated JAR download published a lockfile.");
        require(!Files.exists(cache.resolve("artifacts").resolve(truncated.cacheRelativePath("jar"))),
                "A truncated JAR was published into the cache.");
    }

    private static void checkConcurrentRestores(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency dependency = new Dependency("org.example", "concurrent-restore", "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        repository.addJar(dependency, emptyJar());
        Path first = project(workspace, "concurrent-restore-first");
        Path second = project(workspace, "concurrent-restore-second");
        writeProjectConfig(first, Map.of(dependency.key(), dependency.version()));
        writeProjectConfig(second, Map.of(dependency.key(), dependency.version()));
        DependencyManager.configureForTests(cache, repository.address());
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger firstResult = new AtomicInteger(Integer.MIN_VALUE);
        AtomicInteger secondResult = new AtomicInteger(Integer.MIN_VALUE);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread firstWorker = restoreWorker(first, start, firstResult, failure, "concurrent-restore-first");
        Thread secondWorker = restoreWorker(second, start, secondResult, failure, "concurrent-restore-second");
        firstWorker.start();
        secondWorker.start();
        start.countDown();
        firstWorker.join(20_000);
        secondWorker.join(20_000);
        require(!firstWorker.isAlive() && !secondWorker.isAlive(), "Concurrent restores did not finish within bounded timeouts.");
        require(failure.get() == null, "Concurrent restore failed unexpectedly: " + failure.get());
        require(firstResult.get() == 0 && secondResult.get() == 0, "Concurrent restores sharing a cache did not both succeed.");
        require(Files.exists(first.resolve("jnew.lock")) && Files.exists(second.resolve("jnew.lock")),
                "Concurrent restores failed to publish complete lockfiles.");
        Path artifact = cache.resolve("artifacts").resolve(dependency.cacheRelativePath("jar"));
        require(Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)
                        && TestRepository.hash(Files.readAllBytes(artifact)).equals(Files.readString(artifact.resolveSibling(artifact.getFileName() + ".sha256")).trim()),
                "Concurrent cache publication left a JAR/checksum mismatch.");

        Path sharedProject = project(workspace, "same-project-concurrent-restore");
        writeProjectConfig(sharedProject, Map.of(dependency.key(), dependency.version()));
        CountDownLatch sameStart = new CountDownLatch(1);
        AtomicInteger sameFirstResult = new AtomicInteger(Integer.MIN_VALUE);
        AtomicInteger sameSecondResult = new AtomicInteger(Integer.MIN_VALUE);
        AtomicReference<Throwable> sameFailure = new AtomicReference<>();
        Thread sameFirst = restoreWorker(sharedProject, sameStart, sameFirstResult, sameFailure, "same-project-restore-first");
        Thread sameSecond = restoreWorker(sharedProject, sameStart, sameSecondResult, sameFailure, "same-project-restore-second");
        sameFirst.start();
        sameSecond.start();
        sameStart.countDown();
        sameFirst.join(20_000);
        sameSecond.join(20_000);
        require(!sameFirst.isAlive() && !sameSecond.isAlive() && sameFailure.get() == null,
                "Concurrent restores of the same project did not complete safely.");
        require(sameFirstResult.get() == 0 && sameSecondResult.get() == 0,
                "Concurrent same-project lockfile publication did not preserve both restore results.");
        require(ProjectConfiguration.read(sharedProject.resolve("jnew.lock"), 64 * 1024, "jnew.lock").containsKey("artifacts"),
                "Concurrent same-project restore left a malformed lockfile.");
    }

    private static void checkCrossProcessConcurrentRestore(Path workspace, TestRepository repository, Path cache,
                                                           String suffix) throws Exception {
        Dependency dependency = new Dependency("org.example", "cross-process-restore" + suffix, "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        repository.addJar(dependency, emptyJar());
        Path project = project(workspace, "cross-process-restore" + suffix);
        writeProjectConfig(project, Map.of(dependency.key(), dependency.version()));
        CountDownLatch bothArtifactRequests = new CountDownLatch(1);
        CountDownLatch releaseArtifacts = new CountDownLatch(1);
        repository.barrier(dependency.repositoryPath("jar"), 2, bothArtifactRequests, releaseArtifacts);
        Process first = restoreProcess(project, cache, repository.address());
        Process second = restoreProcess(project, cache, repository.address());
        try {
            require(bothArtifactRequests.await(10, TimeUnit.SECONDS), "Separate jnew processes did not reach the shared artifact barrier.");
            releaseArtifacts.countDown();
            require(first.waitFor(30, TimeUnit.SECONDS) && second.waitFor(30, TimeUnit.SECONDS),
                    "Cross-process restores did not finish within bounded timeouts.");
            String firstOutput = new String(first.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String secondOutput = new String(second.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            require(first.exitValue() == 0 && second.exitValue() == 0,
                    "Cross-process restores failed: " + firstOutput + secondOutput);
            Map<String, Object> lock = ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock");
            require(((Map<?, ?>) lock.get("artifacts")).size() == 1, "Cross-process restore left an incomplete lockfile.");
            Path artifact = cache.resolve("artifacts").resolve(dependency.cacheRelativePath("jar"));
            require(TestRepository.hash(Files.readAllBytes(artifact)).equals(
                            Files.readString(artifact.resolveSibling(artifact.getFileName() + ".sha256")).trim()),
                    "Cross-process cache publication left a JAR/checksum mismatch.");
        } finally {
            releaseArtifacts.countDown();
            stopTestProcess(first);
            stopTestProcess(second);
            repository.removeBarrier(dependency.repositoryPath("jar"));
        }
    }

    private static Process restoreProcess(Path project, Path cache, URI repository) throws IOException {
        String java = ProjectBuilder.javaTool("java");
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                DependencyManagementRegressionChecks.class.getName(), "restore-worker", cache.toString(), repository.toString(), project.toString())
                .directory(Path.of("").toAbsolutePath().normalize().toFile()).redirectErrorStream(true).start();
    }

    private static void stopTestProcess(Process process) throws InterruptedException {
        if (process == null || !process.isAlive()) return;
        process.destroy();
        if (!process.waitFor(1, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new AssertionError("Test restore subprocess could not be terminated.");
        }
    }

    private static Thread restoreWorker(Path project, CountDownLatch start, AtomicInteger result,
                                        AtomicReference<Throwable> failure, String name) {
        return new Thread(() -> {
            try {
                if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Concurrent restore start latch timed out.");
                result.set(DependencyManager.restore(project));
            } catch (Throwable e) { failure.compareAndSet(null, e); }
        }, name);
    }

    private static void checkCorruptLockFile(Path workspace) throws Exception {
        Dependency dependency = new Dependency("org.example", "corrupt-lock", "1.0");
        Path project = project(workspace, "corrupt-lock");
        writeProjectConfig(project, Map.of(dependency.key(), dependency.version()));
        byte[] corruptLock = "{\"formatVersion\":1,\"roots\":{},\"roots\":{},\"artifacts\":{}}\n".getBytes(StandardCharsets.UTF_8);
        Files.write(project.resolve("jnew.lock"), corruptLock);
        String output = capture(() -> DependencyManager.restore(project));
        require(output.contains("duplicate object key"), "A lockfile with duplicate JSON keys was accepted.");
        require(Arrays.equals(corruptLock, Files.readAllBytes(project.resolve("jnew.lock"))),
                "A corrupt lockfile was overwritten during failed restore.");
    }

    private static void checkParentPomMemoization(Path workspace, TestRepository repository) throws Exception {
        Dependency parent = new Dependency("org.example", "shared-parent", "1.0");
        Dependency first = new Dependency("org.example", "parent-child-one", "1.0");
        Dependency second = new Dependency("org.example", "parent-child-two", "1.0");
        repository.addPom(parent, pom(parent, ""));
        repository.addPom(first, "<project><parent><groupId>org.example</groupId><artifactId>shared-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>parent-child-one</artifactId></project>");
        repository.addPom(second, "<project><parent><groupId>org.example</groupId><artifactId>shared-parent</artifactId>"
                + "<version>1.0</version></parent><artifactId>parent-child-two</artifactId></project>");
        repository.addJar(first, emptyJar());
        repository.addJar(second, emptyJar());
        Path project = project(workspace, "shared-parent-cache");
        writeProjectConfig(project, Map.of(first.key(), first.version(), second.key(), second.version()));
        require(DependencyManager.restore(project) == 0, "Dependencies with a shared parent POM did not restore.");
        require(repository.count(parent.repositoryPath("pom")) == 1
                        && repository.count(parent.repositoryPath("pom") + ".sha256") == 1,
                "A shared parent POM and checksum were downloaded more than once in one restore.");
    }

    private static void checkChecksumFailureRollsBack(Path workspace, TestRepository repository) throws Exception {
        Dependency dependency = new Dependency("org.example", "bad-checksum", "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        repository.addJar(dependency, emptyJar());
        repository.badChecksum(dependency.repositoryPath("jar"));
        Path project = project(workspace, "bad-checksum");
        require(CommandParser.execute(new String[]{"add", dependency.coordinate()}, project) != 0, "An invalid repository checksum was accepted.");
        require(!Files.exists(project.resolve("jnew.json")), "A checksum failure left a changed jnew.json behind.");
        require(!Files.exists(project.resolve("jnew.lock")), "A checksum failure wrote a lockfile.");
    }

    private static void checkManifestClassPath(Path workspace, TestRepository repository, Path cache) throws Exception {
        byte[] manifestJar = jarWithManifestClassPath("undeclared-adjacent.jar");
        Dependency newlyDownloaded = new Dependency("org.example", "manifest-new", "1.0");
        repository.addPom(newlyDownloaded, pom(newlyDownloaded, ""));
        repository.addJar(newlyDownloaded, manifestJar);
        Path failedRestore = project(workspace, "manifest-new-download");
        String restoreOutput = capture(() -> CommandParser.execute(new String[]{"add", newlyDownloaded.coordinate()}, failedRestore));
        require(restoreOutput.contains("manifest Class-Path"), "A newly downloaded dependency with manifest Class-Path was accepted.");
        require(!Files.exists(failedRestore.resolve("jnew.json")) && !Files.exists(failedRestore.resolve("jnew.lock")),
                "A manifest Class-Path rejection left project dependency files behind.");
        require(!Files.exists(cache.resolve("artifacts").resolve(newlyDownloaded.cacheRelativePath("jar"))),
                "A rejected manifest Class-Path JAR was published to the cache.");

        Dependency cachedDependency = new Dependency("org.example", "manifest-cached", "1.0");
        repository.addPom(cachedDependency, pom(cachedDependency, ""));
        repository.addJar(cachedDependency, emptyJar());
        Path project = project(workspace, "manifest-cached");
        Files.writeString(project.resolve("src").resolve("Main.java"),
                "public class Main { public static void main(String[] args) { } }\n", StandardCharsets.UTF_8);
        writeProjectConfig(project, Map.of(cachedDependency.key(), cachedDependency.version()));
        require(DependencyManager.restore(project) == 0, "Could not prepare cached manifest rejection test.");

        Path cachedJar = cache.resolve("artifacts").resolve(cachedDependency.cacheRelativePath("jar"));
        Path undeclaredAdjacent = cachedJar.resolveSibling("undeclared-adjacent.jar");
        Files.write(undeclaredAdjacent, emptyJar());
        Files.write(cachedJar, manifestJar);
        String hash = TestRepository.hash(manifestJar);
        Files.writeString(cachedJar.resolveSibling(cachedJar.getFileName() + ".sha256"), hash + "\n", StandardCharsets.US_ASCII);
        Map<String, Object> lock = ProjectConfiguration.read(project.resolve("jnew.lock"), 64 * 1024, "jnew.lock");
        @SuppressWarnings("unchecked") Map<String, Object> artifacts = (Map<String, Object>) lock.get("artifacts");
        artifacts.put(cachedDependency.coordinate(), hash);
        ProjectConfiguration.write(project.resolve("jnew.lock"), lock, "jnew.lock");

        String buildOutput = capture(() -> ProjectBuilder.build(project));
        require(buildOutput.contains("manifest Class-Path"),
                "Build accepted a cached, lock-matching JAR that references an undeclared adjacent JAR.");
        String runOutput = capture(() -> ProjectRunner.run(project, "Main"));
        require(runOutput.contains("manifest Class-Path"),
                "Run accepted a cached, lock-matching JAR that references an undeclared adjacent JAR.");
    }

    private static void checkAggregateRestoreLimits(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency requestLimited = new Dependency("org.example", "request-budget", "1.0");
        repository.addPom(requestLimited, pom(requestLimited, ""));
        Path requestProject = project(workspace, "request-budget");
        writeProjectConfig(requestProject, Map.of(requestLimited.key(), requestLimited.version()));
        DependencyManager.configureForTests(cache, repository.address(), new DependencyManager.RestoreLimits(1_000_000, 1, 10_000, 1_000_000));
        int requestsBefore = repository.totalRequests();
        String requestOutput = capture(() -> DependencyManager.restore(requestProject));
        require(requestOutput.contains("maximum HTTP request limit"), "The aggregate HTTP request limit was not enforced.");
        require(repository.totalRequests() - requestsBefore == 1, "Restore sent an HTTP request beyond the configured request budget.");
        require(!Files.exists(requestProject.resolve("jnew.lock")), "A request-limited restore published an incomplete lockfile.");

        Dependency parentLimited = new Dependency("org.example", "parent-request-budget", "1.0");
        Dependency childLimited = new Dependency("org.example", "child-parent-request-budget", "1.0");
        repository.addPom(parentLimited, pom(parentLimited, ""));
        repository.addPom(childLimited, "<project><parent><groupId>org.example</groupId><artifactId>parent-request-budget</artifactId>"
                + "<version>1.0</version></parent><artifactId>child-parent-request-budget</artifactId></project>");
        repository.noChecksum(childLimited.repositoryPath("pom"));
        Path parentRequestProject = project(workspace, "parent-pom-request-budget");
        writeProjectConfig(parentRequestProject, Map.of(childLimited.key(), childLimited.version()));
        DependencyManager.configureForTests(cache, repository.address(),
                new DependencyManager.RestoreLimits(1_000_000, 2, 10_000, 1_000_000));
        int parentBudgetRequestsBefore = repository.totalRequests();
        String parentRequestOutput = capture(() -> DependencyManager.restore(parentRequestProject));
        require(parentRequestOutput.contains("maximum HTTP request limit"), "A parent-POM request was not charged to the aggregate request budget.");
        require(repository.totalRequests() - parentBudgetRequestsBefore == 2
                        && repository.count(parentLimited.repositoryPath("pom")) == 0,
                "Restore sent a parent-POM request after exhausting the shared request budget.");
        require(!Files.exists(parentRequestProject.resolve("jnew.lock")), "A parent-POM budget failure published a lockfile.");

        Dependency original = new Dependency("org.example", "preserved-lock", "1.0");
        Dependency failing = new Dependency("org.example", "failed-lock-replacement", "1.0");
        repository.addPom(original, pom(original, ""));
        repository.addJar(original, emptyJar());
        repository.addPom(failing, pom(failing, ""));
        Path preserveLockProject = project(workspace, "preserve-existing-lock");
        writeProjectConfig(preserveLockProject, Map.of(original.key(), original.version()));
        DependencyManager.configureForTests(cache, repository.address());
        require(DependencyManager.restore(preserveLockProject) == 0, "Could not prepare the existing lockfile preservation check.");
        byte[] previousLock = Files.readAllBytes(preserveLockProject.resolve("jnew.lock"));
        writeProjectConfig(preserveLockProject, Map.of(failing.key(), failing.version()));
        DependencyManager.configureForTests(cache, repository.address(),
                new DependencyManager.RestoreLimits(1_000_000, 1, 10_000, 1_000_000));
        String failedReplacementOutput = capture(() -> DependencyManager.restore(preserveLockProject));
        require(failedReplacementOutput.contains("maximum HTTP request limit"), "The replacement restore did not fail as expected.");
        require(Arrays.equals(previousLock, Files.readAllBytes(preserveLockProject.resolve("jnew.lock"))),
                "A failed restore changed the pre-existing lockfile bytes.");

        Dependency byteLimited = new Dependency("org.example", "byte-budget", "1.0");
        repository.addPom(byteLimited, pom(byteLimited, ""));
        Path byteProject = project(workspace, "byte-budget");
        writeProjectConfig(byteProject, Map.of(byteLimited.key(), byteLimited.version()));
        DependencyManager.configureForTests(cache, repository.address(), new DependencyManager.RestoreLimits(1, 16, 10_000, 1_000_000));
        String byteOutput = capture(() -> DependencyManager.restore(byteProject));
        require(byteOutput.contains("aggregate download limit"), "The aggregate response-byte limit was not enforced.");
        require(!Files.exists(byteProject.resolve("jnew.lock")), "A byte-limited restore published an incomplete lockfile.");

        Dependency deadlineLimited = new Dependency("org.example", "deadline-budget", "1.0");
        repository.addPom(deadlineLimited, pom(deadlineLimited, ""));
        repository.delay(deadlineLimited.repositoryPath("pom"), 250);
        Path deadlineProject = project(workspace, "deadline-budget");
        writeProjectConfig(deadlineProject, Map.of(deadlineLimited.key(), deadlineLimited.version()));
        DependencyManager.configureForTests(cache, repository.address(), new DependencyManager.RestoreLimits(1_000_000, 16, 80, 1_000_000));
        String deadlineOutput = capture(() -> DependencyManager.restore(deadlineProject));
        require(deadlineOutput.contains("operation deadline"), "The wall-clock restore deadline was not enforced against a delayed response.");
        require(!Files.exists(deadlineProject.resolve("jnew.lock")), "A deadline-limited restore published an incomplete lockfile.");

        Dependency cacheLimited = new Dependency("org.example", "cache-budget", "1.0");
        repository.addPom(cacheLimited, pom(cacheLimited, ""));
        repository.addJar(cacheLimited, emptyJar());
        Path cacheProject = project(workspace, "cache-budget");
        writeProjectConfig(cacheProject, Map.of(cacheLimited.key(), cacheLimited.version()));
        DependencyManager.configureForTests(cache, repository.address(), new DependencyManager.RestoreLimits(1_000_000, 16, 10_000, 1));
        String cacheOutput = capture(() -> DependencyManager.restore(cacheProject));
        require(cacheOutput.contains("aggregate cache-write limit"), "The aggregate cache-write limit was not enforced.");
        require(!Files.exists(cacheProject.resolve("jnew.lock")), "A cache-limited restore published an incomplete lockfile.");
        DependencyManager.configureForTests(cache, repository.address());
    }

    private static void checkOfflineAndMissingCacheErrors(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency dependency = new Dependency("org.example", "offline", "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        repository.addJar(dependency, emptyJar());
        Path project = project(workspace, "offline");
        Files.writeString(project.resolve("src").resolve("Main.java"),
                "public class Main { public static void main(String[] args) { } }\n", StandardCharsets.UTF_8);
        writeProjectConfig(project, Map.of(dependency.key(), dependency.version()));
        repository.offline(true);
        String restoreOutput = capture(() -> DependencyManager.restore(project));
        require(restoreOutput.contains("HTTP 503"), "Offline restore did not report a clear network error.");
        repository.offline(false);
        require(DependencyManager.restore(project) == 0, "Could not restore the offline test dependency after the repository returned.");

        Path jar = cache.resolve("artifacts").resolve(dependency.cacheRelativePath("jar"));
        Files.delete(jar);
        repository.offline(true);
        String buildOutput = capture(() -> ProjectBuilder.build(project));
        require(buildOutput.contains("Run 'jnew restore'"), "Build did not explain how to restore a missing cached dependency.");
        String missingRestore = capture(() -> DependencyManager.restore(project));
        require(missingRestore.contains("HTTP 503"), "Offline cache repair did not report the network failure clearly.");
        repository.offline(false);
        require(DependencyManager.restore(project) == 0, "Could not repair the missing cache entry.");
    }

    private static void checkLockConsistency(Path workspace, TestRepository repository) throws Exception {
        Dependency original = new Dependency("org.example", "app-api", "1.0");
        Dependency changed = new Dependency("org.example", "app-api", "1.1");
        repository.addPom(changed, pom(changed, ""));
        repository.addJar(changed, emptyJar());
        Path project = project(workspace, "lock-consistency");
        Files.writeString(project.resolve("src").resolve("Main.java"),
                "public class Main { public static void main(String[] args) { } }\n", StandardCharsets.UTF_8);
        writeProjectConfig(project, Map.of(original.key(), original.version()));
        require(DependencyManager.restore(project) == 0, "Could not prepare lock consistency test.");
        writeProjectConfig(project, Map.of(changed.key(), changed.version()));
        String output = capture(() -> CommandParser.execute(new String[]{"build"}, project));
        require(output.contains("jnew.lock does not match jnew.json"), "Build did not detect a config/lockfile mismatch.");
        require(CommandParser.execute(new String[]{"restore"}, project) == 0, "Restore did not update a changed fixed-version lock root.");
        require(stagedClassPathSize(project) == 1, "Updated lockfile did not contain the new direct dependency version.");
    }

    private static void checkDeterministicLockSerialization(Path workspace) throws Exception {
        Map<String, Object> first = deterministicLockObject(false);
        Map<String, Object> second = deterministicLockObject(true);
        Path firstFile = workspace.resolve("deterministic-first.lock");
        Path secondFile = workspace.resolve("deterministic-second.lock");
        ProjectConfiguration.write(firstFile, first, "jnew.lock");
        ProjectConfiguration.write(secondFile, second, "jnew.lock");
        byte[] firstBytes = Files.readAllBytes(firstFile);
        byte[] secondBytes = Files.readAllBytes(secondFile);
        require(Arrays.equals(firstBytes, secondBytes), "Equivalent lock data serialized to different bytes.");
        require(firstBytes.length > 0 && firstBytes[firstBytes.length - 1] == '\n'
                        && new String(firstBytes, StandardCharsets.UTF_8).indexOf('\r') < 0,
                "Lockfile serialization did not use fixed LF line endings.");
    }

    private static Map<String, Object> deterministicLockObject(boolean reverse) {
        Map<String, Object> rootOne = new LinkedHashMap<>();
        Map<String, Object> rootTwo = new LinkedHashMap<>();
        rootOne.put("version", "1.0");
        rootOne.put("artifacts", List.of("org.example:a:1.0", "org.example:b:1.0"));
        rootTwo.put("version", "2.0");
        rootTwo.put("artifacts", List.of("org.example:c:2.0"));
        Map<String, Object> roots = new LinkedHashMap<>();
        if (reverse) {
            roots.put("org.example:z", rootTwo);
            roots.put("org.example:a", rootOne);
        } else {
            roots.put("org.example:a", rootOne);
            roots.put("org.example:z", rootTwo);
        }
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (reverse) {
            artifacts.put("org.example:c:2.0", "c".repeat(64));
            artifacts.put("org.example:b:1.0", "b".repeat(64));
            artifacts.put("org.example:a:1.0", "a".repeat(64));
        } else {
            artifacts.put("org.example:a:1.0", "a".repeat(64));
            artifacts.put("org.example:b:1.0", "b".repeat(64));
            artifacts.put("org.example:c:2.0", "c".repeat(64));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        if (reverse) {
            result.put("artifacts", artifacts);
            result.put("roots", roots);
            result.put("formatVersion", java.math.BigDecimal.ONE);
        } else {
            result.put("formatVersion", java.math.BigDecimal.ONE);
            result.put("roots", roots);
            result.put("artifacts", artifacts);
        }
        return result;
    }

    private static void checkUnsafeCacheDirectories(Path workspace, TestRepository repository) throws Exception {
        Dependency dependency = new Dependency("org.example", "unsafe-cache", "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        Path cache = workspace.resolve("cache");
        if (Files.getFileAttributeView(workspace, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> writable = EnumSet.allOf(PosixFilePermission.class);
            Set<PosixFilePermission> privatePermissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

            Path project = project(workspace, "unsafe-cache-root");
            writeProjectConfig(project, Map.of(dependency.key(), dependency.version()));
            Path unsafeRoot = workspace.resolve("unsafe-cache-root-dir");
            Files.createDirectories(unsafeRoot);
            Files.setPosixFilePermissions(unsafeRoot, writable);
            try {
                DependencyManager.configureForTests(unsafeRoot, repository.address());
                String output = capture(() -> DependencyManager.restore(project));
                require(output.contains("group- or world-writable"), "A group/world-writable cache root was not rejected.");
                require(!Files.exists(project.resolve("jnew.lock")), "Unsafe cache-root rejection published a lockfile.");
            } finally {
                Files.setPosixFilePermissions(unsafeRoot, privatePermissions);
                DependencyManager.configureForTests(cache, repository.address());
            }

            Path ancestorProject = project(workspace, "unsafe-cache-ancestor");
            writeProjectConfig(ancestorProject, Map.of(dependency.key(), dependency.version()));
            Path unsafeAncestor = workspace.resolve("unsafe-cache-ancestor-dir");
            Files.createDirectories(unsafeAncestor);
            Files.setPosixFilePermissions(unsafeAncestor, writable);
            try {
                DependencyManager.configureForTests(unsafeAncestor.resolve("cache"), repository.address());
                String output = capture(() -> DependencyManager.restore(ancestorProject));
                require(output.contains("unsafe writable ancestor"), "A shared writable cache ancestor was not rejected.");
                require(!Files.exists(ancestorProject.resolve("jnew.lock")), "Unsafe cache-ancestor rejection published a lockfile.");
            } finally {
                Files.setPosixFilePermissions(unsafeAncestor, privatePermissions);
                DependencyManager.configureForTests(cache, repository.address());
            }
        } else {
            System.out.println("POSIX cache permission checks skipped: the filesystem does not expose POSIX attributes.");
        }
        if (isWindows()) checkWindowsCacheSecurity(workspace, repository, cache);
        else System.out.println("Windows cache ACL/reparse-point checks skipped: the operating system is not Windows.");
    }

    private static void checkWindowsCacheSecurity(Path workspace, TestRepository repository, Path cache) throws Exception {
        Dependency dependency = new Dependency("org.example", "windows-cache-security", "1.0");
        repository.addPom(dependency, pom(dependency, ""));
        repository.addJar(dependency, emptyJar());
        Path aclProject = project(workspace, "windows-acl-rejection");
        writeProjectConfig(aclProject, Map.of(dependency.key(), dependency.version()));

        Path aclAncestor = workspace.resolve("windows-acl-ancestor");
        Files.createDirectories(aclAncestor);
        AclFileAttributeView ancestorView = Files.getFileAttributeView(aclAncestor, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        require(ancestorView != null, "Windows ACL capability is unavailable; the cache ACL regression cannot safely be skipped.");
        var principals = aclAncestor.getFileSystem().getUserPrincipalLookupService();
        var everyone = principals.lookupPrincipalByName("Everyone");
        List<AclEntry> originalAcl = List.copyOf(ancestorView.getAcl());
        AclEntry untrustedWrite = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(EnumSet.of(AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA,
                        AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD,
                        AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER))
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build();
        try {
            List<AclEntry> unsafeAcl = new java.util.ArrayList<>(originalAcl);
            unsafeAcl.add(untrustedWrite);
            ancestorView.setAcl(unsafeAcl);
            Path inheritedCache = Files.createDirectory(aclAncestor.resolve("cache"));
            AclFileAttributeView inheritedView = Files.getFileAttributeView(inheritedCache, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            require(inheritedView != null && inheritedView.getAcl().stream().anyMatch(entry -> entry.principal().getName().equalsIgnoreCase(everyone.getName())
                            && entry.flags().contains(AclEntryFlag.DIRECTORY_INHERIT)
                            && entry.permissions().contains(AclEntryPermission.WRITE_DATA)),
                    "The test cache directory did not inherit the deliberately permissive Windows ACL entry.");
            DependencyManager.configureForTests(inheritedCache, repository.address());
            String aclOutput = capture(() -> DependencyManager.restore(aclProject));
            require(aclOutput.contains("Windows dependency cache ACL grants") && aclOutput.contains("untrusted principal"),
                    "A permissive inherited Windows cache ACL was not rejected.");
            require(!Files.exists(aclProject.resolve("jnew.lock")), "Windows ACL rejection published a lockfile.");
        } finally {
            ancestorView.setAcl(originalAcl);
            DependencyManager.configureForTests(cache, repository.address());
        }

        Path reparseTarget = Files.createDirectory(workspace.resolve("windows-reparse-target"));
        Path reparseCache = workspace.resolve("windows-reparse-cache");
        String command = "mklink /J \"" + reparseCache + "\" \"" + reparseTarget + "\"";
        Process junction = new ProcessBuilder("cmd.exe", "/c", command).start();
        String junctionOutput = new String(junction.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        require(junction.waitFor() == 0, "Could not create the Windows junction regression fixture: " + junctionOutput);
        Path reparseProject = project(workspace, "windows-reparse-rejection");
        writeProjectConfig(reparseProject, Map.of(dependency.key(), dependency.version()));
        try {
            DependencyManager.configureForTests(reparseCache, repository.address());
            String reparseOutput = capture(() -> DependencyManager.restore(reparseProject));
            require(reparseOutput.contains("filesystem reparse point"), "A Windows cache junction/reparse point was not rejected.");
            require(!Files.exists(reparseProject.resolve("jnew.lock")), "Reparse-point rejection published a lockfile.");
        } finally {
            DependencyManager.configureForTests(cache, repository.address());
            Files.deleteIfExists(reparseCache);
        }
        System.out.println("Windows cache ACL and junction rejection checks passed.");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    private static void checkProjectsWithoutDependencies(Path workspace) throws Exception {
        Path project = project(workspace, "no-dependencies");
        Files.writeString(project.resolve("src").resolve("Main.java"),
                "public class Main { public static void main(String[] args) { } }\n", StandardCharsets.UTF_8);
        require(stagedClassPathIsEmpty(project), "A project without dependencies received a dependency classpath.");
        require(CommandParser.execute(new String[]{"build"}, project) == 0, "A project without dependencies no longer builds.");
        require(CommandParser.execute(new String[]{"run", "--main", "Main"}, project) == 0, "A project without dependencies no longer runs.");
    }

    private static int stagedClassPathSize(Path project) throws IOException {
        DependencyManager.StagedClassPath classPath = DependencyManager.classPathForBuild(project);
        try {
            return classPath.size();
        } finally {
            closeStagedClassPathForTest(classPath);
        }
    }

    private static boolean stagedClassPathIsEmpty(Path project) throws IOException {
        DependencyManager.StagedClassPath classPath = DependencyManager.classPathForBuild(project);
        try {
            return classPath.isEmpty();
        } finally {
            closeStagedClassPathForTest(classPath);
        }
    }

    private static void closeStagedClassPathForTest(DependencyManager.StagedClassPath classPath) throws IOException {
        Path staging = classPath.paths().isEmpty() ? null : classPath.paths().get(0).getParent();
        try {
            classPath.close();
        } catch (IOException e) {
            if (!e.getMessage().contains("Safe handle-relative staging cleanup is unavailable")
                    && !e.getMessage().contains("reliable filesystem file key")) throw e;
        }
        if (staging != null && Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) deleteTree(staging);
    }

    private static boolean safeStagingCleanupAvailable(Path stagingParent) throws IOException {
        Path probe = Files.createTempDirectory(stagingParent, ".jnew-cleanup-capability-");
        try {
            boolean reliableFileKey = Files.readAttributes(probe, java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).fileKey() != null;
            return reliableFileKey && secureDirectoryStreamAvailable(stagingParent);
        } finally {
            deleteTree(probe);
        }
    }

    private static boolean secureDirectoryStreamAvailable(Path parent) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            return stream instanceof SecureDirectoryStream<?>;
        }
    }

    private static void verifyStagingAfterOperation(Path cache, String message) throws IOException {
        List<Path> remaining = stagingDirectories(cache);
        if (safeStagingCleanupAvailable(cache)) require(remaining.isEmpty(), message);
        else require(!remaining.isEmpty(), message);
        deleteStagingDirectories(cache);
    }

    private static void checkPlatformClassPathSeparator() {
        String actual = DependencyManager.classPathString(Path.of("classes"), List.of(Path.of("one.jar"), Path.of("two.jar")));
        String expected = String.join(java.io.File.pathSeparator, "classes", "one.jar", "two.jar");
        require(actual.equals(expected), "Dependency classpath did not use the platform path separator.");
        boolean rejectedDelimiterPath = false;
        try {
            DependencyManager.classPathString(Path.of("unsafe" + java.io.File.pathSeparatorChar + "classes"), List.of());
        } catch (IllegalArgumentException expectedFailure) {
            rejectedDelimiterPath = expectedFailure.getMessage().contains("platform classpath separator");
        }
        require(rejectedDelimiterPath, "A path containing the platform classpath delimiter was silently split into extra entries.");
    }

    private static Path project(Path workspace, String name) throws IOException {
        Path project = workspace.resolve(name);
        Files.createDirectories(project.resolve("src"));
        return project;
    }

    private static void writeProjectConfig(Path project, Map<String, String> dependencies) throws IOException {
        ProjectConfiguration.write(project.resolve("jnew.json"), Map.of("name", "Regression", "dependencies", new TreeMap<>(dependencies)), "jnew.json");
    }

    private static String pom(Dependency dependency, String dependencies) {
        return "<project><modelVersion>4.0.0</modelVersion><groupId>" + dependency.groupId() + "</groupId><artifactId>"
                + dependency.artifactId() + "</artifactId><version>" + dependency.version() + "</version><dependencies>"
                + dependencies + "</dependencies></project>";
    }

    private static String dependencyXml(Dependency dependency, String scope, String optional) {
        return "<dependency><groupId>" + dependency.groupId() + "</groupId><artifactId>" + dependency.artifactId()
                + "</artifactId><version>" + dependency.version() + "</version><scope>" + scope + "</scope>" + optional + "</dependency>";
    }

    private static byte[] jarWithGreeting(Path workspace) throws Exception {
        Path source = workspace.resolve("helper-source").resolve("example").resolve("Greeting.java");
        Path classes = workspace.resolve("helper-classes");
        Files.createDirectories(source.getParent());
        Files.createDirectories(classes);
        Files.writeString(source, "package example; public final class Greeting { public static String value() { return \"from-transitive\"; } }\n",
                StandardCharsets.UTF_8);
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", "-d", classes.toString(), source.toString());
        require(result == 0, "Could not compile the test dependency class.");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes); var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = classes.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                jar.putNextEntry(new JarEntry(name));
                Files.copy(file, jar);
                jar.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] emptyJar() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes)) { jar.finish(); }
        return bytes.toByteArray();
    }

    private static byte[] jarWithZip64CentralDirectoryExtra() throws IOException {
        return jarWithCentralDirectoryExtra(new byte[]{1, 0, 0, 0});
    }

    private static byte[] jarWithCentralDirectoryExtra(byte[] extra) throws IOException {
        byte[] original = jarWithEntry("entry.txt", new byte[]{1});
        ByteBuffer bytes = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN);
        int endRecord = original.length - 22;
        int centralOffset = bytes.getInt(endRecord + 16);
        int nameLength = Short.toUnsignedInt(bytes.getShort(centralOffset + 28));
        int extraLengthOffset = centralOffset + 30;
        int insertionOffset = centralOffset + 46 + nameLength;
        byte[] result = new byte[original.length + extra.length];
        System.arraycopy(original, 0, result, 0, insertionOffset);
        System.arraycopy(extra, 0, result, insertionOffset, extra.length);
        System.arraycopy(original, insertionOffset, result, insertionOffset + extra.length, original.length - insertionOffset);
        ByteBuffer updated = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN);
        updated.putShort(extraLengthOffset, (short) extra.length);
        int updatedEndRecord = result.length - 22;
        updated.putInt(updatedEndRecord + 12, bytes.getInt(endRecord + 12) + extra.length);
        return result;
    }

    private static byte[] jarWithManifestClassPath(String classPath) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes, manifest)) { jar.finish(); }
        return bytes.toByteArray();
    }

    private static byte[] jarWithEntry(String name, byte[] content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (JarOutputStream jar = new JarOutputStream(bytes)) {
            jar.putNextEntry(new JarEntry(name));
            jar.write(content);
            jar.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static byte[] jarWithExpandedEntry(long size) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] block = new byte[16_384];
        try (JarOutputStream jar = new JarOutputStream(bytes)) {
            jar.putNextEntry(new JarEntry("large-resource.bin"));
            long remaining = size;
            while (remaining > 0) {
                int count = (int) Math.min(block.length, remaining);
                jar.write(block, 0, count);
                remaining -= count;
            }
            jar.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static String capture(ThrowingIntSupplier action) throws Exception {
        java.io.PrintStream originalOut = System.out;
        java.io.PrintStream originalErr = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (java.io.PrintStream capture = new java.io.PrintStream(output, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            System.setErr(capture);
            action.run();
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static void require(boolean condition, String message) {
        assertionCount.incrementAndGet();
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    @FunctionalInterface
    private interface ThrowingIntSupplier { int run() throws Exception; }

    private static final class TestRepository implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final Map<String, byte[]> files = new ConcurrentHashMap<>();
        private final Map<String, ResponseBody> specialResponses = new ConcurrentHashMap<>();
        private final Map<String, String> redirects = new ConcurrentHashMap<>();
        private final Map<String, BlockingResponse> blockedResponses = new ConcurrentHashMap<>();
        private final Map<String, StreamingResponse> streamingResponses = new ConcurrentHashMap<>();
        private final Map<String, RequestBarrier> requestBarriers = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
        private final java.util.Set<String> invalidChecksums = ConcurrentHashMap.newKeySet();
        private final java.util.Set<String> missingChecksums = ConcurrentHashMap.newKeySet();
        private final Map<String, Integer> delays = new ConcurrentHashMap<>();
        private final AtomicBoolean offline = new AtomicBoolean();

        TestRepository() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        }

        URI address() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"); }

        void addPom(Dependency dependency, String pom) {
            files.put(dependency.repositoryPath("pom"), pom.getBytes(StandardCharsets.UTF_8));
        }

        void addJar(Dependency dependency, byte[] jar) { files.put(dependency.repositoryPath("jar"), jar); }
        void addRaw(String path, byte[] bytes) { files.put(path, bytes); }
        void redirect(String path, String location) { redirects.put(path, location); }
        void truncated(String path, byte[] body, long declaredLength) { specialResponses.put(path, new ResponseBody(200, body, declaredLength)); }
        void block(String path, CountDownLatch started, CountDownLatch release) {
            blockedResponses.put(path, new BlockingResponse(started, release));
        }
        void blockAfterPrefix(String path, byte[] body, int prefixBytes, CountDownLatch started, CountDownLatch release) {
            if (prefixBytes <= 0 || prefixBytes >= body.length) throw new IllegalArgumentException("The streamed prefix must be non-empty and shorter than the body.");
            streamingResponses.put(path, new StreamingResponse(body, prefixBytes, started, release));
        }
        void barrier(String path, int requestCount, CountDownLatch reached, CountDownLatch release) {
            requestBarriers.put(path, new RequestBarrier(new AtomicInteger(requestCount), reached, release));
        }
        void removeBarrier(String path) { requestBarriers.remove(path); }
        void badChecksum(String path) { invalidChecksums.add(path); }
        void noChecksum(String path) { missingChecksums.add(path); }
        void delay(String path, int milliseconds) { delays.put(path, milliseconds); }
        void offline(boolean value) { offline.set(value); }
        int count(String path) { return requests.getOrDefault(path, new AtomicInteger()).get(); }
        int totalRequests() { return requests.values().stream().mapToInt(AtomicInteger::get).sum(); }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/")) path = path.substring(1);
            requests.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
            Integer delay = delays.remove(path);
            if (delay != null) {
                try { Thread.sleep(delay); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Local repository fixture was interrupted.", e);
                }
            }
            BlockingResponse blocked = blockedResponses.get(path);
            if (blocked != null) {
                blocked.started().countDown();
                try {
                    if (!blocked.release().await(20, TimeUnit.SECONDS)) {
                        respond(exchange, 504, new byte[0]);
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Local repository fixture was interrupted.", e);
                }
            }
            RequestBarrier barrier = requestBarriers.get(path);
            if (barrier != null) {
                if (barrier.remaining().decrementAndGet() <= 0) barrier.reached().countDown();
                try {
                    if (!barrier.reached().await(20, TimeUnit.SECONDS)
                            || !barrier.release().await(20, TimeUnit.SECONDS)) {
                        respond(exchange, 504, new byte[0]);
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Local repository concurrency barrier was interrupted.", e);
                }
            }
            StreamingResponse streaming = streamingResponses.get(path);
            if (streaming != null) {
                try {
                    exchange.sendResponseHeaders(200, streaming.body().length);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(streaming.body(), 0, streaming.prefixBytes());
                        output.flush();
                        streaming.started().countDown();
                        if (!streaming.release().await(20, TimeUnit.SECONDS)) return;
                        output.write(streaming.body(), streaming.prefixBytes(), streaming.body().length - streaming.prefixBytes());
                    }
                } catch (IOException ignored) {
                    // Closing a client-interrupted response is expected in this fixture.
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
                return;
            }
            String location = redirects.get(path);
            if (location != null) {
                exchange.getResponseHeaders().set("Location", location);
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (offline.get()) {
                respond(exchange, 503, "offline".getBytes(StandardCharsets.UTF_8));
                return;
            }
            ResponseBody special = specialResponses.get(path);
            if (special != null) {
                exchange.sendResponseHeaders(special.status(), special.declaredLength());
                try (OutputStream output = exchange.getResponseBody()) { output.write(special.body()); }
                catch (IOException ignored) { /* A truncated fixture intentionally closes before its declared length. */ }
                finally { exchange.close(); }
                return;
            }
            if (path.endsWith(".sha256")) {
                String artifactPath = path.substring(0, path.length() - ".sha256".length());
                byte[] artifact = files.get(artifactPath);
                if (artifact == null || missingChecksums.contains(artifactPath)) {
                    respond(exchange, 404, new byte[0]);
                    return;
                }
                String checksum = invalidChecksums.contains(artifactPath) ? "0".repeat(64) : hash(artifact);
                respond(exchange, 200, (checksum + "\n").getBytes(StandardCharsets.US_ASCII));
                return;
            }
            byte[] content = files.get(path);
            if (content == null) respond(exchange, 404, new byte[0]);
            else respond(exchange, 200, content);
        }

        private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream output = exchange.getResponseBody()) { output.write(body); }
        }

        private static String hash(byte[] bytes) {
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }

        @Override public void close() {
            server.stop(0);
            executor.shutdownNow();
        }

        private record ResponseBody(int status, byte[] body, long declaredLength) { }
        private record BlockingResponse(CountDownLatch started, CountDownLatch release) { }
        private record StreamingResponse(byte[] body, int prefixBytes, CountDownLatch started, CountDownLatch release) { }
        private record RequestBarrier(AtomicInteger remaining, CountDownLatch reached, CountDownLatch release) { }
    }
}