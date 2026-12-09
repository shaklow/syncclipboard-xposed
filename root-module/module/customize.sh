#!/system/bin/sh

case "$ARCH" in
    arm64) helper=syncclipboard-root-network-arm64 ;;
    x64) helper=syncclipboard-root-network-amd64 ;;
    *) abort "SyncClipboard Root Network requires an arm64 or x86_64 device." ;;
esac
[ "$API" -ge 29 ] || abort "SyncClipboard Root Network requires Android 10 or later."
[ -f "$MODPATH/bin/$helper" ] || abort "Missing network helper for $ARCH."

for script in service.sh action.sh uninstall.sh hotinstall.sh; do
    set_perm "$MODPATH/$script" 0 0 0755 || abort "Could not set permissions for $script."
done
set_perm_recursive "$MODPATH/bin" 0 0 0700 0700 || abort "Could not set helper permissions."

module_version=$(sed -n 's/^version=//p' "$MODPATH/module.prop")
maintainer=$(sed -n 's/^author=//p' "$MODPATH/module.prop")
[ "$("$MODPATH/bin/$helper" --version 2>/dev/null)" = "$module_version" ] || abort "The network helper did not pass its version check."
ui_print "- SyncClipboard Root Network $module_version"
ui_print "- Maintainer: $maintainer"
ui_print "- Android API $API / $ARCH"

if [ "${KSU:-false}" = true ] && [ "${KSU_HAS_HOT_INSTALL:-false}" = true ]; then
    export MODULE_HOT_INSTALL_REQUEST=true
    export MODULE_HOT_RUN_SCRIPT=hotinstall.sh
    ui_print "- Requested KernelSU hot installation."
elif [ "${KSU:-false}" != true ] && [ "${BOOTMODE:-false}" = true ]; then
    ui_print "- After installation, use the module action to start the staged helper."
else
    ui_print "- Reboot to start the network service."
fi
