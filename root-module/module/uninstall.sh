#!/system/bin/sh

module_dir=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$module_dir/module-lib.sh" || exit 1

if [ -d "$module_state_dir" ] && command -v flock >/dev/null 2>&1; then
    exec 8>"$module_state_dir/update.lock"
    flock -w 15 8 || exit 1
fi

# Prevent the supervisor from restarting the helper during removal.
touch "$module_active_dir/disable" || exit 1
module_stop_service || exit 1
rm -f "$module_state_dir/service.lock" "$module_state_dir/update.lock"
rm -rf -- "$module_state_dir/queue" "$module_state_dir/engine"
rmdir "$module_state_dir" 2>/dev/null || true
