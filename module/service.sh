#!/system/bin/sh
MODDIR=${0%/*}
mkdir -p /data/adb/lspd/config /data/adb/lspd/run /data/adb/lspd/log

# Launch pure-native Rust lspd daemon (zero app_process / zero ART overhead)
"$MODDIR/lspd" \
  --module-dir "$MODDIR" \
  --db /data/adb/lspd/config/modules_config.db \
  --socket /data/adb/lspd/run/lspd.sock \
  --data-dir /data/adb/lspd \
  --force >/dev/null 2>&1 &
