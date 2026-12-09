#!/system/bin/sh

module_dir=${0%/*}
case "$(getprop ro.product.cpu.abi)" in
    arm64-v8a) arch=arm64 ;;
    x86_64) arch=amd64 ;;
    *) exit 1 ;;
esac

helper="$module_dir/bin/syncclipboard-root-network-$arch"
[ -x "$helper" ] || exit 1
export SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts

while [ ! -e "$module_dir/disable" ] && [ ! -e "$module_dir/remove" ]; do
    "$helper"
    sleep 5
done
