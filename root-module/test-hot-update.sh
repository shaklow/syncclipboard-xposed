#!/usr/bin/env bash
set -euo pipefail

source_dir=$(cd -- "$(dirname -- "$0")/module" && pwd -P)
work=$(mktemp -d)
id=syncclipboard_root_network

cleanup() {
    for active in "$work"/*/modules/"$id"; do
        [ -d "$active" ] || continue
        (module_dir=$active; . "$source_dir/module-lib.sh"; module_stop_service) || true
    done
    rm -rf -- "$work"
}
trap cleanup EXIT

mkdir "$work/mock"
printf '#!/bin/sh\nprintf "arm64-v8a\\n"\n' > "$work/mock/getprop"
chmod +x "$work/mock/getprop"
export PATH="$work/mock:$PATH"

cat > "$work/helper.c" <<'EOF'
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--version") == 0) {
        puts(VERSION);
        return 0;
    }
#ifdef FAIL_START
    return 1;
#endif
    for (;;) pause();
}
EOF

make_module() {
    local path=$1 version=$2
    mkdir -p "$path/bin"
    cp -a "$source_dir/." "$path/"
    chmod 755 "$path/"{service,action,uninstall,hotinstall}.sh
    sed -i "s/^version=.*/version=$version/" "$path/module.prop"
    cc "-DVERSION=\"$version\"" "${@:3}" "$work/helper.c" -o "$path/bin/syncclipboard-root-network-arm64"
}

helper_pid() (
    module_dir=$1
    . "$source_dir/module-lib.sh"
    module_helper_pids "$(module_helper_path)"
)

start_original() {
    sh "$1/service.sh" &
    for attempt in 1 2 3 4 5; do
        [ -n "$(helper_pid "$1")" ] && return 0
        sleep 1
    done
    return 1
}

magisk="$work/magisk/modules/$id"
staged="$work/magisk/modules_update/$id"
make_module "$magisk" v0.1.2
start_original "$magisk"
original=$(helper_pid "$magisk")
make_module "$staged" v0.1.3
touch "$magisk/update"
sed -i 's/^version=.*/version=v0.9.0/' "$staged/module.prop"
if sh "$staged/hotinstall.sh"; then exit 1; fi
test "$(helper_pid "$magisk")" = "$original"
sed -i 's/^version=.*/version=v0.1.3/' "$staged/module.prop"
make_module "$staged" v0.1.3 -DFAIL_START
if sh "$staged/hotinstall.sh"; then exit 1; fi
test -n "$(helper_pid "$magisk")"
test -z "$(helper_pid "$staged")"
make_module "$staged" v0.1.3
sh "$magisk/action.sh"
replacement=$(helper_pid "$staged")
test -n "$replacement"
test -z "$(helper_pid "$magisk")"
sh "$staged/hotinstall.sh"
test "$(helper_pid "$staged")" = "$replacement"
sh "$magisk/uninstall.sh"
test -z "$(helper_pid "$staged")"

kernelsu="$work/kernelsu/modules/$id"
make_module "$kernelsu" v0.1.2
start_original "$kernelsu"
original=$(helper_pid "$kernelsu")
mv "$kernelsu" "$work/kernelsu/retired"
make_module "$kernelsu" v0.1.3
(
    MODPATH=$kernelsu ARCH=arm64 API=29 KSU=true KSU_HAS_HOT_INSTALL=true
    abort() { printf '%s\n' "$*" >&2; exit 1; }
    set_perm() { chmod "$4" "$1"; }
    set_perm_recursive() { find "$1" -type f -exec chmod "$5" {} +; }
    ui_print() { printf '%s\n' "$*"; }
    . "$kernelsu/customize.sh"
    test "$MODULE_HOT_INSTALL_REQUEST" = true
    test "$MODULE_HOT_RUN_SCRIPT" = hotinstall.sh
)
sh "$kernelsu/hotinstall.sh"
replacement=$(helper_pid "$kernelsu")
test -n "$replacement"
test "$replacement" != "$original"
if kill -0 "$original" 2>/dev/null; then exit 1; fi
sh "$kernelsu/uninstall.sh"
test -z "$(helper_pid "$kernelsu")"
