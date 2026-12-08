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

# Post a lightweight persistent status-bar notification after boot completes
# (tap to jump to KernelSU/APatch Manager -> LSPosed-NG WebUI).
(
  while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
  done
  sleep 3
  if [ ! -f /data/adb/lspd/disable_status_notification ]; then
    RSS_KB=$(grep -m1 '^VmRSS:' "/proc/$(pidof lspd)/status" 2>/dev/null | awk '{print $2}')
    RSS_MB=$(awk -v kb="${RSS_KB:-0}" 'BEGIN { printf "%.1f", kb/1024 }')
    # Detect installed root manager package for tap-to-open intent
    MGR_PKG=""
    for pkg in com.resukisu.resukisu me.weishu.kernelsu me.bmax.apatch com.rifsxd.ksunext; do
      if pm path "$pkg" >/dev/null 2>&1; then
        MGR_PKG="$pkg"
        break
      fi
    done
    if [ -n "$MGR_PKG" ]; then
      cmd notification post -t "LSPosed-NG 已激活" \
        -S bigtext \
        -c "am start --user 0 -p $MGR_PKG" \
        lspng_status "Rust lspd 运行中 (${RSS_MB} MB) · API 82/100/101/102 · 点击打开管理界面" >/dev/null 2>&1 || \
      cmd notification post -t "LSPosed-NG 已激活" \
        lspng_status "Rust lspd 运行中 (${RSS_MB} MB) · API 82/100/101/102" >/dev/null 2>&1 || true
    else
      cmd notification post -t "LSPosed-NG 已激活" \
        lspng_status "Rust lspd 运行中 (${RSS_MB} MB) · API 82/100/101/102" >/dev/null 2>&1 || true
    fi
  fi
) &
