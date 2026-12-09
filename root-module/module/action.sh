#!/system/bin/sh

module_dir=$(cd "${0%/*}" && pwd -P) || exit 1
. "$module_dir/module-lib.sh"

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
else
    printf 'Network helper: stopped\n'
fi
printf 'Source: https://github.com/shaklow/syncclipboard-xposed\n'
