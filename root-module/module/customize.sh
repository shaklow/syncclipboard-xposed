#!/system/bin/sh

case "$ARCH" in
    arm64) helper=syncclipboard-root-network-arm64 ;;
    x64) helper=syncclipboard-root-network-amd64 ;;
    *) abort "SyncClipboard Root Network requires an arm64 or x86_64 device." ;;
esac
[ "$API" -ge 29 ] || abort "SyncClipboard Root Network requires Android 10 or later."
[ -f "$MODPATH/bin/$helper" ] || abort "Missing network helper for $ARCH."

for script in service.sh action.sh uninstall.sh; do
    set_perm "$MODPATH/$script" 0 0 0755
done
set_perm_recursive "$MODPATH/bin" 0 0 0700 0700

module_version=$(sed -n 's/^version=//p' "$MODPATH/module.prop")
maintainer=$(sed -n 's/^author=//p' "$MODPATH/module.prop")
ui_print "- SyncClipboard Root Network $module_version"
ui_print "- Maintainer: $maintainer"
ui_print "- Android API $API / $ARCH"
ui_print "- Reboot to start the network service."
