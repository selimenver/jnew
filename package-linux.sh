#!/bin/sh
set -eu
repo_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
dist_dir=$repo_dir/dist
mkdir -p "$dist_dir"
stage_root=$(mktemp -d "$dist_dir/.linux-stage.XXXXXX")
stage=$stage_root/jnew-linux
mkdir "$stage"
archive=$dist_dir/jnew-linux.tar.gz
temporary_archive=$(mktemp "$dist_dir/.jnew-linux-package.XXXXXX")
cleanup() {
    result=$?
    [ ! -d "$stage_root" ] || rm -rf "$stage_root"
    [ ! -f "$temporary_archive" ] || rm -f "$temporary_archive"
    exit "$result"
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
for file in jnew.jar jnew install.sh uninstall.sh; do
    [ -f "$repo_dir/$file" ] && [ ! -L "$repo_dir/$file" ] || { printf 'Required Linux release file missing or unsafe: %s\n' "$repo_dir/$file" >&2; exit 1; }
    cp "$repo_dir/$file" "$stage/$file"
done
chmod 755 "$stage/jnew" "$stage/install.sh" "$stage/uninstall.sh"
tar -czf "$temporary_archive" -C "$stage_root" jnew-linux
if [ -e "$archive" ] || [ -L "$archive" ]; then
    [ -f "$archive" ] && [ ! -L "$archive" ] || { printf 'Refusing unsafe existing archive: %s\n' "$archive" >&2; exit 1; }
fi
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
mv -f "$temporary_archive" "$archive"
temporary_archive=
printf 'Created %s\n' "$archive"
