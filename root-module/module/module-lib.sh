# Sourced by the module's service, status and update scripts.

module_id=syncclipboard_root_network
module_manager_dir=$(cd "$module_dir/../.." && pwd -P) || return 1
module_active_dir="$module_manager_dir/modules/$module_id"
module_staged_dir="$module_manager_dir/modules_update/$module_id"
module_state_dir="$module_manager_dir/.$module_id"
case "$module_dir" in
    "$module_active_dir"|"$module_staged_dir") ;;
    *) return 1 ;;
esac

module_enabled() {
    [ -d "$module_active_dir" ] && [ ! -e "$module_active_dir/disable" ] && [ ! -e "$module_active_dir/remove" ]
}

module_staged_ready() {
    [ -f "$module_active_dir/update" ] && [ -f "$module_staged_dir/hotinstall.sh" ] &&
        grep -Fxq "id=$module_id" "$module_staged_dir/module.prop"
}

module_helper_path() {
    case "$(getprop ro.product.cpu.abi)" in
        arm64-v8a) printf '%s\n' "$module_dir/bin/syncclipboard-root-network-arm64" ;;
        x86_64) printf '%s\n' "$module_dir/bin/syncclipboard-root-network-amd64" ;;
        *) return 1 ;;
    esac
}

module_helper_pids() {
    for pid in $(pidof syncclipboard-root-network-arm64 syncclipboard-root-network-amd64); do
        executable=$(readlink "/proc/$pid/exe" 2>/dev/null) || continue
        if [ -n "${1:-}" ]; then
            [ "$executable" = "$1" ] && printf '%s\n' "$pid"
            continue
        fi
        case "${executable% (deleted)}" in
            "$module_active_dir/bin/syncclipboard-root-network-arm64"|"$module_active_dir/bin/syncclipboard-root-network-amd64"|\
            "$module_staged_dir/bin/syncclipboard-root-network-arm64"|"$module_staged_dir/bin/syncclipboard-root-network-amd64")
                printf '%s\n' "$pid"
                ;;
        esac
    done
    return 0
}

module_supervisor_pids() {
    for process in /proc/[0-9]*; do
        { IFS= read -r command < "$process/comm"; } 2>/dev/null || continue
        case "$command" in
            sh|ash|dash|bash|busybox) ;;
            *) continue ;;
        esac
        if tr '\000' '\n' 2>/dev/null < "$process/cmdline" | awk \
            -v active="$module_active_dir/service.sh" -v staged="$module_staged_dir/service.sh" '
            NR == 1 { sub(/.*\//, ""); script = ($0 == "busybox" ? 3 : 2) }
            NR == script && $0 == "-o" { script += 2; next }
            NR == script { matches = ($0 == active || $0 == staged); exit }
            END { exit !matches }
        '; then
            printf '%s\n' "${process##*/}"
        fi
    done
}

module_stop_service() {
    supervisors=$(module_supervisor_pids)
    helpers=$(module_helper_pids)
    # The previous supervisor also terminates its child when it handles SIGTERM.
    for pid in $supervisors $helpers; do
        kill -TERM "$pid" 2>/dev/null || true
    done
    for attempt in 1 2 3 4 5 6 7 8; do
        [ -z "$(module_supervisor_pids)$(module_helper_pids)" ] && return 0
        sleep 1
    done
    return 1
}
