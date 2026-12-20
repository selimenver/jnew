import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.jar.JarFile;
import java.util.jar.JarEntry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Fixed-version Maven Central resolution, local caching, and project lockfile operations. */
final class DependencyManager {
    private static final String CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final int MAX_LOCK_BYTES = 64 * 1024;
    private static final int MAX_ARTIFACTS = 256;
    private static final int MAX_DEPENDENCY_DEPTH = 32;
    private static final int MAX_RESOLUTION_STEPS = 2_048;
    private static final int MAX_MANAGED_DEPENDENCIES = 10_000;
    private static final long MAX_JAR_BYTES = 256L * 1024 * 1024;
    private static final int MAX_POM_BYTES = 4 * 1024 * 1024;
    private static final int MAX_POM_ELEMENT_DEPTH = 128;
    private static final int MAX_POM_ELEMENTS = 50_000;
    private static final int MAX_POM_ATTRIBUTES_PER_ELEMENT = 64;
    private static final int MAX_POM_NAME_CHARS = 1_024;
    private static final long MAX_POM_TEXT_CHARS = 4L * 1024 * 1024;
    private static final int MAX_CACHE_CHECKSUM_BYTES = 128;
    private static final int MAX_JAR_ENTRIES = 60_000;
    private static final int MAX_JAR_CENTRAL_DIRECTORY_BYTES = 32 * 1024 * 1024;
    private static final int MAX_JAR_ENTRY_NAME_CHARS = 4_096;
    private static final long MAX_JAR_ENTRY_EXPANDED_BYTES = 128L * 1024 * 1024;
    private static final long MAX_JAR_TOTAL_EXPANDED_BYTES = 512L * 1024 * 1024;
    private static final long MAX_RESTORE_EXPANDED_JAR_BYTES = 1024L * 1024 * 1024;
    private static final long MAX_CLASS_PATH_EXPANDED_JAR_BYTES = 1024L * 1024 * 1024;
    private static final RestoreLimits DEFAULT_RESTORE_LIMITS = new RestoreLimits(
            1024L * 1024 * 1024, 2_048, 5 * 60 * 1_000L, 1024L * 1024 * 1024);
    private static final Pattern SHA256 = Pattern.compile("(?i)^[0-9a-f]{64}$");
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]+)}");
    private static final String AMBIGUOUS_PROPERTY = "\u0000";
    private static final String UNSUPPORTED_MANAGED_ENTRY = "\u0001";
    private static Path testCacheRoot;
    private static URI testRepository;
    private static RestoreLimits testRestoreLimits;
    private static volatile String lastPublicationMode = "not exercised";
    private static final Object CACHE_PUBLICATION_MUTEX = new Object();
    private static final ThreadLocal<StagingCleanupUnavailableHook> stagingCleanupUnavailableHookForTests = new ThreadLocal<>();

    private DependencyManager() { }

    static void configureForTests(Path cacheRoot, URI repository) {
        configureForTests(cacheRoot, repository, null);
    }

    static void configureForTests(Path cacheRoot, URI repository, RestoreLimits limits) {
        testCacheRoot = cacheRoot;
        testRepository = repository;
        testRestoreLimits = limits;
    }

    static void setStagingCleanupUnavailableHookForTests(StagingCleanupUnavailableHook hook) {
        if (hook == null) stagingCleanupUnavailableHookForTests.remove();
        else stagingCleanupUnavailableHookForTests.set(hook);
    }

    static int add(Path projectRoot, String rawCoordinate) {
        Dependency dependency;
        try {
            dependency = Dependency.parse(rawCoordinate);
        } catch (IOException e) {
            return CommandParser.error(e.getMessage(), "Use 'jnew add <group:artifact:fixed-version>'.");
        }
        Path configPath = projectRoot.resolve("jnew.json");
        boolean hadConfig = Files.exists(configPath, LinkOption.NOFOLLOW_LINKS);
        Map<String, Object> config;
        Map<String, String> oldDependencies;
        try {
            config = ProjectConfiguration.read(configPath);
            oldDependencies = dependencies(config);
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not read project dependencies: " + e.getMessage(), null);
        }
        String oldVersion = oldDependencies.get(dependency.key());
        if (dependency.version().equals(oldVersion)) {
            System.out.println("Dependency is already declared: " + dependency.coordinate());
            return restore(projectRoot);
        }
        oldDependencies.put(dependency.key(), dependency.version());
        config.put("dependencies", oldDependencies);
        try {
            ProjectConfiguration.write(configPath, config, "jnew.json");
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not update jnew.json: " + e.getMessage(), null);
        }
        int result = restore(projectRoot);
        if (result != 0) {
            try {
                if (hadConfig) ProjectConfiguration.write(configPath, configWithoutDependency(configPath, dependency.key(), oldVersion), "jnew.json");
                else Files.deleteIfExists(configPath);
            } catch (IOException | SecurityException rollbackError) {
                System.err.println("Warning: could not roll back jnew.json after dependency restoration failed: " + rollbackError.getMessage());
            }
            return result;
        }
        System.out.println("Added dependency " + dependency.coordinate() + ".");
        return 0;
    }

    private static Map<String, Object> configWithoutDependency(Path configPath, String key, String oldVersion) throws IOException {
        Map<String, Object> config = ProjectConfiguration.read(configPath);
        Map<String, String> values = dependencies(config);
        if (oldVersion == null) values.remove(key);
        else values.put(key, oldVersion);
        config.put("dependencies", values);
        return config;
    }

    static int remove(Path projectRoot, String rawKey) {
        String key;
        try {
            key = Dependency.parseKey(rawKey);
        } catch (IOException e) {
            return CommandParser.error(e.getMessage(), "Use 'jnew remove <group:artifact>'.");
        }
        Path configPath = projectRoot.resolve("jnew.json");
        Map<String, Object> config;
        Map<String, String> current;
        try {
            config = ProjectConfiguration.read(configPath);
            current = dependencies(config);
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not read project dependencies: " + e.getMessage(), null);
        }
        if (!current.containsKey(key)) return CommandParser.error("Dependency is not declared: " + key, null);

        Path lockPath = projectRoot.resolve("jnew.lock");
        LockData lock = null;
        try {
            lock = readLockIfPresent(lockPath);
            if (lock != null && !lock.matches(current)) {
                return CommandParser.error("jnew.lock does not match jnew.json.", "Run 'jnew restore' before removing a dependency.");
            }
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not read jnew.lock: " + e.getMessage(), null);
        }

        Map<String, String> previous = new LinkedHashMap<>(current);
        current.remove(key);
        config.put("dependencies", current);
        try {
            ProjectConfiguration.write(configPath, config, "jnew.json");
            if (lock != null) writeLock(lockPath, lock.withoutRoot(key));
        } catch (IOException | SecurityException e) {
            try {
                config.put("dependencies", previous);
                ProjectConfiguration.write(configPath, config, "jnew.json");
            } catch (IOException | SecurityException rollbackError) {
                System.err.println("Warning: could not roll back jnew.json after removing the dependency failed: " + rollbackError.getMessage());
            }
            return CommandParser.error("Could not remove dependency: " + e.getMessage(), null);
        }
        System.out.println("Removed dependency " + key + ".");
        return 0;
    }

    static int list(Path projectRoot) {
        try {
            Map<String, String> dependencies = dependencies(ProjectConfiguration.read(projectRoot.resolve("jnew.json")));
            if (dependencies.isEmpty()) {
                System.out.println("No dependencies are declared.");
                return 0;
            }
            for (Map.Entry<String, String> entry : dependencies.entrySet()) {
                System.out.println(entry.getKey() + ":" + entry.getValue());
            }
            return 0;
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not list project dependencies: " + e.getMessage(), null);
        }
    }

    static int restore(Path projectRoot) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path configPath = root.resolve("jnew.json");
        Path lockPath = root.resolve("jnew.lock");
        RestoreOperation operation = new RestoreOperation(testRestoreLimits == null ? DEFAULT_RESTORE_LIMITS : testRestoreLimits);
        try {
            operation.check();
            Map<String, String> direct = dependencies(ProjectConfiguration.read(configPath));
            LockData existing = readLockIfPresent(lockPath);
            if (existing != null && existing.matches(direct)) {
                List<Path> jars = ensureLockedArtifacts(existing, operation);
                operation.check();
                System.out.println("Dependencies restored and verified (" + jars.size() + " artifact(s)).");
                return 0;
            }

            ResolvedGraph graph = resolve(direct, operation);
            Map<String, String> hashes = new TreeMap<>();
            for (String coordinate : graph.artifacts().keySet()) {
                operation.check();
                Dependency artifact = parseFullCoordinate(coordinate);
                hashes.put(coordinate, downloadArtifact(artifact, null, operation));
            }
            operation.check();
            LockData lock = new LockData(graph.roots(), hashes);
            operation.check();
            writeLock(lockPath, lock);
            System.out.println("Dependencies restored and locked (" + hashes.size() + " artifact(s)).");
            return 0;
        } catch (IOException | SecurityException e) {
            return CommandParser.error("Could not restore dependencies: " + e.getMessage(),
                    "Check the dependency coordinates and Maven Central network access, then run 'jnew restore' again.");
        }
    }

    static StagedClassPath classPathForBuild(Path projectRoot) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Map<String, String> direct = dependencies(ProjectConfiguration.read(root.resolve("jnew.json")));
        if (direct.isEmpty()) return new StagedClassPath(null, List.of(), List.of());
        LockData lock = readLockIfPresent(root.resolve("jnew.lock"));
        if (lock == null) throw new IOException("Dependencies are declared but jnew.lock is missing. Run 'jnew restore' first.");
        if (!lock.matches(direct)) throw new IOException("jnew.lock does not match jnew.json. Run 'jnew restore' to update it.");
        Path stagingDirectory = null;
        StagingIdentity stagingIdentity = null;
        List<Path> stagedJars = new ArrayList<>();
        List<String> stagedHashes = new ArrayList<>();
        JarExpansionBudget jarBudget = new JarExpansionBudget(MAX_CLASS_PATH_EXPANDED_JAR_BYTES,
                "Project dependency classpath exceeds the aggregate JAR expansion limit of "
                        + MAX_CLASS_PATH_EXPANDED_JAR_BYTES + " bytes.");
        try {
            Path cache = cacheRoot();
            ensureCacheDirectory(cache);
            stagingDirectory = Files.createTempDirectory(cache, ".jnew-classpath-");
            ensureDirectory(stagingDirectory, true);
            stagingIdentity = stagingDirectoryIdentity(stagingDirectory);
            int index = 0;
            for (Map.Entry<String, String> entry : lock.hashes().entrySet()) {
                Dependency dependency = parseFullCoordinate(entry.getKey());
                Path cached = artifactPath(dependency);
                ensureCacheDirectory(cached.getParent());
                if (!cachedFileMatches(cached, MAX_JAR_BYTES, entry.getValue())) {
                    throw new IOException("Required dependency '" + dependency.coordinate()
                            + "' is missing or failed SHA-256 verification in the jnew cache. Run 'jnew restore' (network access may be required).");
                }
                Path staged = stagingDirectory.resolve("dependency-" + index++ + ".jar");
                stagedJars.add(staged);
                copyVerifiedJar(cached, staged, dependency.coordinate(), entry.getValue(), jarBudget);
                stagedHashes.add(entry.getValue());
            }
            return new StagedClassPath(stagingDirectory, stagedJars, stagedHashes, stagingIdentity);
        } catch (IOException | RuntimeException e) {
            try { deleteStagedClassPath(stagingDirectory, stagedJars, stagingIdentity); }
            catch (IOException cleanupError) { e.addSuppressed(cleanupError); }
            throw e;
        }
    }

    static String publicationModeForTests() { return lastPublicationMode; }

    static String classPathString(Path classes, Collection<Path> dependencies) {
        List<String> entries = new ArrayList<>();
        entries.add(classPathEntry(classes));
        for (Path dependency : dependencies) entries.add(classPathEntry(dependency));
        return String.join(java.io.File.pathSeparator, entries);
    }

    private static String classPathEntry(Path path) {
        String value = path.toString();
        if (value.indexOf(java.io.File.pathSeparatorChar) >= 0) {
            throw new IllegalArgumentException("Path contains the platform classpath separator '"
                    + java.io.File.pathSeparatorChar + "' and cannot be passed safely to javac or java: " + path);
        }
        return value;
    }

    private static Map<String, String> dependencies(Map<String, Object> config) throws IOException {
        Object raw = config.get("dependencies");
        if (raw == null && !config.containsKey("dependencies")) return new TreeMap<>();
        if (!(raw instanceof Map<?, ?> object)) throw new IOException("jnew.json dependencies must be an object of group:artifact keys and fixed version strings.");
        Map<String, String> result = new TreeMap<>();
        for (Map.Entry<?, ?> entry : object.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String version)) {
                throw new IOException("Every jnew.json dependency must have a group:artifact key and a fixed version string.");
            }
            Dependency dependency = Dependency.fromKeyAndVersion(key, version);
            result.put(dependency.key(), dependency.version());
        }
        if (result.size() > MAX_ARTIFACTS) throw new IOException("The project declares more than " + MAX_ARTIFACTS + " direct dependencies.");
        return result;
    }

    private static ResolvedGraph resolve(Map<String, String> direct, RestoreOperation operation) throws IOException {
        Map<String, String> versions = new TreeMap<>();
        Map<String, String> directVersions = new TreeMap<>(direct);
        Map<String, LockedRoot> roots = new TreeMap<>();
        int[] resolutionSteps = {0};
        versions.putAll(directVersions);
        for (Map.Entry<String, String> root : direct.entrySet()) {
            Dependency dependency = Dependency.fromKeyAndVersion(root.getKey(), root.getValue());
            Set<String> visited = new LinkedHashSet<>();
            Set<String> closure = new LinkedHashSet<>();
            collect(dependency, Set.of(), Set.of(), visited, closure, versions, directVersions, 0, resolutionSteps, operation);
            List<String> artifacts = closure.stream().sorted().toList();
            roots.put(root.getKey(), new LockedRoot(root.getValue(), artifacts));
        }
        Map<String, String> artifacts = new TreeMap<>();
        for (Map.Entry<String, String> entry : versions.entrySet()) {
            Dependency dependency = Dependency.of(entry.getKey().substring(0, entry.getKey().indexOf(':')),
                    entry.getKey().substring(entry.getKey().indexOf(':') + 1), entry.getValue());
            artifacts.put(dependency.coordinate(), dependency.version());
        }
        return new ResolvedGraph(roots, artifacts);
    }

    private static void collect(Dependency dependency, Set<String> inheritedExclusions, Set<String> edgeExclusions,
                                Set<String> visited,
                                Set<String> closure, Map<String, String> versions, Map<String, String> directVersions,
                                int depth, int[] resolutionSteps,
                                RestoreOperation operation) throws IOException {
        operation.check();
        if (depth > MAX_DEPENDENCY_DEPTH) throw new IOException("Dependency graph exceeds the " + MAX_DEPENDENCY_DEPTH + " level limit.");
        if (isExcluded(inheritedExclusions, dependency)) return;
        if (++resolutionSteps[0] > MAX_RESOLUTION_STEPS) throw new IOException("Dependency graph exceeds the " + MAX_RESOLUTION_STEPS + " resolution-step limit.");
        String previousVersion = versions.putIfAbsent(dependency.key(), dependency.version());
        if (previousVersion != null && !previousVersion.equals(dependency.version())) {
            String directVersion = directVersions.get(dependency.key());
            if (directVersion == null || !directVersion.equals(previousVersion)) {
                throw new IOException("Conflicting fixed versions for " + dependency.key() + ": " + previousVersion + " and " + dependency.version()
                        + ". Pin one version directly in jnew.json to resolve this conflict.");
            }
            dependency = Dependency.of(dependency.groupId(), dependency.artifactId(), directVersion);
        }
        if (versions.size() > MAX_ARTIFACTS) throw new IOException("Resolved dependency graph exceeds " + MAX_ARTIFACTS + " artifacts.");
        closure.add(dependency.coordinate());
        String identity = dependency.coordinate() + "|" + String.join(",", inheritedExclusions.stream().sorted().toList())
                + "|" + String.join(",", edgeExclusions.stream().sorted().toList());
        if (!visited.add(identity)) return;
        if (edgeExclusions.contains("*:*")) return;
        Set<String> childExclusions = new LinkedHashSet<>(inheritedExclusions);
        childExclusions.addAll(edgeExclusions);
        for (PomDependency child : readPomDependencies(dependency, operation)) {
            collect(child.dependency(), childExclusions, child.exclusions(), visited, closure, versions,
                    directVersions, depth + 1, resolutionSteps, operation);
        }
    }

    private static boolean isExcluded(Set<String> exclusions, Dependency dependency) {
        for (String exclusion : exclusions) {
            int separator = exclusion.indexOf(':');
            String groupId = exclusion.substring(0, separator);
            String artifactId = exclusion.substring(separator + 1);
            if ((groupId.equals("*") || groupId.equals(dependency.groupId()))
                    && (artifactId.equals("*") || artifactId.equals(dependency.artifactId()))) return true;
        }
        return false;
    }

    private static List<PomDependency> readPomDependencies(Dependency dependency, RestoreOperation operation) throws IOException {
        String path = dependency.repositoryPath("pom");
        List<PomDependency> cachedDependencies = operation.resolvedDependencies.get(dependency.coordinate());
        if (cachedDependencies != null) return cachedDependencies;
        byte[] bytes = downloadVerifiedBytes(path, MAX_POM_BYTES, "POM for " + dependency.coordinate(), operation);
        try {
            operation.check();
            Element project = parsePomDocument(bytes, dependency.coordinate());
            validateUniqueChildren(project, "project in POM for " + dependency.coordinate());
            rejectProfileDependencies(project, dependency.coordinate());
            rejectUnsupportedPomFeatures(project, dependency.coordinate());
            String packaging = text(project, "packaging");
            if (!packaging.isEmpty() && !packaging.equals("jar") && !packaging.equals("bundle")) {
                throw new IOException("POM packaging '" + packaging + "' is not supported for dependency " + dependency.coordinate() + ".");
            }
            Element parent = child(project, "parent");
            String pomVersion = text(project, "version");
            if (pomVersion.isEmpty() && parent != null) pomVersion = text(parent, "version");
            String pomGroup = text(project, "groupId");
            if (pomGroup.isEmpty() && parent != null) pomGroup = text(parent, "groupId");
            if (pomGroup.isEmpty() || pomVersion.isEmpty()) {
                throw new IOException("Root POM is missing groupId or version and has no validated parent to inherit from.");
            }
            String pomArtifact = text(project, "artifactId");
            if (pomArtifact.isEmpty() || !pomArtifact.equals(dependency.artifactId())) {
                throw new IOException("POM artifactId '" + pomArtifact + "' does not match requested artifact " + dependency.artifactId() + ".");
            }
            if (!pomGroup.equals(dependency.groupId()) || !pomVersion.equals(dependency.version())) {
                throw new IOException("POM coordinates " + pomGroup + ":" + pomArtifact + ":" + pomVersion
                        + " do not match requested coordinates " + dependency.coordinate() + ".");
            }
            ParentMetadata inherited = parent == null ? ParentMetadata.empty()
                    : readParentMetadata(parent, dependency, operation, new LinkedHashSet<>(), new LinkedHashSet<>(), 0);
            Map<String, String> properties = new LinkedHashMap<>(inherited.properties());
            properties.putAll(readPomProperties(child(project, "properties")));
            if (parent != null) {
                properties.put("project.parent.groupId", text(parent, "groupId"));
                properties.put("project.parent.artifactId", text(parent, "artifactId"));
                properties.put("project.parent.version", text(parent, "version"));
            }
            properties.put("project.version", pomVersion);
            properties.put("pom.version", pomVersion);
            properties.put("project.groupId", pomGroup);
            properties.put("pom.groupId", pomGroup);
            properties.put("project.artifactId", dependency.artifactId());
            properties.put("pom.artifactId", dependency.artifactId());
            Map<String, String> managedVersions = resolveDependencyManagement(project, dependency, properties,
                    inherited.managedVersions(), operation, new LinkedHashSet<>(), 0);
            List<PomDependency> result = new ArrayList<>();
            Set<String> resolvedCoordinates = new LinkedHashSet<>();
            for (PomDependency inheritedDependency : inherited.dependencies()) {
                if (!resolvedCoordinates.add(inheritedDependency.dependency().coordinate())) {
                    throw new IOException("Duplicate inherited dependency " + inheritedDependency.dependency().coordinate()
                            + " in POM for " + dependency.coordinate() + ".");
                }
                result.add(inheritedDependency);
            }
            Element dependencies = child(project, "dependencies");
            if (dependencies == null) {
                List<PomDependency> immutableResult = List.copyOf(result);
                operation.resolvedDependencies.put(dependency.coordinate(), immutableResult);
                return immutableResult;
            }
            appendPomDependencies(dependencies, dependency, properties, managedVersions, result, resolvedCoordinates,
                    "POM for " + dependency.coordinate());
            List<PomDependency> immutableResult = List.copyOf(result);
            operation.resolvedDependencies.put(dependency.coordinate(), immutableResult);
            return immutableResult;
        } catch (IOException e) {
            throw new IOException("Malformed or unsupported POM for " + dependency.coordinate() + ": " + e.getMessage(), e);
        } catch (Exception e) {
            throw new IOException("Could not safely parse POM for " + dependency.coordinate() + ": " + e.getMessage(), e);
        }
    }

    private static void appendPomDependencies(Element dependencies, Dependency owner, Map<String, String> properties,
                                              Map<String, String> managedVersions, List<PomDependency> result,
                                              Set<String> resolvedCoordinates, String description) throws IOException {
        for (Element element : childrenOnly(dependencies, "dependency", "dependencies in " + description)) {
            validateDependencyFields(element, "dependency in " + description);
            String declaredScope = interpolate(text(element, "scope"), properties);
            String scope = declaredScope.isEmpty() ? "compile" : declaredScope;
            if (scope.equals("test") || scope.equals("provided")) continue;
            if (scope.equals("system")) throw new IOException("System-scoped dependencies are not supported in " + owner.coordinate() + ".");
            if (!scope.equals("compile") && !scope.equals("runtime")) {
                throw new IOException("Unsupported dependency scope '" + scope + "' in " + owner.coordinate() + ".");
            }
            String declaredOptional = interpolate(text(element, "optional"), properties);
            if (parseOptional(declaredOptional, owner.coordinate())) continue;
            String declaredType = interpolate(text(element, "type"), properties);
            String type = declaredType.isEmpty() ? "jar" : declaredType;
            if (type.equals("pom")) throw new IOException("POM-type runtime dependencies are not supported in " + owner.coordinate() + ".");
            if (!type.equals("jar")) throw new IOException("Unsupported runtime dependency type '" + type + "' in " + owner.coordinate() + ".");
            String classifier = interpolate(text(element, "classifier"), properties);
            if (!classifier.isEmpty()) throw new IOException("Classified runtime dependencies are not supported: " + owner.coordinate() + " -> " + classifier);
            String groupId = interpolate(text(element, "groupId"), properties);
            String artifactId = interpolate(text(element, "artifactId"), properties);
            String version = interpolate(text(element, "version"), properties);
            String managedVersion = managedVersions.get(groupId + ":" + artifactId);
            if (managedVersion != null && managedVersion.startsWith(UNSUPPORTED_MANAGED_ENTRY)) {
                String unsupported = managedVersion.substring(UNSUPPORTED_MANAGED_ENTRY.length());
                boolean canOverride = !version.isEmpty();
                if (!unsupported.isEmpty()) {
                    for (String field : unsupported.split(",")) {
                        if (field.equals("scope") && declaredScope.isEmpty()) canOverride = false;
                        else if (field.equals("type") && declaredType.isEmpty()) canOverride = false;
                        else if (field.equals("optional") && declaredOptional.isEmpty()) canOverride = false;
                        else if (field.equals("classifier") || field.equals("exclusions")) canOverride = false;
                    }
                }
                if (!canOverride) {
                    throw new IOException("Dependency " + groupId + ":" + artifactId + " in " + owner.coordinate()
                            + " uses dependency-management metadata whose semantics jnew cannot safely apply.");
                }
                managedVersion = null;
            }
            if (version.isEmpty() && managedVersion != null) version = managedVersion;
            if (groupId.isEmpty() || artifactId.isEmpty() || version.isEmpty()) {
                throw new IOException("A compile/runtime dependency in " + owner.coordinate()
                        + " has no explicit resolvable groupId, artifactId, or version; the available dependency-management metadata is insufficient.");
            }
            Dependency child;
            try {
                child = Dependency.of(groupId, artifactId, version);
            } catch (IOException e) {
                throw new IOException("Invalid transitive dependency declared by " + owner.coordinate() + ": " + e.getMessage(), e);
            }
            if (!resolvedCoordinates.add(child.coordinate())) {
                throw new IOException("Duplicate dependency " + child.coordinate() + " in " + description + ".");
            }
            Set<String> exclusions = new LinkedHashSet<>();
            Element exclusionsElement = child(element, "exclusions");
            if (exclusionsElement != null) {
                for (Element exclusion : childrenOnly(exclusionsElement, "exclusion", "exclusions in " + description)) {
                    validateUniqueChildren(exclusion, "exclusion in " + description);
                    String excludedGroup = interpolate(text(exclusion, "groupId"), properties);
                    String excludedArtifact = interpolate(text(exclusion, "artifactId"), properties);
                    exclusions.add(Dependency.parseExclusionKey(excludedGroup + ":" + excludedArtifact));
                }
            }
            result.add(new PomDependency(child, exclusions));
        }
    }

    private static Element parsePomDocument(byte[] bytes, String description) throws IOException {
        preflightPomDocument(bytes, description);
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            configurePomXmlFactory(factory);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new java.io.StringReader("")));
            Element project = builder.parse(new java.io.ByteArrayInputStream(bytes)).getDocumentElement();
            if (!localName(project).equals("project")) throw new IOException("POM root element must be <project> for " + description + ".");
            return project;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Could not safely parse POM for " + description + ": " + e.getMessage(), e);
        }
    }

    private static void preflightPomDocument(byte[] bytes, String description) throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            configurePomXmlFactory(factory);
            var parser = factory.newSAXParser();
            XMLReader reader = parser.getXMLReader();
            configurePomXmlReader(reader);
            PomStructureHandler handler = new PomStructureHandler(description);
            reader.setContentHandler(handler);
            reader.setErrorHandler(handler);
            reader.setEntityResolver((publicId, systemId) -> new InputSource(new java.io.StringReader("")));
            reader.parse(new InputSource(new java.io.ByteArrayInputStream(bytes)));
        } catch (PomStructureLimitException e) {
            throw new IOException(e.getMessage(), e);
        } catch (Exception e) {
            throw new IOException("Could not safely parse POM for " + description + ": " + e.getMessage(), e);
        }
    }

    private static void configurePomXmlFactory(DocumentBuilderFactory factory) throws Exception {
        factory.setNamespaceAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/maxElementDepth", Integer.toString(MAX_POM_ELEMENT_DEPTH));
        factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/maxXMLNameLimit", Integer.toString(MAX_POM_NAME_CHARS));
        factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/elementAttributeLimit",
                Integer.toString(MAX_POM_ATTRIBUTES_PER_ELEMENT));
    }

    private static void configurePomXmlFactory(SAXParserFactory factory) throws Exception {
        factory.setNamespaceAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setXIncludeAware(false);
    }

    private static void configurePomXmlReader(XMLReader reader) throws SAXException {
        reader.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        reader.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        reader.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        reader.setProperty("http://www.oracle.com/xml/jaxp/properties/maxElementDepth", Integer.toString(MAX_POM_ELEMENT_DEPTH));
        reader.setProperty("http://www.oracle.com/xml/jaxp/properties/maxXMLNameLimit", Integer.toString(MAX_POM_NAME_CHARS));
        reader.setProperty("http://www.oracle.com/xml/jaxp/properties/elementAttributeLimit",
                Integer.toString(MAX_POM_ATTRIBUTES_PER_ELEMENT));
    }

    private static final class PomStructureHandler extends DefaultHandler {
        private final String description;
        private int depth;
        private int elements;
        private long textCharacters;

        private PomStructureHandler(String description) { this.description = description; }

        @Override
        public void startElement(String uri, String localName, String qualifiedName, Attributes attributes) throws SAXException {
            depth++;
            if (depth > MAX_POM_ELEMENT_DEPTH) {
                throw limit("POM XML nesting exceeds " + MAX_POM_ELEMENT_DEPTH + " levels for " + description + ".");
            }
            if (++elements > MAX_POM_ELEMENTS) {
                throw limit("POM XML contains more than " + MAX_POM_ELEMENTS + " elements for " + description + ".");
            }
            if (attributes.getLength() > MAX_POM_ATTRIBUTES_PER_ELEMENT) {
                throw limit("A POM XML element contains too many attributes for " + description + ".");
            }
            String name = qualifiedName == null || qualifiedName.isEmpty() ? localName : qualifiedName;
            if (name.length() > MAX_POM_NAME_CHARS || localName != null && localName.length() > MAX_POM_NAME_CHARS) {
                throw limit("A POM XML element name exceeds " + MAX_POM_NAME_CHARS + " characters for " + description + ".");
            }
        }

        @Override
        public void endElement(String uri, String localName, String qualifiedName) {
            depth--;
        }

        @Override
        public void characters(char[] characters, int start, int length) throws SAXException {
            textCharacters += length;
            if (textCharacters > MAX_POM_TEXT_CHARS) {
                throw limit("POM XML text exceeds the " + MAX_POM_TEXT_CHARS + " character limit for " + description + ".");
            }
        }

        @Override
        public void error(SAXParseException exception) throws SAXException { throw exception; }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException { throw exception; }

        private PomStructureLimitException limit(String message) { return new PomStructureLimitException(message); }
    }

    private static final class PomStructureLimitException extends SAXException {
        private static final long serialVersionUID = 1L;

        private PomStructureLimitException(String message) { super(message); }
    }

    private static void rejectProfileDependencies(Element project, String description) throws IOException {
        Element profiles = child(project, "profiles");
        for (Element profile : childrenOnly(profiles, "profile", "profiles in POM for " + description)) {
            validateUniqueChildren(profile, "profile in POM for " + description);
            boolean declaresDependencies = child(profile, "dependencies") != null
                    || child(profile, "dependencyManagement") != null;
            Element activation = child(profile, "activation");
            if (activation != null) validateUniqueChildren(activation, "profile activation in POM for " + description);
            if (declaresDependencies && activation != null) {
                throw new IOException("POM for " + description
                        + " declares dependencies in an activated or conditional Maven profile, which jnew does not support.");
            }
        }
    }

    private static void validateDependencyFields(Element dependency, String description) throws IOException {
        validateUniqueChildren(dependency, description);
        Set<String> supported = Set.of("groupId", "artifactId", "version", "scope", "optional", "type",
                "classifier", "exclusions", "systemPath");
        for (Element field : children(dependency, null)) {
            String name = localName(field);
            if (!supported.contains(name)) throw new IOException("Unsupported <" + name + "> field in " + description + ".");
            if (name.equals("systemPath")) throw new IOException("System-path dependencies are not supported in " + description + ".");
        }
        Element exclusions = child(dependency, "exclusions");
        for (Element exclusion : childrenOnly(exclusions, "exclusion", "exclusions in " + description)) {
            validateUniqueChildren(exclusion, "exclusion in " + description);
            Set<String> exclusionFields = Set.of("groupId", "artifactId");
            for (Element field : children(exclusion, null)) {
                String name = localName(field);
                if (!exclusionFields.contains(name)) throw new IOException("Unsupported <" + name + "> field in exclusion in " + description + ".");
            }
        }
    }

    private static boolean parseOptional(String value, String description) throws IOException {
        if (value.isEmpty() || value.equalsIgnoreCase("false")) return false;
        if (value.equalsIgnoreCase("true")) return true;
        throw new IOException("Dependency optional value must be true or false in " + description + ".");
    }

    private static List<Element> childrenOnly(Element parent, String expectedName, String description) throws IOException {
        List<Element> result = new ArrayList<>();
        for (Element element : children(parent, null)) {
            if (!localName(element).equals(expectedName)) {
                throw new IOException("Unsupported <" + localName(element) + "> element in " + description + ".");
            }
            result.add(element);
        }
        return result;
    }

    private static void rejectUnsupportedPomFeatures(Element project, String description) throws IOException {
        Element management = child(project, "dependencyManagement");
        if (management != null) {
            validateUniqueChildren(management, "dependencyManagement in POM for " + description);
            childrenOnly(management, "dependencies", "dependencyManagement in POM for " + description);
            Element managedDependencies = child(management, "dependencies");
            for (Element managed : childrenOnly(managedDependencies, "dependency",
                    "dependencyManagement in POM for " + description)) {
                validateDependencyFields(managed, "dependencyManagement in POM for " + description);
                if (text(managed, "groupId").isEmpty() || text(managed, "artifactId").isEmpty()) {
                    throw new IOException("POM for " + description + " has an incomplete dependencyManagement entry.");
                }
            }
        }
        Element distribution = child(project, "distributionManagement");
        if (distribution != null && child(distribution, "relocation") != null) {
            throw new IOException("POM for " + description + " declares Maven relocation, which jnew does not support.");
        }
    }

    private static Map<String, String> resolveDependencyManagement(Element project, Dependency owner,
                                                                   Map<String, String> properties,
                                                                   Map<String, String> inheritedVersions,
                                                                   RestoreOperation operation,
                                                                   Set<String> visitedBoms, int depth) throws IOException {
        if (depth > MAX_DEPENDENCY_DEPTH) throw new IOException("Dependency-management BOM imports exceed the supported depth for " + owner.coordinate() + ".");
        Element management = child(project, "dependencyManagement");
        if (management == null) return inheritedVersions;
        validateUniqueChildren(management, "dependencyManagement for " + owner.coordinate());
        childrenOnly(management, "dependencies", "dependencyManagement for " + owner.coordinate());
        Element managedDependencies = child(management, "dependencies");
        List<Element> entries = childrenOnly(managedDependencies, "dependency", "dependencyManagement for " + owner.coordinate());
        Map<String, String> importedVersions = new LinkedHashMap<>();
        Set<String> ambiguousVersions = new LinkedHashSet<>();
        for (Element managed : entries) {
            validateDependencyFields(managed, "dependencyManagement for " + owner.coordinate());
            String scope = interpolate(text(managed, "scope"), properties);
            String type = interpolate(text(managed, "type"), properties);
            if (scope.equals("import") && type.equals("pom")) {
                if (!text(managed, "classifier").isEmpty() || !text(managed, "optional").isEmpty()
                        || child(managed, "exclusions") != null) {
                    throw new IOException("POM for " + owner.coordinate() + " declares unsupported fields on a BOM import.");
                }
                Dependency bom;
                try {
                    bom = Dependency.of(interpolate(text(managed, "groupId"), properties),
                            interpolate(text(managed, "artifactId"), properties),
                            interpolate(text(managed, "version"), properties));
                } catch (IOException e) {
                    throw new IOException("POM for " + owner.coordinate() + " has an unresolved or unsupported BOM coordinate.", e);
                }
                Map<String, String> imported = readBomManagedVersions(bom, operation, visitedBoms, depth + 1);
                for (Map.Entry<String, String> entry : imported.entrySet()) {
                    if (ambiguousVersions.contains(entry.getKey())) continue;
                    String previous = importedVersions.putIfAbsent(entry.getKey(), entry.getValue());
                    if (previous != null && !previous.equals(entry.getValue())) {
                        importedVersions.remove(entry.getKey());
                        ambiguousVersions.add(entry.getKey());
                    }
                }
            } else if (scope.equals("import")) {
                throw new IOException("POM for " + owner.coordinate() + " uses an unsupported dependency-management import.");
            }
        }

        Map<String, String> result = new LinkedHashMap<>(inheritedVersions);
        result.putAll(importedVersions);
        for (String ambiguous : ambiguousVersions) result.put(ambiguous, UNSUPPORTED_MANAGED_ENTRY);
        if (result.size() > MAX_MANAGED_DEPENDENCIES) {
            throw new IOException("Dependency management for " + owner.coordinate() + " exceeds "
                    + MAX_MANAGED_DEPENDENCIES + " entries.");
        }
        for (Element managed : entries) {
            String scope = interpolate(text(managed, "scope"), properties);
            String type = interpolate(text(managed, "type"), properties);
            if (scope.equals("import") && type.equals("pom")) continue;
            String groupId = interpolate(text(managed, "groupId"), properties);
            String artifactId = interpolate(text(managed, "artifactId"), properties);
            String key = groupId + ":" + artifactId;
            String version = interpolate(text(managed, "version"), properties);
            String optional = interpolate(text(managed, "optional"), properties);
            String classifier = interpolate(text(managed, "classifier"), properties);
            Set<String> unsupported = new LinkedHashSet<>();
            if (!type.isEmpty() && !type.equals("jar")) unsupported.add("type");
            if (!scope.isEmpty() && !scope.equals("compile") && !scope.equals("runtime")) unsupported.add("scope");
            if (optional.equalsIgnoreCase("true")) unsupported.add("optional");
            if (!classifier.isEmpty()) unsupported.add("classifier");
            if (child(managed, "exclusions") != null) unsupported.add("exclusions");
            if (!unsupported.isEmpty()) {
                result.put(key, UNSUPPORTED_MANAGED_ENTRY + String.join(",", unsupported));
                continue;
            }
            if (version.isEmpty()) continue;
            Dependency coordinate;
            try {
                coordinate = Dependency.of(groupId, artifactId, version);
            } catch (IOException e) {
                throw new IOException("POM for " + owner.coordinate() + " has invalid dependency-management coordinates.", e);
            }
            result.put(coordinate.key(), coordinate.version());
            if (result.size() > MAX_MANAGED_DEPENDENCIES) {
                throw new IOException("Dependency management for " + owner.coordinate() + " exceeds "
                        + MAX_MANAGED_DEPENDENCIES + " entries.");
            }
        }
        return Map.copyOf(result);
    }

    private static Map<String, String> readBomManagedVersions(Dependency bom, RestoreOperation operation,
                                                              Set<String> visitedBoms, int depth) throws IOException {
        if (depth > MAX_DEPENDENCY_DEPTH) throw new IOException("BOM import chain exceeds the supported depth at " + bom.coordinate() + ".");
        Map<String, String> cached = operation.bomManagedVersions.get(bom.coordinate());
        if (cached != null) return cached;
        if (!visitedBoms.add(bom.coordinate())) throw new IOException("Dependency-management BOM import cycle detected at " + bom.coordinate() + ".");
        try {
            byte[] bytes = downloadVerifiedBytes(bom.repositoryPath("pom"), MAX_POM_BYTES,
                    "dependency-management BOM " + bom.coordinate(), operation);
            Element project = parsePomDocument(bytes, bom.coordinate());
            validateUniqueChildren(project, "project in dependency-management BOM " + bom.coordinate());
            rejectProfileDependencies(project, bom.coordinate());
            rejectUnsupportedPomFeatures(project, bom.coordinate());
            Element parent = child(project, "parent");
            String actualGroup = text(project, "groupId");
            String actualVersion = text(project, "version");
            if (actualGroup.isEmpty() && parent != null) actualGroup = text(parent, "groupId");
            if (actualVersion.isEmpty() && parent != null) actualVersion = text(parent, "version");
            String actualArtifact = text(project, "artifactId");
            if (!bom.groupId().equals(actualGroup) || !bom.artifactId().equals(actualArtifact)
                    || !bom.version().equals(actualVersion)) {
                throw new IOException("BOM POM coordinates " + actualGroup + ":" + actualArtifact + ":" + actualVersion
                        + " do not match requested BOM " + bom.coordinate() + ".");
            }
            String packaging = text(project, "packaging");
            if (!packaging.isEmpty() && !packaging.equals("pom")) {
                throw new IOException("Dependency-management BOM " + bom.coordinate() + " has unsupported packaging '" + packaging + "'.");
            }
            ParentMetadata inherited = parent == null ? ParentMetadata.empty()
                    : readParentMetadata(parent, bom, operation, new LinkedHashSet<>(), visitedBoms, depth + 1);
            Map<String, String> properties = new LinkedHashMap<>(inherited.properties());
            properties.putAll(readPomProperties(child(project, "properties")));
            if (parent != null) {
                properties.put("project.parent.groupId", text(parent, "groupId"));
                properties.put("project.parent.artifactId", text(parent, "artifactId"));
                properties.put("project.parent.version", text(parent, "version"));
            }
            properties.put("project.version", actualVersion);
            properties.put("pom.version", actualVersion);
            properties.put("project.groupId", actualGroup);
            properties.put("pom.groupId", actualGroup);
            properties.put("project.artifactId", actualArtifact);
            properties.put("pom.artifactId", actualArtifact);
            Map<String, String> result = resolveDependencyManagement(project, bom, properties,
                    inherited.managedVersions(), operation, visitedBoms, depth + 1);
            operation.bomManagedVersions.put(bom.coordinate(), result);
            return result;
        } finally {
            visitedBoms.remove(bom.coordinate());
        }
    }


    private static ParentMetadata readParentMetadata(Element parent, Dependency dependency, RestoreOperation operation,
                                                     Set<String> visited, Set<String> visitedBoms, int depth) throws IOException {
        if (depth >= MAX_DEPENDENCY_DEPTH) throw new IOException("POM parent chain exceeds the supported depth for " + dependency.coordinate() + ".");
        String groupId = text(parent, "groupId");
        String artifactId = text(parent, "artifactId");
        String version = text(parent, "version");
        if (groupId.isEmpty() || artifactId.isEmpty() || version.isEmpty()) {
            throw new IOException("POM for " + dependency.coordinate() + " has unresolved parent coordinates; parent inheritance is not supported.");
        }
        Dependency parentDependency;
        try {
            parentDependency = Dependency.of(groupId, artifactId, version);
        } catch (IOException e) {
            throw new IOException("POM for " + dependency.coordinate() + " has unsupported parent coordinates: " + e.getMessage(), e);
        }
        ParentMetadata cached = operation.parentMetadata.get(parentDependency.coordinate());
        if (cached != null) return cached;
        if (!visited.add(parentDependency.coordinate())) throw new IOException("POM parent cycle detected while resolving " + dependency.coordinate() + ".");
        try {
            byte[] bytes = downloadVerifiedBytes(parentDependency.repositoryPath("pom"), MAX_POM_BYTES,
                    "parent POM " + parentDependency.coordinate(), operation);
            Element parentProject = parsePomDocument(bytes, parentDependency.coordinate());
            validateUniqueChildren(parentProject, "project in parent POM " + parentDependency.coordinate());
            rejectProfileDependencies(parentProject, parentDependency.coordinate());
            rejectUnsupportedPomFeatures(parentProject, parentDependency.coordinate());
            String actualArtifact = text(parentProject, "artifactId");
            Element grandparent = child(parentProject, "parent");
            String actualGroup = text(parentProject, "groupId");
            if (actualGroup.isEmpty() && grandparent != null) actualGroup = text(grandparent, "groupId");
            String actualVersion = text(parentProject, "version");
            if (actualVersion.isEmpty() && grandparent != null) actualVersion = text(grandparent, "version");
            if (!parentDependency.artifactId().equals(actualArtifact)
                    || !parentDependency.groupId().equals(actualGroup)
                    || !parentDependency.version().equals(actualVersion)) {
                throw new IOException("Parent POM coordinates " + actualGroup + ":" + actualArtifact + ":" + actualVersion
                        + " do not match requested parent " + parentDependency.coordinate() + ".");
            }

            String packaging = text(parentProject, "packaging");
            if (!packaging.isEmpty() && !packaging.equals("pom")) {
                throw new IOException("Parent POM " + parentDependency.coordinate() + " has unsupported packaging '" + packaging + "'.");
            }

            ParentMetadata ancestor = grandparent == null ? ParentMetadata.empty()
                    : readParentMetadata(grandparent, dependency, operation, visited, visitedBoms, depth + 1);
            Map<String, String> properties = new LinkedHashMap<>(ancestor.properties());
            properties.putAll(readPomProperties(child(parentProject, "properties")));
            if (grandparent != null) {
                properties.put("project.parent.groupId", text(grandparent, "groupId"));
                properties.put("project.parent.artifactId", text(grandparent, "artifactId"));
                properties.put("project.parent.version", text(grandparent, "version"));
            }
            properties.put("project.version", actualVersion);
            properties.put("pom.version", actualVersion);
            properties.put("project.groupId", actualGroup);
            properties.put("pom.groupId", actualGroup);
            properties.put("project.artifactId", actualArtifact);
            properties.put("pom.artifactId", actualArtifact);
            Map<String, String> managedVersions = resolveDependencyManagement(parentProject, parentDependency,
                    properties, ancestor.managedVersions(), operation, visitedBoms, depth + 1);

            List<PomDependency> result = new ArrayList<>();
            Set<String> resolvedCoordinates = new LinkedHashSet<>();
            for (PomDependency inherited : ancestor.dependencies()) {
                if (!resolvedCoordinates.add(inherited.dependency().coordinate())) {
                    throw new IOException("Duplicate inherited dependency " + inherited.dependency().coordinate()
                            + " in parent POM " + parentDependency.coordinate() + ".");
                }
                result.add(inherited);
            }
            Element dependencies = child(parentProject, "dependencies");
            if (dependencies != null) {
                appendPomDependencies(dependencies, parentDependency, properties, managedVersions, result,
                        resolvedCoordinates, "parent POM " + parentDependency.coordinate());
            }
            ParentMetadata metadata = new ParentMetadata(List.copyOf(result), Map.copyOf(properties), managedVersions);
            operation.parentMetadata.put(parentDependency.coordinate(), metadata);
            return metadata;
        } catch (IOException e) {
            throw new IOException("Malformed or unsupported parent POM for " + parentDependency.coordinate() + ": " + e.getMessage(), e);
        } finally {
            visited.remove(parentDependency.coordinate());
        }
    }

    private static String interpolate(String value, Map<String, String> properties) throws IOException {
        String result = value.trim();
        for (int pass = 0; pass < 10; pass++) {
            Matcher matcher = PROPERTY.matcher(result);
            StringBuffer expanded = new StringBuffer();
            boolean changed = false;
            while (matcher.find()) {
                String replacement = properties.get(matcher.group(1));
                if (replacement == null) throw new IOException("POM uses an unsupported unresolved property ${" + matcher.group(1) + "}.");
                if (replacement.equals(AMBIGUOUS_PROPERTY)) {
                    throw new IOException("POM uses ambiguous duplicate property ${" + matcher.group(1) + "}.");
                }
                matcher.appendReplacement(expanded, Matcher.quoteReplacement(replacement));
                changed = true;
            }
            matcher.appendTail(expanded);
            result = expanded.toString();
            if (!changed) return result.trim();
        }
        if (PROPERTY.matcher(result).find()) throw new IOException("POM property expansion exceeded the supported depth.");
        return result.trim();
    }

    private static Map<String, String> readPomProperties(Element properties) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Element property : children(properties, null)) {
            String name = localName(property);
            if (values.containsKey(name)) values.put(name, AMBIGUOUS_PROPERTY);
            else values.put(name, property.getTextContent().trim());
        }
        return values;
    }

    private static String text(Element parent, String name) throws IOException {
        Element element = child(parent, name);
        return element == null ? "" : element.getTextContent().trim();
    }

    private static Element child(Element parent, String name) throws IOException {
        List<Element> matches = children(parent, name);
        if (matches.size() > 1) {
            throw new IOException("Duplicate <" + name + "> elements in <" + localName(parent) + ">.");
        }
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static void validateUniqueChildren(Element parent, String description) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        for (Element element : children(parent, null)) {
            String name = localName(element);
            if (!names.add(name)) throw new IOException("Duplicate <" + name + "> fields in " + description + ".");
        }
    }

    private static List<Element> children(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        if (parent == null) return result;
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element element && (name == null || localName(element).equals(name))) result.add(element);
        }
        return result;
    }

    private static String localName(Element element) {
        String name = element.getLocalName();
        if (name != null) return name;
        String qualified = element.getTagName();
        int colon = qualified.indexOf(':');
        return colon < 0 ? qualified : qualified.substring(colon + 1);
    }

    private static List<Path> ensureLockedArtifacts(LockData lock, RestoreOperation operation) throws IOException {
        List<Path> jars = new ArrayList<>();
        for (Map.Entry<String, String> entry : lock.hashes().entrySet()) {
            operation.check();
            Dependency dependency = parseFullCoordinate(entry.getKey());
            Path artifact = artifactPath(dependency);
            ensureCacheDirectory(artifact.getParent());
            if (!cachedFileMatches(artifact, MAX_JAR_BYTES, entry.getValue(), operation)) {
                downloadArtifact(dependency, entry.getValue(), operation);
            } else {
                validateJarStructure(artifact, dependency.coordinate(), operation);
            }
            jars.add(artifact);
        }
        return List.copyOf(jars);
    }

    private static String downloadArtifact(Dependency dependency, String expectedHash, RestoreOperation operation) throws IOException {
        operation.check();
        Path destination = artifactPath(dependency);
        Path parent = destination.getParent();
        ensureCacheDirectory(parent);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(destination, attributes);
            if (!attributes.isRegularFile()) throw new IOException("Cached dependency is not a regular file: " + destination);
            if (expectedHash != null && cachedFileMatches(destination, MAX_JAR_BYTES, expectedHash, operation)) {
                validateJarStructure(destination, dependency.coordinate(), operation);
                writeCacheChecksum(destination, expectedHash, operation);
                return expectedHash;
            }
            if (expectedHash == null) {
                String cacheHash = readCacheChecksum(destination);
                if (cacheHash != null && cachedFileMatches(destination, MAX_JAR_BYTES, cacheHash, operation)) {
                    validateJarStructure(destination, dependency.coordinate(), operation);
                    return cacheHash;
                }
                String centralHash = fetchChecksum(dependency.repositoryPath("jar"), dependency.coordinate() + " JAR", operation);
                if (centralHash != null && cachedFileMatches(destination, MAX_JAR_BYTES, centralHash, operation)) {
                    validateJarStructure(destination, dependency.coordinate(), operation);
                    writeCacheChecksum(destination, centralHash, operation);
                    return centralHash;
                }
            }
        }

        Path temporary = parent.resolve(".jnew-" + UUID.randomUUID() + ".download");
        try {
            DownloadResult download = downloadToFile(dependency.repositoryPath("jar"), temporary, MAX_JAR_BYTES,
                    dependency.coordinate() + " JAR", operation, true);
            String repositoryHash = fetchChecksum(dependency.repositoryPath("jar"), dependency.coordinate() + " JAR", operation);
            if (repositoryHash != null && !repositoryHash.equals(download.sha256())) {
                throw new IOException("SHA-256 checksum mismatch for " + dependency.coordinate() + " from Maven Central.");
            }
            if (expectedHash != null && !expectedHash.equals(download.sha256())) {
                throw new IOException("Downloaded " + dependency.coordinate() + " does not match the SHA-256 recorded in jnew.lock.");
            }
            var attributes = Files.readAttributes(temporary, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(temporary, attributes);
            if (!attributes.isRegularFile() || attributes.size() != download.bytes()) throw new IOException("Could not safely verify downloaded dependency " + dependency.coordinate() + ".");
            validateJarStructure(temporary, dependency.coordinate(), operation);
            operation.check();
            publishFile(temporary, destination, operation, download.sha256(), MAX_JAR_BYTES);
            if (!cachedFileMatches(destination, MAX_JAR_BYTES, download.sha256(), operation)) {
                String actualHash = Files.exists(destination, LinkOption.NOFOLLOW_LINKS) ? sha256(destination, operation) : "missing";
                throw new IOException("Cached dependency changed while being published: " + dependency.coordinate()
                        + " (expected " + download.sha256() + ", found " + actualHash + ").");
            }
            writeCacheChecksum(destination, download.sha256(), operation);
            return download.sha256();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static byte[] downloadVerifiedBytes(String relativePath, int maximumBytes, String description,
                                                RestoreOperation operation) throws IOException {
        operation.check();
        RemoteResponse response = request(relativePath, maximumBytes, description, operation);
        if (response.status() != HttpURLConnection.HTTP_OK) throw httpError(response.status(), relativePath, description);
        String expectedHash = fetchChecksum(relativePath, description, operation);
        String actualHash = sha256(response.bytes());
        if (expectedHash != null && !expectedHash.equals(actualHash)) {
            throw new IOException("SHA-256 checksum mismatch for " + description + " from Maven Central.");
        }
        return response.bytes();
    }

    private static String fetchChecksum(String relativePath, String description, RestoreOperation operation) throws IOException {
        RemoteResponse response = request(relativePath + ".sha256", 8_192, "SHA-256 checksum for " + description, operation);
        if (response.status() == HttpURLConnection.HTTP_NOT_FOUND) return null;
        if (response.status() != HttpURLConnection.HTTP_OK) throw httpError(response.status(), relativePath + ".sha256", "SHA-256 checksum for " + description);
        String body = new String(response.bytes(), StandardCharsets.US_ASCII).trim();
        String token = body.split("\\s+", 2)[0];
        if (!SHA256.matcher(token).matches()) throw new IOException("Maven Central returned an invalid SHA-256 checksum for " + description + ".");
        operation.check();
        return token.toLowerCase(Locale.ROOT);
    }

    private static DownloadResult downloadToFile(String relativePath, Path destination, long maximumBytes,
                                                  String description, RestoreOperation operation,
                                                  boolean cacheData) throws IOException {
        HttpURLConnection connection = openConnection(relativePath, description, operation);
        try {
            operation.prepareRead(connection);
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw httpError(status, relativePath, description);
            long contentLength = connection.getContentLengthLong();
            if (contentLength > maximumBytes) throw new IOException(description + " exceeds the " + maximumBytes + " byte download limit.");
            MessageDigest digest = newDigest();
            long total = 0;
            try (InputStream input = connection.getInputStream();
                 OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[16_384];
                int read;
                while (true) {
                    operation.prepareRead(connection);
                    read = input.read(buffer);
                    if (read == -1) break;
                    if (read > maximumBytes - total) throw new IOException(description + " exceeds the " + maximumBytes + " byte download limit.");
                    operation.consumeBytes(read, cacheData);
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    total += read;
                }
            }
            return new DownloadResult(total, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            if (operation.expired()) throw operation.deadlineExceeded(e);
            throw e;
        } finally {
            connection.disconnect();
        }
    }

    private static RemoteResponse request(String relativePath, int maximumBytes, String description,
                                          RestoreOperation operation) throws IOException {
        HttpURLConnection connection = openConnection(relativePath, description, operation);
        try {
            operation.prepareRead(connection);
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) return new RemoteResponse(status, new byte[0]);
            long contentLength = connection.getContentLengthLong();
            if (contentLength > maximumBytes) throw new IOException(description + " exceeds the " + maximumBytes + " byte download limit.");
            try (InputStream input = connection.getInputStream()) {
                return new RemoteResponse(status, readBounded(input, maximumBytes, description, operation, connection));
            }
        } catch (IOException e) {
            if (operation.expired()) throw operation.deadlineExceeded(e);
            throw e;
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection openConnection(String relativePath, String description, RestoreOperation operation) throws IOException {
        HttpURLConnection connection = null;
        try {
            operation.beginRequest();
            URI base = testRepository == null ? URI.create(CENTRAL) : testRepository;
            String baseText = base.toString().endsWith("/") ? base.toString() : base + "/";
            URL url = URI.create(baseText).resolve(relativePath).toURL();
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(operation.timeoutMillis(8_000));
            connection.setReadTimeout(operation.timeoutMillis(30_000));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", "jnew-native-dependency-manager");
            connection.connect();
            operation.prepareRead(connection);
            return connection;
        } catch (IOException e) {
            if (connection != null) connection.disconnect();
            if (e instanceof RestoreBudgetException) throw e;
            if (operation.expired()) throw operation.deadlineExceeded(e);
            throw new IOException("Network access to Maven Central failed while retrieving " + description + ": " + e.getMessage(), e);
        }
    }

    private static IOException httpError(int status, String path, String description) {
        if (status == HttpURLConnection.HTTP_NOT_FOUND) return new IOException("Maven Central does not contain " + description + " (" + path + ").");
        return new IOException("Maven Central returned HTTP " + status + " while retrieving " + description + ".");
    }

    private static byte[] readBounded(InputStream input, int maximumBytes, String description,
                                      RestoreOperation operation, HttpURLConnection connection) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream(Math.min(maximumBytes, 16_384));
        byte[] buffer = new byte[8_192];
        int read;
        while (true) {
            operation.prepareRead(connection);
            read = input.read(buffer);
            if (read == -1) break;
            if (read > maximumBytes - output.size()) throw new IOException(description + " exceeds the " + maximumBytes + " byte download limit.");
            operation.consumeBytes(read, false);
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static String sha256(byte[] bytes) { return HexFormat.of().formatHex(newDigest().digest(bytes)); }

    private static String sha256(Path file) throws IOException {
        return sha256(file, null);
    }

    private static String sha256(Path file, RestoreOperation operation) throws IOException {
        MessageDigest digest = newDigest();
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[16_384];
            int read;
            while (true) {
                if (operation != null) operation.check();
                read = input.read(buffer);
                if (read == -1) break;
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is unavailable.", e); }
    }

    private static boolean cachedFileMatches(Path file, long maximumBytes, String expectedHash) throws IOException {
        return cachedFileMatches(file, maximumBytes, expectedHash, null);
    }

    private static boolean cachedFileMatches(Path file, long maximumBytes, String expectedHash,
                                             RestoreOperation operation) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(file, attributes);
        if (!attributes.isRegularFile()) throw new IOException("Cached dependency is not a regular file: " + file);
        if (attributes.size() > maximumBytes) return false;
        if (!sha256(file, operation).equalsIgnoreCase(expectedHash)) return false;
        rejectManifestClassPath(file, file.getFileName().toString());
        return true;
    }

    private static void copyVerifiedJar(Path source, Path destination, String coordinate, String expectedHash,
                                        JarExpansionBudget jarBudget) throws IOException {
        var sourceAttributes = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(source, sourceAttributes);
        if (!sourceAttributes.isRegularFile() || sourceAttributes.size() > MAX_JAR_BYTES) {
            throw new IOException("Cached dependency is not a bounded regular JAR: " + coordinate);
        }
        MessageDigest digest = newDigest();
        long copied = 0;
        try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[16_384];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (read > MAX_JAR_BYTES - copied) throw new IOException("Cached dependency exceeds the size limit: " + coordinate);
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
                copied += read;
            }
        } catch (IOException e) {
            Files.deleteIfExists(destination);
            throw e;
        }
        String stagedHash = HexFormat.of().formatHex(digest.digest());
        var stagedAttributes = Files.readAttributes(destination, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(destination, stagedAttributes);
        if (!stagedAttributes.isRegularFile() || stagedAttributes.size() != copied || !stagedHash.equalsIgnoreCase(expectedHash)) {
            Files.deleteIfExists(destination);
            throw new IOException("Staged dependency failed SHA-256 verification: " + coordinate);
        }
        validateJarStructure(destination, coordinate, null, jarBudget);
    }

    private static void rejectManifestClassPath(Path jarPath, String coordinate) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
            var manifest = jar.getManifest();
            if (manifest == null) return;
            String classPath = manifest.getMainAttributes().getValue(java.util.jar.Attributes.Name.CLASS_PATH);
            if (classPath != null && !classPath.isBlank()) {
                throw new IOException("Dependency '" + coordinate + "' declares a manifest Class-Path attribute; jnew does not allow loading JARs outside jnew.lock.");
            }
        }
    }

    private static void validateJarStructure(Path jarPath, String coordinate, RestoreOperation operation) throws IOException {
        validateJarStructure(jarPath, coordinate, operation, operation == null ? null : operation.jarExpansionBudget);
    }

    private static void validateJarStructure(Path jarPath, String coordinate, RestoreOperation operation,
                                             JarExpansionBudget jarBudget) throws IOException {
        try {
            preflightJarCentralDirectory(jarPath, coordinate);
            try (JarFile jar = new JarFile(jarPath.toFile(), false)) {
                var manifest = jar.getManifest();
                if (manifest != null) {
                    String classPath = manifest.getMainAttributes().getValue(java.util.jar.Attributes.Name.CLASS_PATH);
                    if (classPath != null && !classPath.isBlank()) {
                        throw new IOException("Dependency '" + coordinate
                                + "' declares a manifest Class-Path attribute; jnew does not allow loading JARs outside jnew.lock.");
                    }
                }
                Enumeration<JarEntry> entries = jar.entries();
                Set<String> names = new HashSet<>();
                long totalExpandedBytes = 0;
                int entryCount = 0;
                byte[] buffer = new byte[16_384];
                while (entries.hasMoreElements()) {
                    if (operation != null) operation.check();
                    JarEntry entry = entries.nextElement();
                    if (++entryCount > MAX_JAR_ENTRIES) {
                        throw new IOException("Dependency '" + coordinate + "' exceeds the " + MAX_JAR_ENTRIES + " JAR entry limit.");
                    }
                    String name = entry.getName();
                    validateJarEntryName(name, entry.isDirectory(), coordinate);
                    if (!names.add(name)) throw new IOException("Dependency '" + coordinate + "' contains duplicate JAR entry '" + name + "'.");
                    long declaredSize = entry.getSize();
                    long declaredCrc = entry.getCrc();
                    if (declaredSize < 0 || declaredSize > MAX_JAR_ENTRY_EXPANDED_BYTES
                            || entry.getCompressedSize() < 0 || entry.getCompressedSize() > MAX_JAR_BYTES || declaredCrc < 0) {
                        throw new IOException("Dependency '" + coordinate + "' contains JAR entry metadata outside the supported limits: " + name);
                    }
                    long entryExpandedBytes = 0;
                    CRC32 crc = new CRC32();
                    try (InputStream input = jar.getInputStream(entry)) {
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            if (operation != null) operation.check();
                            if (read > MAX_JAR_ENTRY_EXPANDED_BYTES - entryExpandedBytes
                                    || read > MAX_JAR_TOTAL_EXPANDED_BYTES - totalExpandedBytes) {
                                throw new IOException("Dependency '" + coordinate + "' exceeds the bounded JAR expansion limit.");
                            }
                            entryExpandedBytes += read;
                            totalExpandedBytes += read;
                            if (jarBudget != null) jarBudget.consume(read);
                            crc.update(buffer, 0, read);
                        }
                    }
                    if (entryExpandedBytes != declaredSize || crc.getValue() != declaredCrc) {
                        throw new IOException("Dependency '" + coordinate + "' has a corrupt JAR entry: " + name);
                    }
                }
            }
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().contains("manifest Class-Path")) throw e;
            throw new IOException("Dependency '" + coordinate + "' is not a valid bounded JAR: " + e.getMessage(), e);
        }
    }

    private static void preflightJarCentralDirectory(Path jarPath, String coordinate) throws IOException {
        long fileSize = Files.size(jarPath);
        if (fileSize < 22) throw new IOException("Dependency '" + coordinate + "' has a truncated ZIP end record.");
        int tailSize = (int) Math.min(fileSize, 65_557);
        ByteBuffer tail = ByteBuffer.allocate(tailSize);
        try (FileChannel channel = FileChannel.open(jarPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long tailStart = fileSize - tailSize;
            while (tail.hasRemaining()) {
                int read = channel.read(tail, tailStart + tail.position());
                if (read < 0) throw new IOException("Dependency '" + coordinate + "' has a truncated ZIP end record.");
                if (read == 0) continue;
            }
        }
        byte[] bytes = tail.array();
        int endRecord = -1;
        for (int index = tailSize - 22; index >= 0; index--) {
            if (bytes[index] == 'P' && bytes[index + 1] == 'K' && bytes[index + 2] == 5 && bytes[index + 3] == 6) {
                int commentLength = unsignedShort(bytes, index + 20);
                if (index + 22 + commentLength == tailSize) {
                    endRecord = index;
                    break;
                }
            }
        }
        if (endRecord < 0) throw new IOException("Dependency '" + coordinate + "' has no valid ZIP end record.");
        ByteBuffer record = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int diskNumber = unsignedShort(record, endRecord + 4);
        int centralDisk = unsignedShort(record, endRecord + 6);
        int entriesOnDisk = unsignedShort(record, endRecord + 8);
        int entries = unsignedShort(record, endRecord + 10);
        long centralSize = unsignedInt(record, endRecord + 12);
        long centralOffset = unsignedInt(record, endRecord + 16);
        if (diskNumber != 0 || centralDisk != 0 || entriesOnDisk != entries) {
            throw new IOException("Dependency '" + coordinate + "' uses a multi-disk ZIP archive, which is unsupported.");
        }
        if (entries == 0xFFFF || centralSize == 0xFFFF_FFFFL || centralOffset == 0xFFFF_FFFFL) {
            throw new IOException("Dependency '" + coordinate + "' uses ZIP64 metadata, which is unsupported.");
        }
        if (entries > MAX_JAR_ENTRIES) {
            throw new IOException("Dependency '" + coordinate + "' exceeds the " + MAX_JAR_ENTRIES + " JAR entry limit.");
        }
        if (centralSize > MAX_JAR_CENTRAL_DIRECTORY_BYTES) {
            throw new IOException("Dependency '" + coordinate + "' exceeds the " + MAX_JAR_CENTRAL_DIRECTORY_BYTES
                    + " byte ZIP central-directory limit.");
        }
        long endOffset = fileSize - tailSize + endRecord;
        if (centralOffset > endOffset || centralSize > endOffset - centralOffset
                || centralOffset + centralSize != endOffset) {
            throw new IOException("Dependency '" + coordinate + "' has inconsistent ZIP central-directory offsets.");
        }
        validateCentralDirectory(jarPath, coordinate, centralOffset, (int) centralSize, entries);
    }

    private static void validateCentralDirectory(Path jarPath, String coordinate, long centralOffset,
                                                 int centralSize, int expectedEntries) throws IOException {
        ByteBuffer central = ByteBuffer.allocate(centralSize);
        try (FileChannel channel = FileChannel.open(jarPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (central.hasRemaining()) {
                int read = channel.read(central, centralOffset + central.position());
                if (read < 0) throw new IOException("Dependency '" + coordinate + "' has a truncated ZIP central directory.");
                if (read == 0) continue;
            }
        }
        byte[] bytes = central.array();
        int offset = 0;
        for (int entry = 0; entry < expectedEntries; entry++) {
            if (bytes.length - offset < 46 || bytes[offset] != 'P' || bytes[offset + 1] != 'K'
                    || bytes[offset + 2] != 1 || bytes[offset + 3] != 2) {
                throw new IOException("Dependency '" + coordinate + "' has a malformed or truncated ZIP central-directory entry.");
            }
            int nameLength = unsignedShort(bytes, offset + 28);
            int extraLength = unsignedShort(bytes, offset + 30);
            int commentLength = unsignedShort(bytes, offset + 32);
            long recordLength = 46L + nameLength + extraLength + commentLength;
            if (recordLength > bytes.length - offset) {
                throw new IOException("Dependency '" + coordinate + "' has a truncated ZIP central-directory record.");
            }
            validateCentralExtraFields(bytes, offset + 46 + nameLength, extraLength, coordinate);
            offset += (int) recordLength;
        }
        if (offset != bytes.length) {
            throw new IOException("Dependency '" + coordinate + "' has malformed or unaccounted ZIP central-directory records.");
        }
    }

    private static void validateCentralExtraFields(byte[] bytes, int offset, int length, String coordinate) throws IOException {
        int end = offset + length;
        while (offset < end) {
            if (end - offset < 4) {
                throw new IOException("Dependency '" + coordinate + "' has a malformed ZIP central-directory extra field.");
            }
            int identifier = unsignedShort(bytes, offset);
            int fieldLength = unsignedShort(bytes, offset + 2);
            offset += 4;
            if (fieldLength > end - offset) {
                throw new IOException("Dependency '" + coordinate + "' has a truncated ZIP central-directory extra field.");
            }
            if (identifier == 0x0001) {
                throw new IOException("Dependency '" + coordinate + "' uses ZIP64 metadata, which is unsupported.");
            }
            offset += fieldLength;
        }
    }

    private static int unsignedShort(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
    }

    private static int unsignedShort(ByteBuffer bytes, int offset) {
        return bytes.getShort(offset) & 0xFFFF;
    }

    private static long unsignedInt(ByteBuffer bytes, int offset) {
        return Integer.toUnsignedLong(bytes.getInt(offset));
    }

    private static void validateJarEntryName(String name, boolean directory, String coordinate) throws IOException {
        if (name.isEmpty() || name.length() > MAX_JAR_ENTRY_NAME_CHARS || name.startsWith("/")
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0 || directory != name.endsWith("/")) {
            throw new IOException("Dependency '" + coordinate + "' contains an unsafe JAR entry name.");
        }
        String path = directory ? name.substring(0, name.length() - 1) : name;
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.indexOf(':') >= 0) {
                throw new IOException("Dependency '" + coordinate + "' contains an unsafe JAR entry name: " + name);
            }
        }
    }

    private static String readCacheChecksum(Path artifact) throws IOException {
        Path checksum = artifact.resolveSibling(artifact.getFileName() + ".sha256");
        if (!Files.exists(checksum, LinkOption.NOFOLLOW_LINKS)) return null;
        var attributes = Files.readAttributes(checksum, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(checksum, attributes);
        if (!attributes.isRegularFile()) throw new IOException("Cached dependency checksum is not a regular file: " + checksum);
        if (attributes.size() > MAX_CACHE_CHECKSUM_BYTES) return null;
        String value;
        try (InputStream input = Files.newInputStream(checksum, LinkOption.NOFOLLOW_LINKS)) {
            value = new String(input.readNBytes(MAX_CACHE_CHECKSUM_BYTES + 1), StandardCharsets.US_ASCII).trim();
        }
        return SHA256.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    private static void writeCacheChecksum(Path artifact, String hash, RestoreOperation operation) throws IOException {
        Path checksum = artifact.resolveSibling(artifact.getFileName() + ".sha256");
        if (Files.exists(checksum, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.readAttributes(checksum, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            ProjectFileSafety.rejectSpecial(checksum, attributes);
            if (!attributes.isRegularFile()) throw new IOException("Cached dependency checksum is not a regular file: " + checksum);
        }
        Path temporary = checksum.resolveSibling(".jnew-" + UUID.randomUUID() + ".checksum");
        try {
            byte[] content = (hash + "\n").getBytes(StandardCharsets.US_ASCII);
            operation.consumeCacheBytes(content.length);
            Files.write(temporary, content,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            operation.check();
            publishFile(temporary, checksum, operation, sha256(content), MAX_CACHE_CHECKSUM_BYTES);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void publishFile(Path source, Path destination, RestoreOperation operation,
                                    String expectedHash, long maximumBytes) throws IOException {
        Path parent = destination.getParent();
        ensureCacheDirectory(parent);
        Path lockPath = cacheRoot().resolve(".publication.lock");
        synchronized (CACHE_PUBLICATION_MUTEX) {
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                FileLock lock = acquirePublicationLock(channel, lockPath, operation);
                try (lock) {
                    if (publishedFileMatches(destination, maximumBytes, expectedHash, operation)) {
                        Files.deleteIfExists(source);
                        return;
                    }
                    BasicFileAttributes sourceAttributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    ProjectFileSafety.rejectSpecial(source, sourceAttributes);
                    if (!sourceAttributes.isRegularFile() || sourceAttributes.size() > maximumBytes
                            || !sha256(source, operation).equalsIgnoreCase(expectedHash)) {
                        throw new IOException("Temporary dependency cache data changed before publication: " + source);
                    }
                    publishFileLocked(source, destination, parent);
                }
            }
        }
    }

    private static boolean publishedFileMatches(Path file, long maximumBytes, String expectedHash,
                                                RestoreOperation operation) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(file, attributes);
        if (!attributes.isRegularFile() || attributes.size() > maximumBytes) return false;
        return sha256(file, operation).equalsIgnoreCase(expectedHash);
    }

    private static FileLock acquirePublicationLock(FileChannel channel, Path lockPath, RestoreOperation operation) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (true) {
            operation.check();
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (OverlappingFileLockException ignored) {
                // Another process is publishing the same cache entry.
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IOException("Timed out waiting for the dependency cache publication lock: " + lockPath);
            }
            try { Thread.sleep(25); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Dependency restore was interrupted while waiting for cache publication.", e);
            }
        }
    }

    private static void publishFileLocked(Path source, Path destination, Path parent) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            if (stream instanceof SecureDirectoryStream<?> secureStream) {
                @SuppressWarnings("unchecked") SecureDirectoryStream<Path> secure = (SecureDirectoryStream<Path>) secureStream;
                Path targetName = destination.getFileName();
                try {
                    secure.move(source.getFileName(), secure, targetName);
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    try { secure.deleteFile(targetName); }
                    catch (java.nio.file.NoSuchFileException ignored) { }
                    secure.move(source.getFileName(), secure, targetName);
                }
                lastPublicationMode = "SecureDirectoryStream";
                return;
            }
        }
        lastPublicationMode = "path-based fallback";
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            movePathBased(source, destination);
        } catch (java.nio.file.FileAlreadyExistsException e) {
            // Some providers ignore REPLACE_EXISTING for ATOMIC_MOVE when the target already exists.
            movePathBased(source, destination);
        }
    }

    private static void movePathBased(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.FileAlreadyExistsException collision) {
            if (!acceptIdenticalPublishedFile(source, destination)) throw collision;
        }
    }

    private static boolean acceptIdenticalPublishedFile(Path source, Path destination) throws IOException {
        if (!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) return false;
        BasicFileAttributes attributes = Files.readAttributes(destination, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(destination, attributes);
        if (!attributes.isRegularFile() || Files.mismatch(source, destination) != -1L) return false;
        Files.delete(source);
        return true;
    }

    private static Path artifactPath(Dependency dependency) throws IOException {
        return cacheRoot().resolve("artifacts").resolve(dependency.cacheRelativePath("jar")).normalize();
    }

    private static Path cacheRoot() throws IOException {
        if (testCacheRoot != null) return testCacheRoot.toAbsolutePath().normalize();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String local = System.getenv("LOCALAPPDATA");
            if (local != null && !local.isBlank()) return Path.of(local).resolve("jnew").resolve("cache").toAbsolutePath().normalize();
            return Path.of(System.getProperty("user.home"), "AppData", "Local", "jnew", "cache").toAbsolutePath().normalize();
        }
        String xdg = System.getenv("XDG_CACHE_HOME");
        if (xdg != null && !xdg.isBlank() && Path.of(xdg).isAbsolute()) return Path.of(xdg).resolve("jnew").toAbsolutePath().normalize();
        return Path.of(System.getProperty("user.home"), ".cache", "jnew").toAbsolutePath().normalize();
    }

    private static void ensureCacheDirectory(Path directory) throws IOException {
        Path root = cacheRoot();
        Path target = directory.toAbsolutePath().normalize();
        if (!target.startsWith(root)) throw new IOException("Refusing a dependency cache path outside the jnew cache.");
        ensureDirectoryTree(root);
        Path current = root;
        for (Path component : root.relativize(target)) {
            current = current.resolve(component);
            ensureDirectory(current, true);
        }
    }

    private static void ensureDirectoryTree(Path directory) throws IOException {
        Path target = directory.toAbsolutePath().normalize();
        Path current = target.getRoot();
        if (current == null) throw new IOException("Dependency cache path must be absolute.");
        Path cache = cacheRoot();
        for (Path component : target) {
            current = current.resolve(component);
            ensureDirectory(current, current.startsWith(cache));
        }
    }

    private static void ensureDirectory(Path directory, boolean privateCacheDirectory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (isWindows() && directory.getParent() != null && Files.exists(directory.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                    verifyWindowsDirectoryAcl(directory.getParent());
                }
                if (privateCacheDirectory && hasPosixPermissions(directory.getParent())) {
                    Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(
                            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)));
                } else {
                    Files.createDirectory(directory);
                }
            }
            catch (java.nio.file.FileAlreadyExistsException e) { /* Validate the concurrently-created path below. */ }
        }
        var attributes = Files.readAttributes(directory, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        ProjectFileSafety.rejectSpecial(directory, attributes);
        if (!attributes.isDirectory()) throw new IOException("Dependency cache path is not a directory: " + directory);
        if (isWindows()) verifyWindowsDirectoryAcl(directory);
        if (hasPosixPermissions(directory)) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS);
            if (privateCacheDirectory) {
                verifyCacheOwner(directory);
                if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                    throw new IOException("Dependency cache directory is group- or world-writable: " + directory);
                }
                Set<PosixFilePermission> privatePermissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
                if (!permissions.equals(privatePermissions)) Files.setPosixFilePermissions(directory, privatePermissions);
            } else if ((permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE))
                    && !isStickyDirectory(directory)) {
                throw new IOException("Dependency cache has an unsafe writable ancestor: " + directory);
            }
        } else if (privateCacheDirectory) {
            verifyCacheOwner(directory);
        }
    }

    private static boolean hasPosixPermissions(Path path) throws IOException {
        return path != null && Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null;
    }

    private static boolean isStickyDirectory(Path directory) throws IOException {
        try {
            Object mode = Files.getAttribute(directory, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            return mode instanceof Integer value && (value & 01000) != 0;
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            return false;
        }
    }

    private static void verifyCacheOwner(Path directory) throws IOException {
        UserPrincipal expected;
        if (isWindows()) {
            expected = windowsCurrentUser();
        } else {
            Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
            expected = Files.getOwner(home, LinkOption.NOFOLLOW_LINKS);
        }
        UserPrincipal actual = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
        if (!expected.getName().equals(actual.getName())) {
            throw new IOException("Dependency cache directory is not owned by the current user: " + directory);
        }
    }

    private static void verifyWindowsDirectoryAcl(Path directory) throws IOException {
        UserPrincipal currentUser = windowsCurrentUser();
        UserPrincipal owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
        if (!isTrustedWindowsPrincipal(owner, currentUser)) {
            throw new IOException("Cannot establish a trusted owner for Windows dependency cache directory or ancestor: " + directory);
        }
        AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("Cannot verify Windows dependency cache ACL permissions for " + directory + "; refusing to use the cache.");
        }
        List<AclEntry> entries;
        try {
            entries = view.getAcl();
        } catch (IOException | UnsupportedOperationException e) {
            throw new IOException("Cannot reliably inspect Windows dependency cache ACL permissions for " + directory
                    + "; refusing to use the cache.", e);
        }
        for (AclEntry entry : entries) {
            if (entry.type() != AclEntryType.ALLOW || !grantsCacheMutation(entry)) continue;
            if (isTrustedWindowsPrincipal(entry.principal(), currentUser) || isInheritOnlyCreatorOwner(entry)) continue;
            throw new IOException("Windows dependency cache ACL grants file modification, deletion, or ownership/permission changes to untrusted principal '"
                    + entry.principal().getName() + "' on " + directory + "; inherited entries are checked too.");
        }
    }

    private static boolean grantsCacheMutation(AclEntry entry) {
        Set<AclEntryPermission> permissions = entry.permissions();
        return permissions.contains(AclEntryPermission.WRITE_DATA)
                || permissions.contains(AclEntryPermission.APPEND_DATA)
                || permissions.contains(AclEntryPermission.DELETE)
                || permissions.contains(AclEntryPermission.DELETE_CHILD)
                || permissions.contains(AclEntryPermission.WRITE_NAMED_ATTRS)
                || permissions.contains(AclEntryPermission.WRITE_ATTRIBUTES)
                || permissions.contains(AclEntryPermission.WRITE_ACL)
                || permissions.contains(AclEntryPermission.WRITE_OWNER);
    }

    private static boolean isInheritOnlyCreatorOwner(AclEntry entry) {
        String name = normalizePrincipalName(entry.principal().getName());
        Set<AclEntryFlag> flags = entry.flags();
        return (name.equals("creator owner") || name.equals("s-1-3-0"))
                && flags.contains(AclEntryFlag.INHERIT_ONLY)
                && (flags.contains(AclEntryFlag.FILE_INHERIT) || flags.contains(AclEntryFlag.DIRECTORY_INHERIT));
    }

    private static UserPrincipal windowsCurrentUser() throws IOException {
        String userName = System.getProperty("user.name");
        String home = System.getProperty("user.home");
        if (userName == null || userName.isBlank() || home == null || home.isBlank()) {
            throw new IOException("Could not determine the current user for Windows dependency cache ACL checks.");
        }
        try {
            return Path.of(home).getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(userName);
        } catch (java.nio.file.attribute.UserPrincipalNotFoundException e) {
            throw new IOException("Could not resolve the current Windows user for dependency cache ACL checks.", e);
        }
    }

    private static boolean isTrustedWindowsPrincipal(UserPrincipal principal, UserPrincipal currentUser) {
        String name = normalizePrincipalName(principal.getName());
        if (name.equals(normalizePrincipalName(currentUser.getName()))) return true;
        return Set.of("nt authority\\system", "s-1-5-18",
                "builtin\\administrators", "s-1-5-32-544",
                "nt service\\trustedinstaller",
                "s-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464").contains(name);
    }

    private static String normalizePrincipalName(String name) {
        return name.replace('/', '\\').trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static LockData readLockIfPresent(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        Map<String, Object> object = ProjectConfiguration.read(path, MAX_LOCK_BYTES, "jnew.lock");
        Object format = object.get("formatVersion");
        if (!(format instanceof ProjectConfiguration.JsonNumber number) || !number.text().equals("1")) {
            throw new IOException("Unsupported or invalid jnew.lock formatVersion.");
        }
        Object rawRoots = object.get("roots");
        Object rawArtifacts = object.get("artifacts");
        if (!(rawRoots instanceof Map<?, ?> rootObject) || !(rawArtifacts instanceof Map<?, ?> artifactObject)) {
            throw new IOException("jnew.lock must contain roots and artifacts objects.");
        }
        Map<String, LockedRoot> roots = new TreeMap<>();
        for (Map.Entry<?, ?> entry : rootObject.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof Map<?, ?> value)) throw new IOException("Invalid root entry in jnew.lock.");
            String validKey = Dependency.parseKey(key);
            Object version = value.get("version");
            Object rawClosure = value.get("artifacts");
            if (!(version instanceof String versionText) || !(rawClosure instanceof List<?> closure)) throw new IOException("Invalid root lock entry for " + validKey + ".");
            Dependency rootDependency = Dependency.fromKeyAndVersion(validKey, versionText);
            Set<String> unique = new LinkedHashSet<>();
            for (Object coordinate : closure) {
                if (!(coordinate instanceof String text)) throw new IOException("Invalid artifact coordinate in lock root " + validKey + ".");
                Dependency parsed = parseFullCoordinate(text);
                if (!unique.add(parsed.coordinate())) throw new IOException("Duplicate artifact in lock root " + validKey + ".");
            }
            if (!unique.contains(rootDependency.coordinate())) throw new IOException("Lock root " + validKey + " does not include its direct artifact.");
            roots.put(validKey, new LockedRoot(versionText, unique.stream().sorted().toList()));
        }
        Map<String, String> hashes = new TreeMap<>();
        for (Map.Entry<?, ?> entry : artifactObject.entrySet()) {
            if (!(entry.getKey() instanceof String coordinate) || !(entry.getValue() instanceof String hash) || !SHA256.matcher(hash).matches()) {
                throw new IOException("Invalid artifact hash entry in jnew.lock.");
            }
            Dependency parsed = parseFullCoordinate(coordinate);
            hashes.put(parsed.coordinate(), hash.toLowerCase(Locale.ROOT));
        }
        Set<String> referenced = new LinkedHashSet<>();
        for (LockedRoot root : roots.values()) referenced.addAll(root.artifacts());
        if (!referenced.equals(hashes.keySet())) throw new IOException("jnew.lock artifact entries do not match the root dependency graph.");
        if (hashes.size() > MAX_ARTIFACTS) throw new IOException("jnew.lock contains more than " + MAX_ARTIFACTS + " artifacts.");
        return new LockData(roots, hashes);
    }

    private static void writeLock(Path path, LockData lock) throws IOException {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("formatVersion", java.math.BigDecimal.ONE);
        Map<String, Object> roots = new TreeMap<>();
        for (Map.Entry<String, LockedRoot> entry : lock.roots().entrySet()) {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("version", entry.getValue().version());
            root.put("artifacts", entry.getValue().artifacts());
            roots.put(entry.getKey(), root);
        }
        object.put("roots", roots);
        object.put("artifacts", new TreeMap<>(lock.hashes()));
        ProjectConfiguration.write(path, object, "jnew.lock");
    }

    private static Dependency parseFullCoordinate(String coordinate) throws IOException {
        return Dependency.parse(coordinate);
    }

    private static void deleteStagedClassPath(Path directory, List<Path> jars, StagingIdentity expectedIdentity) throws IOException {
        if (directory == null) {
            if (!jars.isEmpty()) throw new IOException("Staged dependency JARs have no owning staging directory.");
            return;
        }
        Path stagingDirectory = directory.toAbsolutePath().normalize();
        StagingCleanupUnavailableHook hook = stagingCleanupUnavailableHookForTests.get();
        if (hook != null) {
            stagingCleanupUnavailableHookForTests.remove();
            hook.beforeUnavailableCleanup();
            throw new IOException(unavailableStagingCleanupMessage(stagingDirectory));
        }
        Path directoryName = stagingDirectory.getFileName();
        if (directoryName == null || !directoryName.toString().startsWith(".jnew-classpath-")) {
            throw new IOException("Refusing to remove a path that is not an owned jnew classpath staging directory: " + directory);
        }
        if (!deleteStagedClassPathSecure(stagingDirectory, jars, expectedIdentity)) {
            throw new IOException(unavailableStagingCleanupMessage(stagingDirectory));
        }
    }

    private static String unavailableStagingCleanupMessage(Path stagingDirectory) {
        return "Safe handle-relative staging cleanup is unavailable because the filesystem provider does not expose SecureDirectoryStream; "
                + "staged dependency files were deliberately retained at '" + stagingDirectory
                + "'. Path-based deletion is refused for safety.";
    }

    private static boolean deleteStagedClassPathSecure(Path stagingDirectory, List<Path> jars, StagingIdentity expectedIdentity) throws IOException {
        Path parentDirectory = stagingDirectory.getParent();
        Path directoryName = stagingDirectory.getFileName();
        if (parentDirectory == null || directoryName == null) {
            throw new IOException("Staged classpath directory has no safe parent: " + stagingDirectory);
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(parentDirectory)) {
            if (!(stream instanceof SecureDirectoryStream<?> rawParent)) return false;
            @SuppressWarnings("unchecked")
            SecureDirectoryStream<Path> secureParent = (SecureDirectoryStream<Path>) rawParent;
            BasicFileAttributes namedAttributes;
            try {
                namedAttributes = secureParent.getFileAttributeView(directoryName, BasicFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS).readAttributes();
            } catch (NoSuchFileException e) {
                return true;
            }
            verifyStagedDirectoryAttributes(stagingDirectory, namedAttributes, expectedIdentity);

            try (SecureDirectoryStream<Path> secureStaging = secureParent.newDirectoryStream(directoryName, LinkOption.NOFOLLOW_LINKS)) {
                verifyStagedDirectoryAttributes(stagingDirectory,
                        secureStaging.getFileAttributeView(BasicFileAttributeView.class).readAttributes(), expectedIdentity);
                IOException failure = null;
                for (Path jar : jars) {
                    Path jarName;
                    try {
                        jarName = stagedJarName(stagingDirectory, jar);
                    } catch (IOException invalidPath) {
                        failure = appendCleanupFailure(failure, invalidPath);
                        continue;
                    }
                    try {
                        verifySecureStagingName(secureParent, directoryName, stagingDirectory, expectedIdentity);
                        BasicFileAttributes attributes = secureStaging.getFileAttributeView(jarName,
                                BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
                        ProjectFileSafety.rejectSpecial(stagingDirectory.resolve(jarName), attributes);
                        if (!attributes.isRegularFile()) {
                            throw new IOException("Staged dependency is not a regular file: " + stagingDirectory.resolve(jarName));
                        }
                        secureStaging.deleteFile(jarName);
                    } catch (NoSuchFileException ignored) {
                        // This staged entry has already been removed.
                    } catch (IOException e) {
                        failure = appendCleanupFailure(failure, e);
                    }
                }
                try {
                    verifySecureStagingName(secureParent, directoryName, stagingDirectory, expectedIdentity);
                    secureParent.deleteDirectory(directoryName);
                } catch (NoSuchFileException ignored) {
                    // This staging directory has already been removed.
                } catch (IOException e) {
                    failure = appendCleanupFailure(failure, e);
                }
                if (failure != null) throw failure;
            }
        }
        return true;
    }


    private static Path stagedJarName(Path stagingDirectory, Path jar) throws IOException {
        Path stagedJar = jar.toAbsolutePath().normalize();
        Path jarName = stagedJar.getFileName();
        if (!stagingDirectory.equals(stagedJar.getParent()) || jarName == null
                || !jarName.toString().startsWith("dependency-") || !jarName.toString().endsWith(".jar")) {
            throw new IOException("Refusing to remove a path outside the owned staging directory: " + jar);
        }
        return jarName;
    }

    private static IOException appendCleanupFailure(IOException failure, IOException next) {
        if (failure == null) return next;
        failure.addSuppressed(next);
        return failure;
    }

    private static StagingIdentity stagingDirectoryIdentity(Path directory) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        verifyStagedDirectoryType(directory, attributes);
        return new StagingIdentity(attributes.fileKey());
    }

    private static void verifyStagedDirectoryAttributes(Path directory, BasicFileAttributes attributes, StagingIdentity expectedIdentity) throws IOException {
        verifyStagedDirectoryType(directory, attributes);
        if (expectedIdentity == null || expectedIdentity.fileKey() == null || attributes.fileKey() == null) {
            throw new IOException("A reliable filesystem file key is unavailable; staged dependency files were deliberately retained at '"
                    + directory + "' because cleanup could not safely verify directory identity.");
        }
        if (!expectedIdentity.matches(attributes)) {
            throw new IOException("Staged classpath directory identity changed; staged dependency files were deliberately retained at '"
                    + directory + "'.");
        }
    }

    private static void verifyStagedDirectoryType(Path directory, BasicFileAttributes attributes) throws IOException {
        ProjectFileSafety.rejectSpecial(directory, attributes);
        if (!attributes.isDirectory()) throw new IOException("Staged classpath path is not a directory: " + directory);
    }

    private static void verifySecureStagingName(SecureDirectoryStream<Path> parent, Path name, Path directory,
                                                StagingIdentity expectedIdentity) throws IOException {
        BasicFileAttributes attributes = parent.getFileAttributeView(name, BasicFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS).readAttributes();
        verifyStagedDirectoryAttributes(directory, attributes, expectedIdentity);
    }

    record StagingIdentity(Object fileKey) {
        boolean matches(BasicFileAttributes attributes) {
            return fileKey != null && attributes.fileKey() != null && fileKey.equals(attributes.fileKey());
        }
    }

    @FunctionalInterface
    interface StagingCleanupUnavailableHook {
        void beforeUnavailableCleanup() throws IOException;
    }

    static final class StagedClassPath implements AutoCloseable {
        private final Path directory;
        private final StagingIdentity directoryIdentity;
        private final List<Path> jars;
        private final List<String> hashes;
        private Process process;

        StagedClassPath(Path directory, List<Path> jars, List<String> hashes) throws IOException {
            this(directory, jars, hashes, directory == null ? null : stagingDirectoryIdentity(directory));
        }

        StagedClassPath(Path directory, List<Path> jars, List<String> hashes, StagingIdentity directoryIdentity) {
            this.directory = directory;
            this.directoryIdentity = directoryIdentity;
            this.jars = List.copyOf(jars);
            this.hashes = List.copyOf(hashes);
        }

        List<Path> paths() { return jars; }
        boolean isEmpty() { return jars.isEmpty(); }
        int size() { return jars.size(); }

        void trackProcess(Process process) {
            if (this.process != null) throw new IllegalStateException("A child process is already using this staged classpath.");
            this.process = process;
        }

        void verify() throws IOException {
            if (directory != null) ensureCacheDirectory(directory);
            for (int index = 0; index < jars.size(); index++) {
                Path jar = jars.get(index);
                var attributes = Files.readAttributes(jar, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                ProjectFileSafety.rejectSpecial(jar, attributes);
                if (!attributes.isRegularFile() || attributes.size() > MAX_JAR_BYTES
                        || !sha256(jar).equalsIgnoreCase(hashes.get(index))) {
                    throw new IOException("Staged dependency failed SHA-256 verification before classpath use: " + jar.getFileName());
                }
                rejectManifestClassPath(jar, jar.getFileName().toString());
            }
        }

        @Override public void close() throws IOException {
            if (directory != null && process != null && process.isAlive()) {
                throw new IOException("Cannot remove staged dependency JARs while a child process is still active; staging retained at '"
                        + directory + "'.");
            }
            deleteStagedClassPath(directory, jars, directoryIdentity);
        }
    }

    private static final class LockData {
        private final Map<String, LockedRoot> roots;
        private final Map<String, String> hashes;

        LockData(Map<String, LockedRoot> roots, Map<String, String> hashes) {
            this.roots = new TreeMap<>(roots);
            this.hashes = new TreeMap<>(hashes);
        }

        Map<String, LockedRoot> roots() { return roots; }
        Map<String, String> hashes() { return hashes; }

        boolean matches(Map<String, String> direct) {
            if (!roots.keySet().equals(direct.keySet())) return false;
            for (Map.Entry<String, String> dependency : direct.entrySet()) {
                LockedRoot root = roots.get(dependency.getKey());
                if (root == null || !root.version().equals(dependency.getValue())) return false;
            }
            return true;
        }

        LockData withoutRoot(String key) {
            Map<String, LockedRoot> remainingRoots = new TreeMap<>(roots);
            remainingRoots.remove(key);
            Set<String> used = new LinkedHashSet<>();
            for (LockedRoot root : remainingRoots.values()) used.addAll(root.artifacts());
            Map<String, String> remainingHashes = new TreeMap<>();
            for (String artifact : used) {
                String hash = hashes.get(artifact);
                if (hash != null) remainingHashes.put(artifact, hash);
            }
            return new LockData(remainingRoots, remainingHashes);
        }
    }

    static record RestoreLimits(long maxDownloadBytes, int maxHttpRequests, long maxDurationMillis, long maxCacheBytes) {
        RestoreLimits {
            if (maxDownloadBytes <= 0 || maxHttpRequests <= 0 || maxDurationMillis <= 0 || maxDurationMillis > 86_400_000L
                    || maxCacheBytes <= 0) {
                throw new IllegalArgumentException("Restore limits must be positive and the deadline must not exceed 24 hours.");
            }
        }
    }

    private static final class RestoreOperation {
        private final RestoreLimits limits;
        private final long deadlineNanos;
        private final JarExpansionBudget jarExpansionBudget = new JarExpansionBudget(MAX_RESTORE_EXPANDED_JAR_BYTES,
                "Dependency restore exceeded the aggregate expanded JAR limit of "
                        + MAX_RESTORE_EXPANDED_JAR_BYTES + " bytes.");
        private final Map<String, List<PomDependency>> resolvedDependencies = new LinkedHashMap<>();
        private final Map<String, ParentMetadata> parentMetadata = new LinkedHashMap<>();
        private final Map<String, Map<String, String>> bomManagedVersions = new LinkedHashMap<>();
        private int requests;
        private long downloadedBytes;
        private long cacheBytes;

        RestoreOperation(RestoreLimits limits) {
            this.limits = limits;
            this.deadlineNanos = System.nanoTime() + limits.maxDurationMillis() * 1_000_000L;
        }

        void check() throws RestoreBudgetException {
            if (Thread.currentThread().isInterrupted()) {
                throw new RestoreBudgetException("Dependency restore was interrupted; no lockfile was published.");
            }
            if (expired()) throw deadlineExceeded(null);
        }

        boolean expired() { return System.nanoTime() - deadlineNanos >= 0; }

        RestoreBudgetException deadlineExceeded(Throwable cause) {
            String message = "Dependency restore exceeded its " + limits.maxDurationMillis() + " ms operation deadline.";
            return cause == null ? new RestoreBudgetException(message) : new RestoreBudgetException(message, cause);
        }

        void beginRequest() throws RestoreBudgetException {
            check();
            if (requests >= limits.maxHttpRequests()) {
                throw new RestoreBudgetException("Dependency restore exceeded the maximum HTTP request limit of "
                        + limits.maxHttpRequests() + ".");
            }
            requests++;
        }

        int timeoutMillis(int maximum) throws RestoreBudgetException {
            check();
            long remainingNanos = deadlineNanos - System.nanoTime();
            long remainingMillis = Math.max(1, (remainingNanos + 999_999L) / 1_000_000L);
            return (int) Math.max(1, Math.min(maximum, remainingMillis));
        }

        void prepareRead(HttpURLConnection connection) throws RestoreBudgetException {
            connection.setReadTimeout(timeoutMillis(30_000));
        }

        void consumeBytes(long count, boolean cacheData) throws RestoreBudgetException {
            check();
            if (count > limits.maxDownloadBytes() - downloadedBytes) {
                throw new RestoreBudgetException("Dependency restore exceeded the aggregate download limit of "
                        + limits.maxDownloadBytes() + " bytes.");
            }
            downloadedBytes += count;
            if (cacheData) consumeCacheBytes(count);
        }

        void consumeCacheBytes(long count) throws RestoreBudgetException {
            check();
            if (count > limits.maxCacheBytes() - cacheBytes) {
                throw new RestoreBudgetException("Dependency restore exceeded the aggregate cache-write limit of "
                        + limits.maxCacheBytes() + " bytes.");
            }
            cacheBytes += count;
        }
    }

    private static final class JarExpansionBudget {
        private final long maximumBytes;
        private final String limitMessage;
        private long consumedBytes;

        JarExpansionBudget(long maximumBytes, String limitMessage) {
            this.maximumBytes = maximumBytes;
            this.limitMessage = limitMessage;
        }

        void consume(long count) throws IOException {
            if (count > maximumBytes - consumedBytes) throw new IOException(limitMessage);
            consumedBytes += count;
        }
    }

    private static final class RestoreBudgetException extends IOException {
        private static final long serialVersionUID = 1L;
        RestoreBudgetException(String message) { super(message); }
        RestoreBudgetException(String message, Throwable cause) { super(message, cause); }
    }

    private record LockedRoot(String version, List<String> artifacts) { }
    private record PomDependency(Dependency dependency, Set<String> exclusions) { }
    private record ParentMetadata(List<PomDependency> dependencies, Map<String, String> properties,
                                  Map<String, String> managedVersions) {
        static ParentMetadata empty() { return new ParentMetadata(List.of(), Map.of(), Map.of()); }
    }
    private record ResolvedGraph(Map<String, LockedRoot> roots, Map<String, String> artifacts) { }
    private record RemoteResponse(int status, byte[] bytes) { }
    private record DownloadResult(long bytes, String sha256) { }
}