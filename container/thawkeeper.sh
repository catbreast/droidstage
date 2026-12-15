#!/system/bin/sh
# droidstage-thawkeeper.sh [seconds] - keep io.github.catbreast.droidstage thawed & awake for a bounded window
#
# - trap: CLEANED guard + exit on INT/TERM (no loop continuation, no double-cleanup)
# - listener check: only the "Live notification listeners" block; disallow+allow toggle
# - v1 freezer: never flip /dev/freezer/*/freezer.state globally; only migrate own UID PIDs
# - PIDFILE: verify /proc/$OLD/cmdline contains droidstage-thawkeeper (no PID-reuse lockout)
# - loop: $SECONDS monotonic (no date +%s forks); all dumpsys/cmd/am wrapped in timeout
# - self-protection: oom_score_adj + migrate own PID out of frozen cgroups
DUR=${1:-1680}
PKG=io.github.catbreast.droidstage
LISTENER="$PKG/$PKG.NotifListener"
PIDFILE=/data/local/tmp/droidstage-thawkeeper.pid
STOPF=/data/local/tmp/droidstage-thawkeeper.stop
LOGF=/data/local/droidstage-thawkeeper.log
WLOCK=droidstage_thawkeeper

if [ -f "$PIDFILE" ]; then
  OLD=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$OLD" ] && [ -r "/proc/$OLD/cmdline" ] &&
     tr '\0' ' ' < "/proc/$OLD/cmdline" 2>/dev/null | grep -q "droidstage-thawkeeper"; then
    exit 0
  fi
fi
rm -f "$STOPF"
echo $$ > "$PIDFILE"

# Protect thawkeeper itself from being frozen by Hans or killed by lmkd
echo -900 > "/proc/$$/oom_score_adj" 2>/dev/null
echo $$ > /sys/fs/cgroup/cgroup.procs 2>/dev/null
echo $$ > /dev/freezer/cgroup.procs 2>/dev/null
echo $$ > /dev/freezer/thawed/cgroup.procs 2>/dev/null

CLEANED=0
cleanup() {
  [ "$CLEANED" -eq 1 ] && return
  CLEANED=1
  echo "$WLOCK" > /sys/power/wake_unlock 2>/dev/null
  echo "$(date '+%F %T') stop pid=$$" >> "$LOGF"
  [ "$(cat "$PIDFILE" 2>/dev/null)" = "$$" ] && rm -f "$PIDFILE"
}
trap 'cleanup; exit 0' INT TERM
trap cleanup EXIT

UIDM=$(stat -c %u "/data/data/$PKG" 2>/dev/null)
[ -z "$UIDM" ] && UIDM=10499

# 1. 内核级 wake_lock + Doze/AppOps 后台白名单 (all IPC calls bounded with timeout)
echo "$WLOCK" > /sys/power/wake_lock 2>/dev/null
timeout 3 dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1
timeout 3 cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1
timeout 3 cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
timeout 5 am start-foreground-service -n "$PKG/.LocalBridgeService" >/dev/null 2>&1

unfreeze_node() {
  [ -r "$1" ] || return
  read -r val < "$1" 2>/dev/null || return
  [ "$val" != "0" ] && echo 0 > "$1" 2>/dev/null
}

thaw_once() {
  # cgroup v2: only write when freeze != 0 (0 forks, no unnecessary cgroup_mutex writes)
  unfreeze_node "/sys/fs/cgroup/apps/uid_$UIDM/cgroup.freeze"
  unfreeze_node "/sys/fs/cgroup/uid_$UIDM/cgroup.freeze"
  for f in /sys/fs/cgroup/apps/uid_"$UIDM"/pid_*/cgroup.freeze /sys/fs/cgroup/uid_"$UIDM"/pid_*/cgroup.freeze; do
    unfreeze_node "$f"
  done
  # cgroup v1: DO NOT flip /dev/freezer/*/freezer.state globally!
  # Only migrate our UID's PIDs if they appear in /dev/freezer/frozen/cgroup.procs
  if [ -r /dev/freezer/frozen/cgroup.procs ]; then
    THAW_DST=/dev/freezer/thawed/cgroup.procs
    [ -w "$THAW_DST" ] || THAW_DST=/dev/freezer/cgroup.procs
    if [ -w "$THAW_DST" ]; then
      while read -r fpid; do
        [ -n "$fpid" ] || continue
        puid=$(stat -c %u "/proc/$fpid" 2>/dev/null)
        [ "$puid" = "$UIDM" ] && echo "$fpid" > "$THAW_DST" 2>/dev/null
      done < /dev/freezer/frozen/cgroup.procs
    fi
  fi
}

listener_is_live() {
  # Extract ONLY the "Live notification listeners" block from dumpsys notification
  timeout 3 dumpsys notification 2>/dev/null |
    sed -n '/Live notification listeners/,/^$/p' |
    grep -q "$PKG"
}

echo "$(date '+%F %T') start uid=$UIDM dur=$DUR pid=$$" >> "$LOGF"
SECONDS=0
TICK=0
while [ "$SECONDS" -lt "$DUR" ]; do
  [ -f "$STOPF" ] && break
  thaw_once
  if [ $((TICK % 15)) -eq 0 ]; then
    # Restart app service if process was killed by lmkd/Athena
    if ! pgrep -u "$UIDM" >/dev/null 2>&1; then
      timeout 5 am start-foreground-service -n "$PKG/.LocalBridgeService" >/dev/null 2>&1
    fi
    # Check if NotifListener is actually in the Live notification listeners section
    if ! listener_is_live; then
      # Clear persistent rebind lockout if tripped, then toggle disallow/allow to force NMS rebind
      sed -i 's/"listener_rebind_disabled" value="true"/"listener_rebind_disabled" value="false"/' \
        "/data/data/$PKG/shared_prefs/droidstage.xml" 2>/dev/null
      timeout 3 cmd notification disallow_listener "$LISTENER" >/dev/null 2>&1
      sleep 1
      timeout 3 cmd notification allow_listener "$LISTENER" >/dev/null 2>&1
      timeout 5 am start-foreground-service -n "$PKG/.LocalBridgeService" >/dev/null 2>&1
    fi
  fi
  TICK=$((TICK + 1))
  sleep 1
done
