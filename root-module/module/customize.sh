#!/system/bin/sh

case "$ARCH" in
    arm64|x64) ;;
    *) abort "SyncClipboard Root Network requires an arm64 or x86_64 device." ;;
esac
[ "$API" -ge 29 ] || abort "SyncClipboard Root Network requires Android 10 or later."

set_perm "$MODPATH/service.sh" 0 0 0755
set_perm_recursive "$MODPATH/bin" 0 0 0700 0700
