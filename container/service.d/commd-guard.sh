#!/system/bin/sh
# commd-guard: supervise the commd run loop (and the optional tailscale
# watchdog, when present) from KernelSU/Magisk service.d.
# v4 changes:
# - runs in a background subshell with a single-instance PIDFILE (no boot block, no duplicate loops)
# - BFU check replaced: compares the live mount namespace of the running commd
#   (/proc/$cpid/root/mnt/sdcard) against the host /sdcard by device:inode —
#   no more dumpsys trust (which fired on every normal screen unlock and
#   killed commd for 60s), no more empty-dir false positive
# - pgrep instead of scanning /proc/[0-9]* with tr (1000+ forks per loop)
# - after a BFU restart, commd-run.sh is relaunched immediately in the same
#   iteration (no 60s outage); kill escalates to SIGKILL
# - persistent $STATE file removed (lastrestart is in-memory only)
# - note: the single-instance check +
#   PIDFILE write live OUTSIDE the background subshell. busybox sh follows
#   POSIX: $$ inside a subshell is still the OUTER shell's pid, which exits
#   as soon as the script ends, so a PIDFILE written with $$ inside the
#   parens goes stale immediately and a second guard can start. $! (the background job's pid) is the correct value.
PIDFILE=/data/local/tmp/droidstage-guard.pid
if [ -f "$PIDFILE" ]; then
  OLD=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$OLD" ] && [ -r "/proc/$OLD/cmdline" ] &&
     tr '\0' ' ' < "/proc/$OLD/cmdline" 2>/dev/null | grep -qE "commd-guard|droidstage-guard"; then
    exit 0
  fi
fi
(
  LOG=/data/local/droidstage-guard.log
  E=/data/local/droidstage/enter.sh
  n=0
  while [ $n -lt 100 ]; do
    [ -f "$E" ] && break
    n=$((n+1)); sleep 3
  done
  sleep 10

  lastrestart=0
  while true; do
    # --- BFU staleness repair: check if CE storage is unlocked and commd's
    # live mount namespace has a stale /mnt/sdcard view compared to host /sdcard.
    if [ "$(getprop sys.user.0.ce_available)" = "true" ] && [ -d /sdcard/Android ]; then
      cpid=$(pgrep -f "^/root/commd/commd " | head -n 1)
      if [ -n "$cpid" ]; then
        host_id=$(stat -c "%d:%i" /sdcard/. 2>/dev/null)
        cont_id=$(stat -c "%d:%i" "/proc/$cpid/root/mnt/sdcard/." 2>/dev/null)
        now_s=$(date +%s)
        if [ -n "$host_id" ] && [ "$host_id" != "$cont_id" ] && [ $((now_s - lastrestart)) -ge 60 ]; then
          echo "$(date) restarting commd lineage: sdcard mount stale ($cont_id != $host_id)" >> "$LOG"
          pkill -f "/root/commd/commd-run\.sh" 2>/dev/null
          sleep 1
          pkill -f "^/root/commd/commd " 2>/dev/null
          sleep 1
          pkill -9 -f "^/root/commd/commd " 2>/dev/null
          lastrestart=$now_s
        fi
      fi
    fi

    if ! pgrep -f "/root/commd/commd-run\.sh" >/dev/null 2>&1; then
      echo "$(date) commd run loop missing, launching" >> "$LOG"
      setsid "$E" /bin/bash /root/commd/commd-run.sh </dev/null >/dev/null 2>&1 &
      sleep 2
    fi

    if [ -f /data/local/droidstage/rootfs/usr/local/sbin/droidstage-ts-watchdog.sh ] && ! pgrep -f "droidstage-ts-watchdog" >/dev/null 2>&1; then
      echo "$(date) tailscale watchdog missing, launching" >> "$LOG"
      # Some rootfs layouts keep /var/run as a real on-disk dir (enter.sh only tmpfs-mounts
      # /run), so a dead watchdog's lock dir persists and blocks every
      # relaunch (mkdir-lock || exit). Clear it when no watchdog is alive.
      rmdir /data/local/droidstage/rootfs/var/run/tailscale/watchdog.lock 2>/dev/null
      rmdir /data/local/droidstage/rootfs/run/tailscale/watchdog.lock 2>/dev/null
      setsid "$E" /bin/sh /usr/local/sbin/droidstage-ts-watchdog.sh </dev/null >/dev/null 2>&1 &
    fi

    sleep 60
  done
) &
echo $! > "$PIDFILE"
