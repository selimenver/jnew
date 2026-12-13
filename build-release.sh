#!/bin/sh
set -eu
repo_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
build_root=$repo_dir/build
command -v javac >/dev/null 2>&1 || { printf '%s\n' 'A JDK 17 or newer is required.' >&2; exit 1; }
javac_path=$(readlink -f "$(command -v javac)")
jdk_bin=$(dirname "$javac_path")
java_command=$jdk_bin/java
jar_command=$jdk_bin/jar
[ -x "$java_command" ] && [ -x "$jar_command" ] || { printf '%s\n' 'The selected JDK must provide java and jar beside javac.' >&2; exit 1; }
[ -d "$repo_dir/src" ] && [ ! -L "$repo_dir/src" ] || { printf 'Refusing unsafe source directory: %s\n' "$repo_dir/src" >&2; exit 1; }
[ -d "$repo_dir/launcher-src" ] && [ ! -L "$repo_dir/launcher-src" ] || { printf 'Refusing unsafe launcher source directory: %s\n' "$repo_dir/launcher-src" >&2; exit 1; }
[ -d "$repo_dir/tools" ] && [ ! -L "$repo_dir/tools" ] || { printf 'Refusing unsafe tools directory: %s\n' "$repo_dir/tools" >&2; exit 1; }
[ -f "$repo_dir/launcher-src/RuntimeCheck.java" ] && [ ! -L "$repo_dir/launcher-src/RuntimeCheck.java" ] || { printf '%s\n' 'RuntimeCheck source is missing or unsafe.' >&2; exit 1; }
[ -f "$repo_dir/tools/JarArtifactVerifier.java" ] && [ ! -L "$repo_dir/tools/JarArtifactVerifier.java" ] || { printf '%s\n' 'JAR verifier source is missing or unsafe.' >&2; exit 1; }
[ -f "$repo_dir/MANIFEST.MF" ] && [ ! -L "$repo_dir/MANIFEST.MF" ] || { printf '%s\n' 'Release manifest is missing or unsafe.' >&2; exit 1; }
if find "$repo_dir/src" -type l -print -quit | grep -q .; then
    printf '%s\n' 'Refusing symlinked entries in the production source tree.' >&2
    exit 1
fi
if find "$repo_dir/src" -mindepth 2 -type f -name '*.java' -print -quit | grep -q .; then
    printf '%s\n' 'Nested Java source files are not part of the production source layout.' >&2
    exit 1
fi
if [ -e "$build_root" ] || [ -L "$build_root" ]; then
    [ -d "$build_root" ] && [ ! -L "$build_root" ] || { printf 'Refusing unsafe build directory: %s\n' "$build_root" >&2; exit 1; }
else
    mkdir "$build_root"
fi

stage_root=$(mktemp -d "$build_root/.release-stage.XXXXXX")
cleanup() {
    result=$?
    if [ -d "$stage_root" ] && [ ! -L "$stage_root" ]; then rm -rf -- "$stage_root"; fi
    exit "$result"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

classes=$stage_root/classes
verifier_classes=$stage_root/verifier-classes
production_sources_dir=$stage_root/production-sources
candidate_jar=$stage_root/jnew.jar
mkdir "$classes" "$verifier_classes" "$production_sources_dir"
"$javac_path" -Xlint:all -d "$verifier_classes" "$repo_dir/tools/JarArtifactVerifier.java"
find "$repo_dir/src" -maxdepth 1 -type f -name '*.java' -print | sort > "$stage_root/production-source-list"
[ -s "$stage_root/production-source-list" ] || { printf '%s\n' 'No production Java sources were found.' >&2; exit 1; }
while IFS= read -r source; do
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$source" "$production_sources_dir/$(basename "$source")"
done < "$stage_root/production-source-list"
[ -f "$repo_dir/launcher-src/RuntimeCheck.java" ] && [ ! -L "$repo_dir/launcher-src/RuntimeCheck.java" ] || { printf '%s\n' 'RuntimeCheck source is missing or unsafe.' >&2; exit 1; }
"$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow \
    "$repo_dir/launcher-src/RuntimeCheck.java" "$stage_root/RuntimeCheck.java"
"$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow \
    "$repo_dir/MANIFEST.MF" "$stage_root/MANIFEST.MF"
find "$repo_dir/src" -type f ! -name '*.java' -print | sort > "$stage_root/production-resources"
while IFS= read -r resource; do
    relative=${resource#"$repo_dir/src/"}
    destination=$classes/$relative
    mkdir -p "$(dirname "$destination")"
    "$java_command" -cp "$verifier_classes" JarArtifactVerifier copy-no-follow "$resource" "$destination"
done < "$stage_root/production-resources"
find "$production_sources_dir" -maxdepth 1 -type f -name '*.java' -print | sort > "$stage_root/production-source-list-staged"
[ -s "$stage_root/production-source-list-staged" ] || { printf '%s\n' 'No production Java sources were found.' >&2; exit 1; }
"$javac_path" --release 17 -Xlint:all -d "$classes" @"$stage_root/production-source-list-staged"
"$javac_path" --release 8 -Xlint:all -cp "$classes" -d "$classes" "$stage_root/RuntimeCheck.java"

expected_classes=$(cd "$classes" && find . -type f -name '*.class' -print | sed 's#^\./##' | sort)
if printf '%s\n' "$expected_classes" | grep -E '(^|/)(tests?/|.*RegressionChecks.*\.class$)' >/dev/null; then
    printf '%s\n' 'The clean production output contains regression-test classes.' >&2
    exit 1
fi
if [ -z "$expected_classes" ]; then
    printf '%s\n' 'The clean production output is empty.' >&2
    exit 1
fi

"$jar_command" --create --file "$candidate_jar" --manifest "$stage_root/MANIFEST.MF" -C "$classes" .
"$java_command" -cp "$verifier_classes" JarArtifactVerifier verify-output "$candidate_jar" "$classes" "$stage_root/MANIFEST.MF"
actual_classes=$("$jar_command" tf "$candidate_jar" | grep '\.class$' | sort)
if [ "$expected_classes" != "$actual_classes" ]; then
    printf '%s\n' 'The candidate JAR class inventory does not match the clean production output.' >&2
    exit 1
fi
mkdir "$stage_root/manifest-check"
(cd "$stage_root/manifest-check" && "$jar_command" xf "$candidate_jar" META-INF/MANIFEST.MF)
if ! tr -d '\r' < "$stage_root/manifest-check/META-INF/MANIFEST.MF" | grep -F -x 'Main-Class: RuntimeCheck' >/dev/null; then
    printf '%s\n' 'The candidate JAR must declare Main-Class: RuntimeCheck.' >&2
    exit 1
fi

jar_path=$repo_dir/jnew.jar
if [ -e "$jar_path" ] || [ -L "$jar_path" ]; then
    [ -f "$jar_path" ] && [ ! -L "$jar_path" ] || { printf 'Refusing unsafe JAR target: %s\n' "$jar_path" >&2; exit 1; }
fi
mv -f "$candidate_jar" "$jar_path"
printf 'Built production-only JAR: %s\n' "$jar_path"
printf 'Production class count: %s\n' "$(printf '%s\n' "$expected_classes" | wc -l | tr -d ' ')"
