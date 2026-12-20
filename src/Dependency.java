import java.io.IOException;
import java.util.regex.Pattern;

/** A fixed-version Maven Central coordinate. */
record Dependency(String groupId, String artifactId, String version) implements Comparable<Dependency> {
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]*(\\.[A-Za-z0-9_][A-Za-z0-9_-]*)*");
    private static final Pattern ARTIFACT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}");

    static Dependency parse(String coordinate) throws IOException {
        String[] parts = coordinate == null ? new String[0] : coordinate.split(":", -1);
        if (parts.length != 3) throw new IOException("Expected a fixed dependency coordinate in group:artifact:version form.");
        return of(parts[0], parts[1], parts[2]);
    }

    static String parseKey(String key) throws IOException {
        String[] parts = key == null ? new String[0] : key.split(":", -1);
        if (parts.length != 2) throw new IOException("Dependency keys must use group:artifact form: " + key);
        validateGroup(parts[0]);
        validateArtifact(parts[1]);
        return parts[0] + ":" + parts[1];
    }

    static String parseExclusionKey(String key) throws IOException {
        String[] parts = key == null ? new String[0] : key.split(":", -1);
        if (parts.length != 2) throw new IOException("Dependency exclusions must use group:artifact form: " + key);
        if (!parts[0].equals("*")) validateGroup(parts[0]);
        if (!parts[1].equals("*")) validateArtifact(parts[1]);
        return parts[0] + ":" + parts[1];
    }

    static Dependency fromKeyAndVersion(String key, String version) throws IOException {
        String validKey = parseKey(key);
        return parse(validKey + ":" + version);
    }

    static Dependency of(String groupId, String artifactId, String version) throws IOException {
        validateGroup(groupId);
        validateArtifact(artifactId);
        validateVersion(version);
        return new Dependency(groupId, artifactId, version);
    }

    static void validateVersion(String version) throws IOException {
        if (version == null || !VERSION.matcher(version).matches()
                || version.equalsIgnoreCase("LATEST") || version.equalsIgnoreCase("RELEASE")
                || version.equalsIgnoreCase("SNAPSHOT") || version.toUpperCase(java.util.Locale.ROOT).endsWith("-SNAPSHOT")) {
            throw new IOException("Invalid fixed dependency version '" + CommandParser.safeDisplay(String.valueOf(version))
                    + "'. Version ranges, placeholders, and SNAPSHOT versions are not supported.");
        }
    }

    private static void validateGroup(String groupId) throws IOException {
        if (groupId == null || !GROUP.matcher(groupId).matches()) {
            throw new IOException("Invalid dependency group id '" + CommandParser.safeDisplay(String.valueOf(groupId)) + "'.");
        }
    }

    private static void validateArtifact(String artifactId) throws IOException {
        if (artifactId == null || !ARTIFACT.matcher(artifactId).matches()) {
            throw new IOException("Invalid dependency artifact id '" + CommandParser.safeDisplay(String.valueOf(artifactId)) + "'.");
        }
    }

    String key() { return groupId + ":" + artifactId; }
    String coordinate() { return key() + ":" + version; }
    String repositoryPath(String extension) { return groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + "." + extension; }
    String cacheRelativePath(String extension) { return groupId.replace('.', java.io.File.separatorChar) + java.io.File.separator + artifactId + java.io.File.separator + version + java.io.File.separator + artifactId + "-" + version + "." + extension; }

    @Override public int compareTo(Dependency other) { return coordinate().compareTo(other.coordinate()); }
}