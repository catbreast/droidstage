#!/bin/bash
# commd supervisor loop: restart commd 10s after it exits.
# single-instance lock, SIGKILL fallback
# for a wedged commd, trap to forward SIGTERM to the child.
cd /root/commd || exit 1
LOCK=/run/commd-run.pid
if [ -f "$LOCK" ]; then
  OLD=$(cat "$LOCK" 2>/dev/null)
  if [ -n "$OLD" ] && [ -r "/proc/$OLD/cmdline" ] &&
     tr '\0' ' ' < "/proc/$OLD/cmdline" 2>/dev/null | grep -q "commd-run.sh"; then
    exit 0
  fi
fi
echo $$ > "$LOCK"
trap 'rm -f "$LOCK"; pkill -f "^/root/commd/commd " 2>/dev/null; exit 0' INT TERM EXIT

pkill -f "^/root/commd/commd " 2>/dev/null; sleep 1
pkill -9 -f "^/root/commd/commd " 2>/dev/null
while true; do
  /root/commd/commd /root/commd/commd.json >> /root/commd/commd.log 2>&1
  echo "$(date '+%F %T') commd exited rc=$?, restart in 10s" >> /root/commd/commd.log
  sleep 10
done
