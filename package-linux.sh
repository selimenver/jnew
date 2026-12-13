#!/bin/sh
set -eu
repo_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
dist_dir=$repo_dir/dist
prebuilt_jar_arg=
expected_sha256=
prebuilt_jar_set=0
sha256_set=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --prebuilt-jar)
            [ "$prebuilt_jar_set" -eq 0 ] && [ "$#" -ge 2 ] || {
                printf '%s\n' 'Usage: package-linux.sh [--prebuilt-jar PATH --sha256 HASH]' >&2
                exit 2
            }
            prebuilt_jar_arg=$2
            prebuilt_jar_set=1
            shift 2
            ;;
        --sha256)
            [ "$sha256_set" -eq 0 ] && [ "$#" -ge 2 ] || {
                printf '%s\n' 'Usage: package-linux.sh [--prebuilt-jar PATH --sha256 HASH]' >&2
                exit 2
            }
            expected_sha256=$2
            sha256_set=1
            shift 2
            ;;
        *)
            printf 'Unknown packaging argument: %s\nUsage: package-linux.sh [--prebuilt-jar PATH --sha256 HASH]\n' "$1" >&2
            exit 2
            ;;
    esac
done
if [ "$prebuilt_jar_set" -eq 1 ] || [ "$sha256_set" -eq 1 ]; then
    [ "$prebuilt_jar_set" -eq 1 ] && [ "$sha256_set" -eq 1 ] &&
        [ -n "$prebuilt_jar_arg" ] && [ -n "$expected_sha256" ] || {
        printf '%s\n' 'Both --prebuilt-jar and --sha256 are required together.' >&2
        exit 2
    }
    case "$expected_sha256" in
        *[!0123456789abcdefABCDEF]*|'')
            printf '%s\n' '--sha256 must be exactly 64 hexadecimal characters.' >&2
            exit 2
            ;;
    esac
    [ "${#expected_sha256}" -eq 64 ] || {
        printf '%s\n' '--sha256 must be exactly 64 hexadecimal characters.' >&2
        exit 2
    }
    expected_sha256=$(printf '%s' "$expected_sha256" | tr '[:upper:]' '[:lower:]')
    case "$prebuilt_jar_arg" in
        /*) prebuilt_jar=$prebuilt_jar_arg ;;
        *) prebuilt_jar=$(pwd -L)/$prebuilt_jar_arg ;;
    esac
else
    prebuilt_jar=
fi

if [ -L "$dist_dir" ]; then
    printf 'Refusing symlinked package directory: %s\n' "$dist_dir" >&2
    exit 1
fi
if [ -e "$dist_dir" ]; then
    [ -d "$dist_dir" ] || { printf 'Package path is not a directory: %s\n' "$dist_dir" >&2; exit 1; }
else
    mkdir "$dist_dir"
fi
cd "$dist_dir"
if [ -L "$dist_dir" ] || [ "$(pwd -P)" != "$dist_dir" ]; then
    printf 'Package output path changed during setup: %s\n' "$dist_dir" >&2
    exit 1
fi

command -v javac >/dev/null 2>&1 || { printf '%s\n' 'A JDK 17 or newer is required.' >&2; exit 1; }
javac_path=$(readlink -f "$(command -v javac)")
jdk_bin=$(dirname "$javac_path")
java_command=$jdk_bin/java
jar_command=$jdk_bin/jar
[ -x "$java_command" ] && [ -x "$jar_command" ] || { printf '%s\n' 'The selected JDK must provide java and jar beside javac.' >&2; exit 1; }

stage_root=$(mktemp -d '.linux-stage.XXXXXX')
stage=$stage_root/jnew-linux
production_sources_dir=$stage_root/production-sources
production_classes=$stage_root/production-classes
verifier_classes=$stage_root/verifier-classes
expected_jar=$stage_root/expected-jnew.jar
verified_prebuilt_jar=$stage_root/verified-prebuilt.jar
archive_jar_check=$stage_root/archive-jnew.jar
temporary_archive=$stage_root/package.tar.gz
cleanup() {
    result=$?
    if [ -d "$stage_root" ] && [ ! -L "$stage_root" ]; then rm -rf -- "$stage_root"; fi
    exit "$result"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
mkdir "$stage" "$production_sources_dir" "$production_classes" "$verifier_classes"

for directory in "$repo_dir/src" "$repo_dir/launcher-src" "$repo_dir/tools"; do
    [ -d "$directory" ] && [ ! -L "$directory" ] || { printf 'Refusing unsafe source directory: %s\n' "$directory" >&2; exit 1; }
done
for file in "$repo_dir/MANIFEST.MF" "$repo_dir/launcher-src/RuntimeCheck.java" "$repo_dir/tools/JarArtifactVerifier.java"; do
    [ -f "$file" ] && [ ! -L "$file" ] || { printf 'Required release source is missing or unsafe: %s\n' "$file" >&2; exit 1; }
done
if find "$repo_dir/src" -type l -print -quit | grep -q .; then
    printf '%s\n' 'Refusing symlinked entries in the production source tree.' >&2
    exit 1
fi
if find "$repo_dir/src" -mindepth 2 -type f -name '*.java' -print -quit | grep -q .; then
    printf '%s\n' 'Nested Java source files are not part of the production source layout.' >&2
    exit 1
fi

"$javac_path" -Xlint:all -d "$verifier_classes" "$repo_dir/tools/JarArtifactVerifier.java"
find "$repo_dir/src" -maxdepth 1 -type f -name '*.java' -print | sort > "$stage_root/production-source-list"
[ -s "$stage_root/production-source-list" ] || { printf '%s\n' 'No production Java sources were found.' >&2; exit 1; }
while IFS= read -r source; do
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$source" "$production_sources_dir/$(basename "$source")"
done < "$stage_root/production-source-list"
"$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow \
    "$repo_dir/launcher-src/RuntimeCheck.java" "$stage_root/RuntimeCheck.java"
"$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow \
    "$repo_dir/MANIFEST.MF" "$stage_root/MANIFEST.MF"

find "$repo_dir/src" -type f ! -name '*.java' -print | sort > "$stage_root/production-resources"
while IFS= read -r resource; do
    relative=${resource#"$repo_dir/src/"}
    destination=$production_classes/$relative
    mkdir -p "$(dirname "$destination")"
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$resource" "$destination"
done < "$stage_root/production-resources"

find "$production_sources_dir" -maxdepth 1 -type f -name '*.java' -print | sort > "$stage_root/staged-sources"
"$javac_path" --release 17 -Xlint:all -d "$production_classes" @"$stage_root/staged-sources"
"$javac_path" --release 8 -Xlint:all -cp "$production_classes" -d "$production_classes" "$stage_root/RuntimeCheck.java"

expected_classes=$(cd "$production_classes" && find . -type f -name '*.class' -print | sed 's#^\./##' | sort)
printf '%s\n' "$expected_classes" | grep -E '(^|/)(tests?/|.*RegressionChecks.*\.class$)' >/dev/null && {
    printf '%s\n' 'The clean production output contains regression-test classes.' >&2
    exit 1
}
[ -n "$expected_classes" ] || { printf '%s\n' 'The clean production output is empty.' >&2; exit 1; }

if [ -n "$prebuilt_jar" ]; then
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$prebuilt_jar" "$verified_prebuilt_jar"
    actual_sha256=$("$java_command" -cp "$verifier_classes" JarArtifactVerifier sha256-file "$verified_prebuilt_jar")
    [ "$actual_sha256" = "$expected_sha256" ] || {
        printf '%s\n' 'Prebuilt JAR SHA-256 does not match --sha256.' >&2
        exit 1
    }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-prebuilt \
        "$verified_prebuilt_jar" "$production_classes" "$stage_root/MANIFEST.MF"
else
    "$jar_command" --create --file "$expected_jar" --manifest "$stage_root/MANIFEST.MF" -C "$production_classes" .
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-output \
        "$expected_jar" "$production_classes" "$stage_root/MANIFEST.MF"
fi

for file in jnew install.sh uninstall.sh; do
    source=$repo_dir/$file
    [ -f "$source" ] && [ ! -L "$source" ] || { printf 'Required Linux release file is missing or unsafe: %s\n' "$source" >&2; exit 1; }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$source" "$stage/$file"
done
if [ -n "$prebuilt_jar" ]; then
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$verified_prebuilt_jar" "$stage/jnew.jar"
    staged_sha256=$("$java_command" -cp "$verifier_classes" JarArtifactVerifier sha256-file "$stage/jnew.jar")
    [ "$staged_sha256" = "$expected_sha256" ] || {
        printf '%s\n' 'Staged prebuilt JAR changed during copying.' >&2
        exit 1
    }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-prebuilt \
        "$stage/jnew.jar" "$production_classes" "$stage_root/MANIFEST.MF"
else
    source=$repo_dir/jnew.jar
    [ -f "$source" ] && [ ! -L "$source" ] || { printf 'Required Linux release file is missing or unsafe: %s\n' "$source" >&2; exit 1; }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$repo_dir/jnew.jar" "$stage/jnew.jar"
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier compare "$expected_jar" "$stage/jnew.jar"
fi
chmod 755 "$stage/jnew" "$stage/install.sh" "$stage/uninstall.sh"

archive=jnew-linux.tar.gz
if [ -e "$archive" ] || [ -L "$archive" ]; then
    [ -f "$archive" ] && [ ! -L "$archive" ] || { printf 'Refusing unsafe existing archive: %s/%s\n' "$dist_dir" "$archive" >&2; exit 1; }
fi
if [ -e "$temporary_archive" ] || [ -L "$temporary_archive" ]; then
    printf 'Temporary archive path unexpectedly exists: %s\n' "$temporary_archive" >&2
    exit 1
fi
if [ -n "$prebuilt_jar" ]; then
    staged_sha256=$("$java_command" -cp "$verifier_classes" JarArtifactVerifier sha256-file "$stage/jnew.jar")
    [ "$staged_sha256" = "$expected_sha256" ] || {
        printf '%s\n' 'Staged prebuilt JAR changed before archive creation.' >&2
        exit 1
    }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-prebuilt \
        "$stage/jnew.jar" "$production_classes" "$stage_root/MANIFEST.MF"
fi
tar -czf "$temporary_archive" -C "$stage_root" jnew-linux
listing=$(tar -tzf "$temporary_archive")
for expected in jnew-linux/ jnew-linux/jnew.jar jnew-linux/jnew jnew-linux/install.sh jnew-linux/uninstall.sh; do
    printf '%s\n' "$listing" | grep -F -x "$expected" >/dev/null || { printf 'Linux archive is missing expected entry: %s\n' "$expected" >&2; exit 1; }
done
[ "$(printf '%s\n' "$listing" | wc -l | tr -d ' ')" -eq 5 ] || { printf '%s\n' 'Linux archive contains unexpected entries.' >&2; exit 1; }
details=$(tar -tvzf "$temporary_archive")
for executable in jnew-linux/jnew jnew-linux/install.sh jnew-linux/uninstall.sh; do
    mode=$(printf '%s\n' "$details" | awk -v path="$executable" '$NF == path { print substr($1, 1, 10) }')
    [ "$mode" = '-rwxr-xr-x' ] || { printf 'Linux archive executable-bit verification failed for %s (mode: %s).\n' "$executable" "$mode" >&2; exit 1; }
done
tar -xOf "$temporary_archive" jnew-linux/jnew.jar > "$archive_jar_check"
if [ -n "$prebuilt_jar" ]; then
    archive_sha256=$("$java_command" -cp "$verifier_classes" JarArtifactVerifier sha256-file "$archive_jar_check")
    [ "$archive_sha256" = "$expected_sha256" ] || {
        printf '%s\n' 'Archived prebuilt JAR does not match --sha256.' >&2
        exit 1
    }
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-prebuilt \
        "$archive_jar_check" "$production_classes" "$stage_root/MANIFEST.MF"
else
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier compare "$expected_jar" "$archive_jar_check"
fi
if [ -e "$archive" ] || [ -L "$archive" ]; then
    [ -f "$archive" ] && [ ! -L "$archive" ] || { printf 'Refusing unsafe existing archive: %s/%s\n' "$dist_dir" "$archive" >&2; exit 1; }
fi
if [ -L "$dist_dir" ] || [ "$(pwd -P)" != "$dist_dir" ]; then
    printf 'Package output path changed before publication: %s\n' "$dist_dir" >&2
    exit 1
fi
mv -fT -- "$temporary_archive" "$archive"
temporary_archive=
printf 'Created %s/%s\n' "$dist_dir" "$archive"
