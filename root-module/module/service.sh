#!/system/bin/sh

module_dir=$(cd "${0%/*}" && pwd -P) || exit 1
. "$module_dir/module-lib.sh"

helper=$(module_helper_path) || exit 1
[ -x "$helper" ] || exit 1
[ -z "$(module_helper_pids)" ] || exit 0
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

while [ -x "$helper" ] && [ ! -e "$module_dir/disable" ] && [ ! -e "$module_dir/remove" ]; do
    "$helper" &
    child_pid=$!
    wait "$child_pid"
    child_pid=
    sleep 5
done
