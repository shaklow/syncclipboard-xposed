#!/system/bin/sh

module_dir=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$module_dir/module-lib.sh" || exit 1

umask 077
helper=$(module_helper_path) || exit 1
[ -x "$helper" ] || exit 1
if command -v flock >/dev/null 2>&1; then
    (umask 077; mkdir -p "$module_state_dir") || exit 1
    exec 9>"$module_state_dir/service.lock"
    flock -n 9 || exit 0
fi
[ -z "$(module_helper_pids)" ] || exit 0
export SYNCCLIPBOARD_ROOT_STATE="$module_state_dir"
export SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts

child_pid=
stop_service() {
    if [ -n "$child_pid" ]; then
        kill "$child_pid" 2>/dev/null
        wait "$child_pid" 2>/dev/null
    fi
    exit 0
}
trap stop_service HUP INT TERM

while [ -x "$helper" ] && module_enabled; do
    if [ "$module_dir" = "$module_staged_dir" ] && ! module_staged_ready; then break; fi
    "$helper" 9>&- &
    child_pid=$!
    wait "$child_pid"
    child_pid=
    sleep 5 9>&-
done
