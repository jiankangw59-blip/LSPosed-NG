#!/system/bin/sh
MODDIR=${0%/*}
mkdir -p /data/adb/lspd/config /data/adb/lspd/run /data/adb/lspd/log

# Stage official Parasitic Manager APK into an SELinux-accessible location (`lsposed_file`)
# so `com.android.shell` can load it without traversing `/data/adb`!
if [ -f "$MODDIR/manager.apk" ]; then
  mkdir -p /data/misc/lspd_ng
  cp -f "$MODDIR/manager.apk" /data/misc/lspd_ng/manager.apk
  chmod 0755 /data/misc/lspd_ng
  chmod 0644 /data/misc/lspd_ng/manager.apk
  chcon -R u:object_r:lsposed_file:s0 /data/misc/lspd_ng 2>/dev/null || true
fi

# Pure-native Rust lspd needs ZERO ART/Java runtime: start in post-fs-data
# so /data/adb/lspd/run/lspd.sock is ready BEFORE zygote forks system_server!
"$MODDIR/lspd" \
  --module-dir "$MODDIR" \
  --db /data/adb/lspd/config/modules_config.db \
  --socket /data/adb/lspd/run/lspd.sock \
  --data-dir /data/adb/lspd \
  --force >/data/adb/lspd/log/lspd_ng.log 2>&1 &
