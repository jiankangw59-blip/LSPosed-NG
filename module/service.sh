#!/system/bin/sh
MODDIR=${0%/*}
mkdir -p /data/adb/lspd/config /data/adb/lspd/run /data/adb/lspd/log

# Ensure official Parasitic Manager APK is staged and readable by com.android.shell
if [ -f "$MODDIR/manager.apk" ] && [ ! -f /data/misc/lspd_ng/manager.apk ]; then
  mkdir -p /data/misc/lspd_ng
  cp -f "$MODDIR/manager.apk" /data/misc/lspd_ng/manager.apk
  chmod 0755 /data/misc/lspd_ng
  chmod 0644 /data/misc/lspd_ng/manager.apk
  chcon -R u:object_r:lsposed_file:s0 /data/misc/lspd_ng 2>/dev/null || true
fi

# Watchdog: if lspd was not already started in post-fs-data, start it now.
if ! pidof lspd >/dev/null 2>&1; then
  "$MODDIR/lspd" \
    --module-dir "$MODDIR" \
    --db /data/adb/lspd/config/modules_config.db \
    --socket /data/adb/lspd/run/lspd.sock \
    --data-dir /data/adb/lspd \
    --force >/data/adb/lspd/log/lspd_ng.log 2>&1 &
fi

# Re-scan modules once boot completes so IncrementalFS (/data/incremental) APKs are indexed
(
  while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
  done
  sleep 2
  "$MODDIR/lspctl" module rescan >/dev/null 2>&1 || true
) &
