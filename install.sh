#!/bin/sh
set -eu

if [ -z "${HOME:-}" ]; then
    printf '%s\n' 'jnew installer: HOME is not set.' >&2
    exit 1
fi
[ ! -L "$HOME" ] || { printf '%s\n' 'jnew installer: refusing a symbolic-link home directory.' >&2; exit 1; }
case $0 in */*) script_path=$0 ;; *) script_path=$(command -v "$0") ;; esac
script_dir=$(CDPATH= cd -P "$(dirname "$script_path")" 2>/dev/null && pwd) || {
    printf '%s\n' 'jnew installer: could not locate its directory.' >&2
    exit 1
}
local_dir=$HOME/.local
install_dir=$local_dir/bin
marker=$install_dir/.jnew-install
created_local=0
created_bin=0
stage=

cleanup() {
    result=$?
    if [ -n "$stage" ] && [ -d "$stage" ] && [ ! -L "$stage" ]; then rm -rf "$stage"; fi
    if [ "$result" -ne 0 ]; then
        if [ "$created_bin" -eq 1 ]; then rmdir "$install_dir" 2>/dev/null || :; fi
        if [ "$created_local" -eq 1 ]; then rmdir "$local_dir" 2>/dev/null || :; fi
    fi
    exit "$result"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

fail() { printf 'jnew installer: %s\n' "$1" >&2; exit 1; }
is_regular() { [ -f "$1" ] && [ ! -L "$1" ] && [ "$(wc -c < "$1")" -le 134217728 ]; }
hash_file() { sha256sum "$1" | awk '{ print $1 }'; }
normalize_path() {
    value=$1
    while [ "$value" != / ] && [ "${value%/}" != "$value" ]; do value=${value%/}; done
    printf '%s' "$value"
}
path_contains() {
    wanted=$(normalize_path "$install_dir")
    old_ifs=$IFS; IFS=:
    set -f
    for entry in ${PATH-}; do
        [ -n "$entry" ] || continue
        if [ "$(normalize_path "$entry")" = "$wanted" ]; then IFS=$old_ifs; set +f; return 0; fi
    done
    IFS=$old_ifs; set +f; return 1
}
read_record() {
    [ -e "$marker" ] || return 1
    is_regular "$marker" || fail "unsafe ownership marker: $marker"
    [ "$(wc -c < "$marker")" -le 4096 ] || fail 'ownership marker is too large.'
    exec 3< "$marker"
    IFS= read -r record_header <&3 || fail 'invalid ownership marker.'
    IFS= read -r record_launcher <&3 || fail 'invalid ownership marker.'
    IFS= read -r record_jar_hash <&3 || fail 'invalid ownership marker.'
    IFS= read -r record_launcher_hash <&3 || fail 'invalid ownership marker.'
    IFS= read -r record_path_added <&3 || fail 'invalid ownership marker.'
    exec 3<&-
    [ "$record_header" = JNEW_INSTALL_V1 ] || fail 'invalid ownership marker.'
    [ "$record_launcher" = jnew ] || fail 'ownership marker is for another launcher.'
    case $record_jar_hash:$record_launcher_hash in *[!0-9a-f:]*|*:*:*) fail 'invalid hashes in ownership marker.' ;; esac
    [ "${#record_jar_hash}" -eq 64 ] && [ "${#record_launcher_hash}" -eq 64 ] || fail 'invalid hashes in ownership marker.'
    [ "$record_path_added" = false ] || fail 'invalid PATH ownership flag.'
}

if [ -e "$local_dir" ] || [ -L "$local_dir" ]; then
    [ -d "$local_dir" ] && [ ! -L "$local_dir" ] || fail "refusing unsafe directory: $local_dir"
else
    mkdir "$local_dir" || fail "could not create $local_dir"
    created_local=1
fi
if [ -e "$install_dir" ] || [ -L "$install_dir" ]; then
    [ -d "$install_dir" ] && [ ! -L "$install_dir" ] || fail "refusing unsafe directory: $install_dir"
else
    mkdir "$install_dir" || fail "could not create $install_dir"
    created_bin=1
fi

source_jar=$script_dir/jnew.jar
source_launcher=$script_dir/jnew
is_regular "$source_jar" || fail "required file is missing or unsafe: $source_jar"
is_regular "$source_launcher" || fail "required file is missing or unsafe: $source_launcher"
record_exists=0
record_jar_hash=
record_launcher_hash=
if [ -e "$marker" ] || [ -L "$marker" ]; then
    read_record || fail 'invalid ownership marker.'
    record_exists=1
    [ "$record_jar_hash" = "$(hash_file "$source_jar")" ] && [ "$record_launcher_hash" = "$(hash_file "$source_launcher")" ] \
        || fail 'a different jnew release is installed; uninstall it before installing changed files.'
fi
for pair in "jnew.jar:$record_jar_hash" "jnew:$record_launcher_hash"; do
    file=${pair%%:*}; old_hash=${pair#*:}; destination=$install_dir/$file
    if [ -e "$destination" ] || [ -L "$destination" ]; then
        is_regular "$destination" || fail "refusing unsafe file: $destination"
        [ "$record_exists" -eq 1 ] || fail "refusing to overwrite an unowned file: $destination"
        [ "$(hash_file "$destination")" = "$old_hash" ] || fail "refusing to replace modified file: $destination"
    fi
done

stage=$(mktemp -d "$install_dir/.jnew-stage.XXXXXX") || fail 'could not create a staging directory.'
cp "$source_jar" "$stage/jnew.jar" || fail 'could not copy jnew.jar.'
cp "$source_launcher" "$stage/jnew" || fail 'could not copy the launcher.'
chmod 755 "$stage/jnew" || fail 'could not make the launcher executable.'
cmp -s "$source_jar" "$stage/jnew.jar" || fail 'copied JAR verification failed.'
cmp -s "$source_launcher" "$stage/jnew" || fail 'copied launcher verification failed.'
jar_hash=$(hash_file "$stage/jnew.jar")
launcher_hash=$(hash_file "$stage/jnew")
mv -f "$stage/jnew.jar" "$install_dir/jnew.jar" || fail 'could not publish jnew.jar.'
mv -f "$stage/jnew" "$install_dir/jnew" || fail 'could not publish the launcher.'
printf 'JNEW_INSTALL_V1\njnew\n%s\n%s\nfalse\n' "$jar_hash" "$launcher_hash" > "$stage/record" || fail 'could not write the ownership marker.'
mv -f "$stage/record" "$marker" || fail 'could not publish the ownership marker.'

if path_contains; then
    printf 'jnew installed to %s; that directory is already on PATH. Java 17 or newer is required.\n' "$install_dir"
else
    printf 'jnew installed to %s. Java 17 or newer is required to run it.\n' "$install_dir"
    printf 'Add this line to your shell startup file to use jnew by name:\n  export PATH="$HOME/.local/bin:$PATH"\n'
    printf '%s\n' 'For example, add it to ~/.profile (POSIX shells), ~/.bashrc (Bash), or ~/.zshrc (Zsh).'
fi
