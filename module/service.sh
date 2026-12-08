#!/system/bin/sh
MODDIR=${0%/*}
mkdir -p /data/adb/lspd/config /data/adb/lspd/run /data/adb/lspd/log

# Watchdog: if lspd was not already started in post-fs-data, start it now.
if ! pidof lspd >/dev/null 2>&1; then
  "$MODDIR/lspd" \
    --module-dir "$MODDIR" \
    --db /data/adb/lspd/config/modules_config.db \
    --socket /data/adb/lspd/run/lspd.sock \
    --data-dir /data/adb/lspd \
    --force >/data/adb/lspd/log/lspd_ng.log 2>&1 &
fi
