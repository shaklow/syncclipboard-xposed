#!/system/bin/sh

module_dir=$(cd "${0%/*}" && pwd -P) || exit 1
. "$module_dir/module-lib.sh"

# Prevent the supervisor from restarting the helper during removal.
touch "$module_dir/disable"
for pid in $(module_helper_pids); do
    kill "$pid" 2>/dev/null || true
done
