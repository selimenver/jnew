#!/bin/sh
set -eu

if [ -z "${HOME:-}" ]; then printf '%s\n' 'jnew uninstaller: HOME is not set.' >&2; exit 1; fi
case $0 in */*) script_path=$0 ;; *) script_path=$(command -v "$0") ;; esac
script_dir=$(CDPATH= cd -P "$(dirname "$script_path")" 2>/dev/null && pwd) || { printf '%s\n' 'jnew uninstaller: could not locate its directory.' >&2; exit 1; }
local_dir=$HOME/.local
if [ -L "$HOME" ] || { [ -e "$local_dir" ] && { [ ! -d "$local_dir" ] || [ -L "$local_dir" ]; }; }; then
    printf '%s\n' 'jnew uninstaller: refusing an unsafe home or .local directory.' >&2
    exit 1
fi
install_dir=$HOME/.local/bin
marker=$install_dir/.jnew-install
if [ ! -e "$install_dir" ] && [ ! -L "$install_dir" ]; then printf '%s\n' 'jnew is not installed.'; exit 0; fi
[ -d "$install_dir" ] && [ ! -L "$install_dir" ] || { printf '%s\n' 'jnew uninstaller: refusing an unsafe installation directory.' >&2; exit 1; }
[ -f "$marker" ] && [ ! -L "$marker" ] || { printf '%s\n' 'jnew uninstaller: no valid jnew ownership marker; refusing to delete files.' >&2; exit 1; }
[ "$(wc -c < "$marker")" -le 4096 ] || { printf '%s\n' 'jnew uninstaller: ownership marker is too large.' >&2; exit 1; }
exec 3< "$marker"
IFS= read -r header <&3 || exit 1
IFS= read -r launcher <&3 || exit 1
IFS= read -r jar_hash <&3 || exit 1
IFS= read -r launcher_hash <&3 || exit 1
IFS= read -r path_added <&3 || exit 1
exec 3<&-
[ "$header" = JNEW_INSTALL_V1 ] && [ "$launcher" = jnew ] && [ "$path_added" = false ] || { printf '%s\n' 'jnew uninstaller: invalid ownership marker.' >&2; exit 1; }
case $jar_hash:$launcher_hash in *[!0-9a-f:]*|*:*:*) printf '%s\n' 'jnew uninstaller: invalid ownership hashes.' >&2; exit 1 ;; esac
[ "${#jar_hash}" -eq 64 ] && [ "${#launcher_hash}" -eq 64 ] || { printf '%s\n' 'jnew uninstaller: invalid ownership hashes.' >&2; exit 1; }

printf 'Remove jnew-owned files from %s? [y/N] ' "$install_dir"
IFS= read -r answer || answer=
case $answer in y|Y|yes|YES|Yes) ;; *) printf '%s\n' 'Uninstallation cancelled.'; exit 1 ;; esac
hash_file() { sha256sum "$1" | awk '{ print $1 }'; }
for pair in "jnew.jar:$jar_hash" "jnew:$launcher_hash"; do
    file=${pair%%:*}; expected=${pair#*:}; source=$script_dir/$file
    [ -f "$source" ] && [ ! -L "$source" ] || { printf 'jnew uninstaller: required release file is missing or unsafe: %s\n' "$source" >&2; exit 1; }
    [ "$(hash_file "$source")" = "$expected" ] || { printf '%s\n' 'jnew uninstaller: ownership record does not match this release; refusing to delete files.' >&2; exit 1; }
done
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
for pair in "jnew.jar:$jar_hash" "jnew:$launcher_hash"; do
    file=${pair%%:*}; expected=${pair#*:}; destination=$install_dir/$file
    if [ -e "$destination" ] || [ -L "$destination" ]; then
        [ -f "$destination" ] && [ ! -L "$destination" ] || { printf 'jnew uninstaller: preserving unsafe file: %s\n' "$destination" >&2; exit 1; }
        [ "$(wc -c < "$destination")" -le 134217728 ] || { printf 'jnew uninstaller: preserving oversized file: %s\n' "$destination" >&2; exit 1; }
        [ "$(hash_file "$destination")" = "$expected" ] || { printf 'jnew uninstaller: preserving modified file: %s\n' "$destination" >&2; exit 1; }
    fi
done
rm -f "$install_dir/jnew.jar" "$install_dir/jnew" "$marker"
rmdir "$install_dir" 2>/dev/null || :
printf '%s\n' 'jnew-owned files were removed; unrelated files were preserved.'
if path_contains; then printf '%s\n' 'The directory remains on PATH (it was not added automatically by jnew). Remove your own PATH entry if desired.'; fi
