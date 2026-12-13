#!/bin/sh
set -eu

repo_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
java_bin=$(command -v java) || { printf '%s\n' 'SKIP: Java is required for Java-command installation tests.'; exit 77; }
temp_root=$(mktemp -d "${TMPDIR:-/tmp}/jnew-install-smoke.XXXXXX")
passed=0
original_path=$PATH
cleanup() { rm -rf "$temp_root"; }
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
fail() { printf 'FAIL: %s\n' "$1" >&2; exit 1; }
pass() { passed=$((passed + 1)); printf 'PASS: %s\n' "$1"; }
hash_file() { sha256sum "$1" | awk '{ print $1 }'; }

run_cli() {
    install_home=$1; shift
    input=${JNEW_TEST_INPUT:-}
    if output=$(printf '%s\n' "$input" | HOME="$install_home" PATH="${JNEW_TEST_PATH:-$original_path}" "$java_bin" -Duser.home="$install_home" -jar "$repo_dir/jnew.jar" "$@" 2>&1); then code=0; else code=$?; fi
    return 0
}

home=$temp_root/'java home with spaces'
mkdir -p "$home"
JNEW_TEST_PATH=$original_path run_cli "$home" install
[ "$code" -eq 0 ] && [ -x "$home/.local/bin/jnew" ] && [ -f "$home/.local/bin/jnew.jar" ] || fail "Java install failed: $output"
pass 'Java install copies files and sets executable permission'
first_marker=$(cat "$home/.local/bin/.jnew-install")
JNEW_TEST_PATH="$home/.local/bin:$original_path" run_cli "$home" install
[ "$code" -eq 0 ] && [ "$first_marker" = "$(cat "$home/.local/bin/.jnew-install")" ] || fail 'Repeated Java installation was not stable.'
pass 'Java installation is repeatable and detects PATH'

installed_jar=$home/.local/bin/jnew.jar
installed_launcher=$home/.local/bin/jnew
cp "$installed_jar" "$temp_root/original-installed.jar"
printf 'user modification\n' > "$installed_jar"
JNEW_TEST_INPUT='yes' run_cli "$home" uninstall
[ "$code" -ne 0 ] && [ -f "$installed_jar" ] && [ -x "$installed_launcher" ] || fail 'Uninstall removed a user-modified JAR.'
pass 'Java uninstall preserves a user-modified installed file'

cp "$temp_root/original-installed.jar" "$installed_jar"
cp "$repo_dir/jnew" "$installed_launcher"
chmod 755 "$installed_launcher"
cp "$home/.local/bin/.jnew-install" "$temp_root/original-install-record"
record_launcher=$(sed -n '2p' "$temp_root/original-install-record")
record_launcher_hash=$(sed -n '4p' "$temp_root/original-install-record")
printf 'forged modification\n' > "$installed_jar"
forged_jar_hash=$(hash_file "$installed_jar")
printf 'JNEW_INSTALL_V1\n%s\n%s\n%s\nfalse\n' "$record_launcher" "$forged_jar_hash" "$record_launcher_hash" > "$home/.local/bin/.jnew-install"
JNEW_TEST_INPUT='yes' run_cli "$home" uninstall
[ "$code" -ne 0 ] && [ -f "$installed_jar" ] && [ -x "$installed_launcher" ] || fail 'A forged ownership marker authorized file deletion.'
pass 'Forged ownership marker cannot authorize deletion of modified files'

cp "$temp_root/original-installed.jar" "$installed_jar"
cp "$temp_root/original-install-record" "$home/.local/bin/.jnew-install"
outside=$temp_root/outside-sentinel
printf 'outside keep\n' > "$outside"
rm "$installed_launcher"
ln -s "$outside" "$installed_launcher"
JNEW_TEST_INPUT='yes' run_cli "$home" uninstall
[ "$code" -ne 0 ] && [ -L "$installed_launcher" ] && [ "$(cat "$outside")" = 'outside keep' ] || fail 'Uninstall followed or deleted a linked file.'
pass 'Uninstall refuses a linked installed file and preserves its target'
rm "$installed_launcher"
cp "$repo_dir/jnew" "$installed_launcher"
chmod 755 "$installed_launcher"

printf 'unrelated\n' > "$home/.local/bin/keep.txt"
JNEW_TEST_INPUT='yes' run_cli "$home" uninstall
[ "$code" -eq 0 ] && [ ! -e "$home/.local/bin/jnew" ] && [ -f "$home/.local/bin/keep.txt" ] || fail "Java uninstall did not preserve unrelated content: $output"
pass 'Java uninstall removes owned files and preserves unrelated files'
run_cli "$home" uninstall
[ "$code" -eq 0 ] || fail "Repeated Java uninstall failed: $output"
pass 'Repeated Java uninstall is harmless'

missing_source=$temp_root/'incomplete source'
missing_home=$temp_root/'failed install home'
mkdir -p "$missing_source" "$missing_home"
cp "$repo_dir/jnew.jar" "$missing_source/jnew.jar"
if output=$(printf '' | HOME="$missing_home" PATH="$original_path" "$java_bin" -Duser.home="$missing_home" -jar "$missing_source/jnew.jar" install 2>&1); then code=0; else code=$?; fi
[ "$code" -ne 0 ] && [ ! -e "$missing_home/.local" ] || fail 'Failed installation left partial files.'
pass 'Missing source launcher fails without leaving install directories'

bundle=$temp_root/'bootstrap bundle with spaces'
bootstrap_home=$temp_root/'bootstrap home'
mkdir -p "$bundle" "$bootstrap_home"
cp "$repo_dir/jnew.jar" "$repo_dir/jnew" "$repo_dir/install.sh" "$repo_dir/uninstall.sh" "$bundle/"
HOME="$bootstrap_home" PATH="$original_path" sh "$bundle/install.sh" > "$temp_root/bootstrap-install.out" 2>&1 || fail 'Standalone Linux install failed.'
[ -x "$bootstrap_home/.local/bin/jnew" ] && [ -f "$bootstrap_home/.local/bin/jnew.jar" ] || fail 'Standalone installer output is incomplete.'
pass 'Standalone installer handles bundle paths with spaces'
HOME="$bootstrap_home" PATH="$original_path" sh "$bundle/install.sh" > "$temp_root/bootstrap-repeat.out" 2>&1 || fail 'Repeated standalone install failed.'
pass 'Standalone installation is repeatable'
printf 'preserve me\n' > "$bootstrap_home/.local/bin/unrelated.txt"
if output=$(printf 'y\n' | HOME="$bootstrap_home" PATH="$original_path" sh "$bundle/uninstall.sh" 2>&1); then :; else fail "Standalone uninstall failed: $output"; fi
[ ! -e "$bootstrap_home/.local/bin/jnew" ] && [ -f "$bootstrap_home/.local/bin/unrelated.txt" ] || fail 'Standalone uninstall removed unrelated content.'
pass 'Standalone uninstaller preserves unrelated files'

broken_bundle=$temp_root/'broken bundle'
broken_home=$temp_root/'broken bootstrap home'
mkdir -p "$broken_bundle" "$broken_home"
cp "$repo_dir/install.sh" "$broken_bundle/install.sh"
if output=$(HOME="$broken_home" PATH="$original_path" sh "$broken_bundle/install.sh" 2>&1); then code=0; else code=$?; fi
[ "$code" -ne 0 ] && [ ! -e "$broken_home/.local" ] || fail 'Bootstrap failure left an incomplete installation directory.'
pass 'Missing bootstrap payload fails cleanly'

printf 'RESULT: %s Linux installation checks passed\n' "$passed"
