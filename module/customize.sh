#!/system/bin/sh
SKIPUNZIP=1

ui_print "- Installing LSPosed-NG (Rust lspd + Slim C++ Zygisk + API 102)"

if [ "$API" -lt 28 ]; then
  abort "! Android 9 (API 28) or higher is required (detected API $API)"
fi

if [ "$ARCH" != "arm64" ] && [ "$ARCH" != "arm" ] && [ "$ARCH" != "x64" ] && [ "$ARCH" != "riscv64" ]; then
  abort "! Unsupported architecture: $ARCH"
fi

ui_print "- Extracting core files"
unzip -o "$ZIPFILE" 'module.prop' 'post-fs-data.sh' 'service.sh' 'action.sh' 'emulated-soft-reboot.sh' 'uninstall.sh' 'sepolicy.rule' \
  'manager.apk' 'launcher.png' \
  'framework-core.dex' 'framework-api82.dex' 'framework-api100.dex' 'framework-api102.dex' 'webroot/*' -d "$MODPATH" >&2

ABI64=""
ABI32=""
case "$ARCH" in
  arm64)   ABI64="arm64-v8a"; ABI32="armeabi-v7a"; PRIMARY_ABI="arm64-v8a" ;;
  arm)     ABI32="armeabi-v7a"; PRIMARY_ABI="armeabi-v7a" ;;
  x64)     ABI64="x86_64"; PRIMARY_ABI="x86_64" ;;
  riscv64) ABI64="riscv64"; PRIMARY_ABI="riscv64" ;;
esac

mkdir -p "$MODPATH/zygisk" "$MODPATH/lib/$PRIMARY_ABI" "$MODPATH/bin"

ui_print "- Extracting native binaries for $PRIMARY_ABI"
unzip -o -j "$ZIPFILE" "bin/$PRIMARY_ABI/lspd" -d "$MODPATH" >&2
unzip -o -j "$ZIPFILE" "bin/$PRIMARY_ABI/lspctl" -d "$MODPATH" >&2

if [ -n "$ABI64" ]; then
  unzip -o -j "$ZIPFILE" "lib/$ABI64/libzygisk_loader.so" -d "$MODPATH/zygisk" >&2 && \
    mv "$MODPATH/zygisk/libzygisk_loader.so" "$MODPATH/zygisk/$ABI64.so"
  unzip -o -j "$ZIPFILE" "lib/$ABI64/libpreload.so" -d "$MODPATH/lib" >&2 && \
    mv "$MODPATH/lib/libpreload.so" "$MODPATH/lib/libpreload64.so"
  unzip -o -j "$ZIPFILE" "bin/$ABI64/dex2oat_wrapper" -d "$MODPATH/bin" >&2 && \
    mv "$MODPATH/bin/dex2oat_wrapper" "$MODPATH/bin/dex2oat64"
fi

if [ -n "$ABI32" ] && unzip -l "$ZIPFILE" 2>/dev/null | grep -q "lib/$ABI32/libzygisk_loader.so"; then
  unzip -o -j "$ZIPFILE" "lib/$ABI32/libzygisk_loader.so" -d "$MODPATH/zygisk" >&2 && \
    mv "$MODPATH/zygisk/libzygisk_loader.so" "$MODPATH/zygisk/$ABI32.so"
  unzip -o -j "$ZIPFILE" "lib/$ABI32/libpreload.so" -d "$MODPATH/lib" >&2 && \
    mv "$MODPATH/lib/libpreload.so" "$MODPATH/lib/libpreload32.so"
  unzip -o -j "$ZIPFILE" "bin/$ABI32/dex2oat_wrapper" -d "$MODPATH/bin" >&2 && \
    mv "$MODPATH/bin/dex2oat_wrapper" "$MODPATH/bin/dex2oat32"
fi

if unzip -l "$ZIPFILE" "zn_modules.$PRIMARY_ABI.txt" >/dev/null 2>&1; then
  unzip -o -j "$ZIPFILE" "zn_modules.$PRIMARY_ABI.txt" -d "$MODPATH" >&2
  mv "$MODPATH/zn_modules.$PRIMARY_ABI.txt" "$MODPATH/zn_modules.txt"
fi

set_perm_recursive "$MODPATH" 0 0 0755 0644
chmod 0755 "$MODPATH/lspd" "$MODPATH/lspctl" "$MODPATH/post-fs-data.sh" "$MODPATH/service.sh" "$MODPATH/action.sh" "$MODPATH/emulated-soft-reboot.sh" "$MODPATH/uninstall.sh"
if [ -d "$MODPATH/zygisk" ]; then
  set_perm_recursive "$MODPATH/zygisk" 0 0 0755 0644 u:object_r:system_lib_file:s0
fi
if [ -d "$MODPATH/lib" ]; then
  set_perm_recursive "$MODPATH/lib" 0 0 0755 0644 u:object_r:system_lib_file:s0
fi
if [ -f "$MODPATH/bin/dex2oat64" ]; then
  set_perm "$MODPATH/bin/dex2oat64" 0 2000 0755 u:object_r:dex2oat_exec:s0
fi
if [ -f "$MODPATH/bin/dex2oat32" ]; then
  set_perm "$MODPATH/bin/dex2oat32" 0 2000 0755 u:object_r:dex2oat_exec:s0
fi

# Install native lspctl symlink into KernelSU / APatch PATH
if [ -n "$KSU" ] && [ -d /data/adb/ksu/bin ]; then
  ln -sfn "/data/adb/modules/zygisk_lsposed/lspctl" "/data/adb/ksu/bin/lspctl"
elif [ -n "$APATCH" ] && [ -d /data/adb/ap/bin ]; then
  ln -sfn "/data/adb/modules/zygisk_lsposed/lspctl" "/data/adb/ap/bin/lspctl"
fi

ui_print "- LSPosed-NG installed! Manage via KernelSU/APatch WebUI or 'lspctl'."
