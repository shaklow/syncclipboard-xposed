#!/system/bin/sh

module_dir=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$module_dir/module-lib.sh" || exit 1

if module_enabled && module_staged_ready; then
    sh "$module_staged_dir/hotinstall.sh" || exit 1
fi

sed -n 's/^name=//p; s/^version=/Version: /p; s/^author=/Maintainer: /p; s/^description=/Description: /p' \
    "$module_dir/module.prop"

if [ -e "$module_dir/remove" ]; then
    printf 'Module state: pending removal\n'
elif [ -e "$module_dir/disable" ]; then
    printf 'Module state: disabled\n'
else
    printf 'Module state: enabled\n'
fi

pids=$(module_helper_pids)
if [ -n "$pids" ]; then
    printf 'Network helper: running (PID: %s)\n' "$(printf '%s\n' "$pids" | paste -sd ' ' -)"
    if module_staged_ready; then
        sed -n 's/^version=/Staged version: /p' "$module_staged_dir/module.prop"
    fi
else
    printf 'Network helper: stopped\n'
fi
printf 'Source: https://github.com/shaklow/syncclipboard-xposed\n'
