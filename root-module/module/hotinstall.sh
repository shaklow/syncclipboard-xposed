#!/system/bin/sh

module_dir=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$module_dir/module-lib.sh" || exit 1

# Android mksh can close the lock descriptor across exec. Use the manager's
# BusyBox for both the updater and the detached supervisor when available.
manager_busybox=
for candidate in "$module_manager_dir/ksu/bin/busybox" "$module_manager_dir/magisk/busybox"; do
    if [ -x "$candidate" ]; then
        manager_busybox=$candidate
        break
    fi
done
if [ -n "$manager_busybox" ] && [ ! /proc/$$/exe -ef "$manager_busybox" ]; then
    export ASH_STANDALONE=1
    exec "$manager_busybox" sh "$0" "$@"
fi

(umask 077; mkdir -p "$module_state_dir") || exit 1
exec 8>"$module_state_dir/update.lock"
if ! flock -n 8; then
    printf 'Could not lock the module for a hot update.\n' >&2
    exit 1
fi

if ! module_enabled; then
    printf 'Enable the module before starting a hot update.\n' >&2
    exit 1
fi
if [ "$module_dir" = "$module_staged_dir" ] && ! module_staged_ready; then
    printf 'Finish installing the module ZIP before applying the staged update.\n' >&2
    exit 1
fi

helper=$(module_helper_path) || exit 1
version=$(sed -n 's/^version=//p' "$module_dir/module.prop")
if [ -z "$version" ] || [ "$("$helper" --version 2>/dev/null)" != "$version" ]; then
    printf 'The new network helper did not pass its version check.\n' >&2
    exit 1
fi
pids=$(module_helper_pids "$helper")
if [ -n "$pids" ]; then
    printf 'SyncClipboard Root Network %s is already running.\n' "$version"
    exit 0
fi

if ! module_stop_service; then
    printf 'The previous network service did not stop.\n' >&2
    exit 1
fi

start_service() {
    start_helper="$1/bin/$(basename "$helper")"
    if [ -n "$manager_busybox" ]; then
        ASH_STANDALONE=1 "$manager_busybox" nohup "$manager_busybox" sh "$1/service.sh" 8>&- </dev/null >/dev/null 2>&1 &
    else
        nohup sh "$1/service.sh" 8>&- </dev/null >/dev/null 2>&1 &
    fi
    supervisor=$!
    for attempt in 1 2 3 4 5 6; do
        sleep 1
        [ -n "$(module_helper_pids "$start_helper")" ] && return 0
        kill -0 "$supervisor" 2>/dev/null || break
    done
    return 1
}

if start_service "$module_dir"; then
    printf 'Started SyncClipboard Root Network %s.\n' "$version"
    exit 0
fi

printf 'The new network service did not start.\n' >&2
if module_stop_service && [ "$module_dir" = "$module_staged_dir" ] && [ -x "$module_active_dir/service.sh" ]; then
    if start_service "$module_active_dir"; then
        printf 'Restarted the previously installed service.\n'
    else
        module_stop_service || true
        printf 'The previously installed service did not restart.\n' >&2
    fi
fi
exit 1
