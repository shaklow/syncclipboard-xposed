# Sourced by the service and the module manager's action and uninstall scripts.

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
        case "$executable" in
            "$module_dir/bin/syncclipboard-root-network-arm64"|"$module_dir/bin/syncclipboard-root-network-amd64")
                printf '%s\n' "$pid"
                ;;
        esac
    done
}
