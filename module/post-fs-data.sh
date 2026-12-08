#!/system/bin/sh
MODDIR=${0%/*}
mkdir -p /data/adb/lspd/config /data/adb/lspd/run /data/adb/lspd/log

# Pure-native Rust lspd needs ZERO ART/Java runtime: start in post-fs-data
# so /data/adb/lspd/run/lspd.sock is ready BEFORE zygote forks system_server!
"$MODDIR/lspd" \
  --module-dir "$MODDIR" \
  --db /data/adb/lspd/config/modules_config.db \
  --socket /data/adb/lspd/run/lspd.sock \
  --data-dir /data/adb/lspd \
  --force >/data/adb/lspd/log/lspd_ng.log 2>&1 &
