#!/system/bin/sh
# droidstage-thawkeeper-service.sh - KernelSU service.d entry (/data/adb/service.d/).
# Boot-time launcher for the droidstage thawkeeper (/data/local/droidstage-thawkeeper.sh).
# Keeps the droidstage app thawed.
# Runs the thawkeeper in a restart loop (24h per run); the thawkeeper itself
# guards against duplicate instances via its PIDFILE + cmdline check.
(
  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 90 ]; do
    sleep 2; i=$((i+1))
  done
  sleep 10
  while true; do
    /system/bin/sh /data/local/droidstage-thawkeeper.sh 86400 >/dev/null 2>&1
    sleep 5
  done
) &
