#!/bin/sh
set -eu
repo_root=$(CDPATH= cd -P "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d "${TMPDIR:-/tmp}/jnew-package-regression.XXXXXX")
case "$tmp" in "${TMPDIR:-/tmp}"/jnew-package-regression.*) ;; *) printf 'Unsafe test directory: %s\n' "$tmp" >&2; exit 1 ;; esac
cleanup() {
    result=$?
    rm -rf -- "$tmp"
    exit "$result"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

fixture=$tmp/repo
mkdir -p "$fixture"
cp -R "$repo_root/src" "$repo_root/launcher-src" "$repo_root/tools" "$fixture/"
for file in build-release.sh package-linux.sh jnew.jar MANIFEST.MF jnew install.sh uninstall.sh; do
    cp "$repo_root/$file" "$fixture/$file"
done
host_jar=$tmp/host-toolchain.jar
cp "$repo_root/jnew.jar" "$host_jar"
mkdir -p "$fixture/src/resources/config"
printf 'mode=release\n' > "$fixture/src/resources/config/default.properties"

cd "$fixture"
sh ./build-release.sh
sh ./package-linux.sh
baseline_jar=$tmp/baseline.jar
cp "$fixture/jnew.jar" "$baseline_jar"
baseline_archive_hash=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')
jar_command=$(dirname "$(readlink -f "$(command -v javac)")")/jar
java_command=$(dirname "$(readlink -f "$(command -v javac)")")/java
javac_command=$(dirname "$(readlink -f "$(command -v javac)")")/javac
verifier_classes=$tmp/verifier-classes
mkdir -p "$verifier_classes"
"$javac_command" -d "$verifier_classes" "$fixture/tools/JarArtifactVerifier.java"
passed=0

host_fixture=$tmp/windows-prebuilt-fixture
mkdir -p "$host_fixture"
cp -R "$repo_root/src" "$repo_root/launcher-src" "$repo_root/tools" "$host_fixture/"
for file in package-linux.sh jnew install.sh uninstall.sh MANIFEST.MF; do
    cp "$repo_root/$file" "$host_fixture/$file"
done
host_jar_hash=$(sha256sum "$host_jar" | awk '{print $1}')
(cd "$host_fixture" && sh ./package-linux.sh --prebuilt-jar "$host_jar" --sha256 "$host_jar_hash")
tar -xOf "$host_fixture/dist/jnew-linux.tar.gz" jnew-linux/jnew.jar > "$tmp/windows-prebuilt-packaged.jar"
cmp "$host_jar" "$tmp/windows-prebuilt-packaged.jar"
passed=$((passed + 1))
printf '%s\n' 'PASS: Exact Windows-built JAR packages on Linux with its expected hash'

assert() {
    name=$1
    shift
    if ! "$@"; then
        printf 'FAIL: %s\n' "$name" >&2
        exit 1
    fi
    passed=$((passed + 1))
    printf 'PASS: %s\n' "$name"
}

restore_jar() {
    cp "$baseline_jar" "$fixture/jnew.jar"
}

create_mutated_jar() {
    mutation=$1
    work=$(mktemp -d "$tmp/mutation.XXXXXX")
    (cd "$work" && "$jar_command" xf "$baseline_jar")
    case "$mutation" in
        class)
            printf '\001' >> "$work/Main.class"
            ;;
        resource)
            printf 'mode=modified\n' > "$work/resources/config/default.properties"
            ;;
        missing)
            rm "$work/Main.class"
            ;;
        resource-extra)
            printf 'unexpected\n' > "$work/rogue.properties"
            ;;
        test-entry)
            printf 'not a production class\n' > "$work/InstallationCommandRegressionChecks.class"
            ;;
        *)
            printf 'Unknown mutation: %s\n' "$mutation" >&2
            exit 2
            ;;
    esac
    "$jar_command" --create --file "$fixture/jnew.jar" --manifest "$fixture/MANIFEST.MF" -C "$work" .
}

expect_failure_preserves_archive() {
    name=$1
    if sh "$fixture/package-linux.sh" > "$tmp/package-error.log" 2>&1; then
        printf 'FAIL: %s (packaging unexpectedly succeeded)\n' "$name" >&2
        exit 1
    fi
    actual=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')
    if [ "$actual" != "$baseline_archive_hash" ]; then
        printf 'FAIL: %s (existing archive changed)\n' "$name" >&2
        exit 1
    fi
    passed=$((passed + 1))
    printf 'PASS: %s; existing archive preserved\n' "$name"
}

expect_prebuilt_failure_preserves_archive() {
    name=$1
    jar_path=$2
    expected_hash=$3
    if sh "$fixture/package-linux.sh" --prebuilt-jar "$jar_path" --sha256 "$expected_hash" > "$tmp/package-error.log" 2>&1; then
        printf 'FAIL: %s (packaging unexpectedly succeeded)\n' "$name" >&2
        exit 1
    fi
    actual=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')
    if [ "$actual" != "$baseline_archive_hash" ]; then
        printf 'FAIL: %s (existing archive changed)\n' "$name" >&2
        exit 1
    fi
    passed=$((passed + 1))
    printf 'PASS: %s; existing archive preserved\n' "$name"
}

baseline_jar_hash=$(sha256sum "$baseline_jar" | awk '{print $1}')
sh "$fixture/package-linux.sh" --prebuilt-jar "$baseline_jar" --sha256 "$baseline_jar_hash"
tar -xOf "$fixture/dist/jnew-linux.tar.gz" jnew-linux/jnew.jar > "$tmp/prebuilt-packaged.jar"
cmp "$baseline_jar" "$tmp/prebuilt-packaged.jar"
passed=$((passed + 1))
printf '%s\n' 'PASS: Valid prebuilt production JAR is packaged byte-for-byte'
baseline_archive_hash=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')

expect_prebuilt_failure_preserves_archive 'Prebuilt JAR with an incorrect expected hash is rejected' \
    "$baseline_jar" '0000000000000000000000000000000000000000000000000000000000000000'
if sh "$fixture/package-linux.sh" --prebuilt-jar "$baseline_jar" > "$tmp/package-error.log" 2>&1; then
    printf '%s\n' 'FAIL: Prebuilt mode accepted a missing expected hash' >&2
    exit 1
fi
[ "$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')" = "$baseline_archive_hash" ]
passed=$((passed + 1))
printf '%s\n' 'PASS: Prebuilt mode requires an expected SHA-256'

restore_jar
create_mutated_jar class
expect_prebuilt_failure_preserves_archive 'Modified prebuilt JAR with the original hash is rejected' \
    "$fixture/jnew.jar" "$baseline_jar_hash"
restore_jar

prebuilt_link=$tmp/prebuilt-link.jar
ln -s "$baseline_jar" "$prebuilt_link"
expect_prebuilt_failure_preserves_archive 'Symlinked prebuilt JAR input is rejected' \
    "$prebuilt_link" "$baseline_jar_hash"

for mutation in class resource missing resource-extra test-entry; do
    restore_jar
    create_mutated_jar "$mutation"
    case "$mutation" in
        class) label='Modified class bytes with unchanged class inventory are rejected' ;;
        resource) label='Modified production resource bytes are rejected' ;;
        missing) label='Missing production class entry is rejected' ;;
        resource-extra) label='Unexpected resource entry is rejected' ;;
        test-entry) label='Unexpected regression-test class entry is rejected' ;;
    esac
    expect_failure_preserves_archive "$label"
done

foreign_work=$(mktemp -d "$tmp/foreign-toolchain.XXXXXX")
(cd "$foreign_work" && "$jar_command" xf "$host_jar")
mkdir -p "$foreign_work/resources/config"
printf 'mode=release\n' > "$foreign_work/resources/config/default.properties"
foreign_jar=$tmp/foreign-toolchain-aligned-manifest.jar
"$jar_command" --create --file "$foreign_jar" --manifest "$fixture/MANIFEST.MF" -C "$foreign_work" .
if ! "$java_command" -cp "$verifier_classes" JarArtifactVerifier compare "$baseline_jar" "$foreign_jar" >/dev/null 2>&1; then
    restore_jar
    cp "$foreign_jar" "$fixture/jnew.jar"
    expect_failure_preserves_archive 'Different compiler bytecode is rejected across packaging runs'
    foreign_hash=$(sha256sum "$foreign_jar" | awk '{print $1}')
    sh "$fixture/package-linux.sh" --prebuilt-jar "$foreign_jar" --sha256 "$foreign_hash"
    tar -xOf "$fixture/dist/jnew-linux.tar.gz" jnew-linux/jnew.jar > "$tmp/foreign-packaged.jar"
    cmp "$foreign_jar" "$tmp/foreign-packaged.jar"
    passed=$((passed + 1))
    printf '%s\n' 'PASS: Prebuilt JAR with different compiler bytecode is accepted by hash and inventory'
    baseline_archive_hash=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')
else
    printf '%s\n' 'SKIP: Compiler output mismatch regression (host JAR matches the Linux compiler byte-for-byte)'
fi

restore_jar
replacement=$tmp/replacement.jar
printf 'not a jar\n' > "$replacement"
wrappers=$tmp/wrappers
mkdir "$wrappers"
real_tar=$(command -v tar)
cat > "$wrappers/tar" <<'EOF'
#!/bin/sh
if [ "$1" = "-czf" ] && [ ! -e "$JNEW_PACKAGE_RACE_MARKER" ]; then
    cp -- "$JNEW_PACKAGE_RACE_REPLACEMENT" "$JNEW_PACKAGE_RACE_INPUT"
    : > "$JNEW_PACKAGE_RACE_MARKER"
fi
exec "$JNEW_PACKAGE_REAL_TAR" "$@"
EOF
chmod 755 "$wrappers/tar"
JNEW_PACKAGE_REAL_TAR=$real_tar \
JNEW_PACKAGE_RACE_INPUT=$fixture/jnew.jar \
JNEW_PACKAGE_RACE_REPLACEMENT=$replacement \
JNEW_PACKAGE_RACE_MARKER=$tmp/replaced \
PATH=$wrappers:$PATH sh "$fixture/package-linux.sh"
tar -xOf "$fixture/dist/jnew-linux.tar.gz" jnew-linux/jnew.jar > "$tmp/packaged.jar"
cmp "$baseline_jar" "$tmp/packaged.jar"
assert 'Replacing the source JAR after validation does not change the archived verified JAR' test -f "$tmp/replaced"
restore_jar
baseline_archive_hash=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')

replacement_input=$fixture/jnew.jar
JNEW_PACKAGE_REAL_TAR=$real_tar \
JNEW_PACKAGE_RACE_INPUT=$replacement_input \
JNEW_PACKAGE_RACE_REPLACEMENT=$replacement \
JNEW_PACKAGE_RACE_MARKER=$tmp/prebuilt-source-replaced \
PATH=$wrappers:$PATH sh "$fixture/package-linux.sh" --prebuilt-jar "$replacement_input" --sha256 "$baseline_jar_hash"
tar -xOf "$fixture/dist/jnew-linux.tar.gz" jnew-linux/jnew.jar > "$tmp/prebuilt-source-race.jar"
cmp "$baseline_jar" "$tmp/prebuilt-source-race.jar"
passed=$((passed + 1))
printf '%s\n' 'PASS: Replacing the prebuilt source after staging preserves the verified copy'
restore_jar
baseline_archive_hash=$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')

stage_wrappers=$tmp/stage-wrappers
mkdir "$stage_wrappers"
cat > "$stage_wrappers/tar" <<'EOF'
#!/bin/sh
if [ "$1" = "-czf" ] && [ ! -e "$JNEW_PACKAGE_RACE_MARKER" ]; then
    stage_root=${2%/*}
    cp -- "$JNEW_PACKAGE_RACE_REPLACEMENT" "$stage_root/jnew-linux/jnew.jar"
    : > "$JNEW_PACKAGE_RACE_MARKER"
fi
exec "$JNEW_PACKAGE_REAL_TAR" "$@"
EOF
chmod 755 "$stage_wrappers/tar"
if JNEW_PACKAGE_REAL_TAR=$real_tar \
    JNEW_PACKAGE_RACE_REPLACEMENT=$replacement \
    JNEW_PACKAGE_RACE_MARKER=$tmp/prebuilt-stage-replaced \
    PATH=$stage_wrappers:$PATH \
    sh "$fixture/package-linux.sh" --prebuilt-jar "$baseline_jar" --sha256 "$baseline_jar_hash" \
    > "$tmp/stage-race.log" 2>&1; then
    printf '%s\n' 'FAIL: Staged prebuilt JAR replacement was not detected' >&2
    exit 1
fi
[ "$(sha256sum "$fixture/dist/jnew-linux.tar.gz" | awk '{print $1}')" = "$baseline_archive_hash" ]
passed=$((passed + 1))
printf '%s\n' 'PASS: Staged JAR replacement before archiving is detected and prior archive preserved'

mv "$fixture/jnew.jar" "$tmp/jnew.jar.saved"
ln -s "$baseline_jar" "$fixture/jnew.jar"
expect_failure_preserves_archive 'Symlinked JAR input is rejected'
rm "$fixture/jnew.jar"
mv "$tmp/jnew.jar.saved" "$fixture/jnew.jar"

mv "$fixture/dist" "$tmp/dist.saved"
outside=$tmp/outside
mkdir "$outside"
cp "$tmp/dist.saved/jnew-linux.tar.gz" "$outside/sentinel.tar.gz"
outside_hash=$(sha256sum "$outside/sentinel.tar.gz" | awk '{print $1}')
ln -s "$outside" "$fixture/dist"
if sh "$fixture/package-linux.sh" > "$tmp/symlink-dist.log" 2>&1; then
    printf '%s\n' 'FAIL: symlinked dist directory was accepted' >&2
    exit 1
fi
[ "$(sha256sum "$outside/sentinel.tar.gz" | awk '{print $1}')" = "$outside_hash" ]
rm "$fixture/dist"
mv "$tmp/dist.saved" "$fixture/dist"
passed=$((passed + 1))
printf '%s\n' 'PASS: Symlinked dist directory is rejected without changing its target'

printf 'RESULT: %s Linux package artifact regression checks passed\n' "$passed"
