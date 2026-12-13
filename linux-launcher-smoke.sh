#!/bin/sh
set -eu

repo_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
temp_root=$(mktemp -d "${TMPDIR:-/tmp}/jnew-linux-smoke.XXXXXX")
cleanup() {
    rm -rf "$temp_root"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

passed=0
fail() {
    printf 'FAIL: %s\n' "$1" >&2
    exit 1
}
pass() {
    passed=$((passed + 1))
    printf 'PASS: %s\n' "$1"
}

launcher_dir=$temp_root/'launcher path with spaces'
work_dir=$temp_root/'working directory with spaces'
mkdir -p "$launcher_dir" "$work_dir"
cp "$repo_dir/jnew" "$launcher_dir/jnew"
cp "$repo_dir/jnew.jar" "$launcher_dir/jnew.jar"
chmod +x "$launcher_dir/jnew"

help_output=$(cd "$work_dir" && "$launcher_dir/jnew" --help 2>&1) || fail 'help command'
case $help_output in *'Usage:'*) pass 'help from another working directory with spaces' ;; *) fail 'help output did not contain Usage:' ;; esac

fake_bin=$temp_root/fake-bin
mkdir -p "$fake_bin"
cat > "$fake_bin/java" <<'FAKEJAVA'
#!/bin/sh
printf '%s\n' "$@" > "$JNEW_TEST_ARGUMENTS_FILE"
exit "${JNEW_TEST_EXIT_CODE:-0}"
FAKEJAVA
chmod +x "$fake_bin/java"
arguments_file=$temp_root/arguments.txt
export JNEW_TEST_ARGUMENTS_FILE=$arguments_file
original_path=$PATH
export PATH="$fake_bin:$original_path"
special_argument='space & ; * [brackets] $value "quoted"'
if (cd "$work_dir" && "$launcher_dir/jnew" new console -n "$special_argument" --git); then
    :
else
    fail 'forwarded argument invocation'
fi
expected=$launcher_dir/jnew.jar
{
    printf '%s\n' -jar
    printf '%s\n' "$expected"
    printf '%s\n' new console -n "$special_argument" --git
} > "$temp_root/expected-arguments.txt"
cmp "$temp_root/expected-arguments.txt" "$arguments_file" >/dev/null 2>&1 || fail 'argument boundaries or content changed'
pass 'argument forwarding preserves spaces and shell characters'

if "$launcher_dir/jnew" --version >/dev/null 2>&1; then
    pass 'successful Java exit status'
else
    fail 'successful Java exit status'
fi
export JNEW_TEST_EXIT_CODE=23
if "$launcher_dir/jnew" --version >/dev/null 2>&1; then
    fail 'Java exit status was not propagated'
else
    exit_code=$?
    [ "$exit_code" -eq 23 ] || fail "expected exit status 23, got $exit_code"
    pass 'Java exit status propagated'
fi

missing_jar_dir=$temp_root/'missing jar'
mkdir -p "$missing_jar_dir"
cp "$repo_dir/jnew" "$missing_jar_dir/jnew"
chmod +x "$missing_jar_dir/jnew"
if PATH=$fake_bin "$missing_jar_dir/jnew" --help > "$temp_root/missing-jar.out" 2>&1; then
    fail 'missing JAR was accepted'
else
    grep 'Expected JAR not found' "$temp_root/missing-jar.out" >/dev/null || fail 'missing JAR error was unclear'
    pass 'missing JAR reports a helpful error'
fi

if PATH="$temp_root/no-java" "$launcher_dir/jnew" --help > "$temp_root/missing-java.out" 2>&1; then
    fail 'missing Java was accepted'
else
    grep 'Java was not found' "$temp_root/missing-java.out" >/dev/null || fail 'missing Java error was unclear'
    pass 'missing Java reports a helpful error'
fi

printf 'RESULT: %s checks passed\n' "$passed"
