#!/system/bin/sh
# droidstage Linux container entry (Debian rootfs under /data/local/droidstage).
# Runs the given command inside: private mount/ipc/uts namespaces +
# proc/sys/dev mounts + chroot. Requires root (KernelSU / Magisk / APatch).
# Usage: enter.sh [cmd [args...]]   (default: /bin/bash -l)
#
# Env overrides:
#   DROIDSTAGE_BASE   container base dir   (default /data/local/droidstage)
#   DROIDSTAGE_HOST   container hostname   (default droidstage)
#   BUSYBOX            busybox path         (default: auto-detect)
BASE=${DROIDSTAGE_BASE:-/data/local/droidstage}
R=$BASE/rootfs

BB=${BUSYBOX:-}
if [ -z "$BB" ]; then
  for c in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox \
           /data/adb/ap/bin/busybox /system/xbin/busybox; do
    [ -x "$c" ] && { BB=$c; break; }
  done
fi
[ -n "$BB" ] && [ -x "$BB" ] || { echo "busybox not found (set BUSYBOX=)" >&2; exit 3; }

# Optional loop-image rootfs: if rootfs.ext4 exists and is not mounted yet,
# mount it in the host namespace so every entry shares one mount.
# Failure falls back to a plain directory rootfs when one is present.
if [ -f "$BASE/rootfs.ext4" ] && ! grep -q " $R " /proc/mounts 2>/dev/null; then
  mkdir -p "$R"
  $BB mount -o loop,noatime "$BASE/rootfs.ext4" "$R" 2>/dev/null || true
fi

if [ ! -d "$R/etc" ]; then
  echo "linux container not installed: $R missing (run container/install.sh)" >&2
  exit 3
fi

if [ -z "$DROIDSTAGE_NS" ]; then
  export DROIDSTAGE_NS=1
  exec $BB unshare -m -u -i $BB sh "$0" "$@"
fi

# Inside the private mount namespace: stop propagation back to the host.
$BB mount --make-rprivate / 2>/dev/null
$BB mount -t proc proc "$R/proc" 2>/dev/null
$BB mount -t sysfs sysfs "$R/sys" 2>/dev/null
$BB mount --bind /dev "$R/dev" 2>/dev/null
$BB mount -t devpts devpts "$R/dev/pts" 2>/dev/null
$BB mount -t tmpfs tmpfs "$R/run" 2>/dev/null
mkdir -p "$R/mnt/sdcard"
$BB mount --bind /sdcard "$R/mnt/sdcard" 2>/dev/null
if [ -d /data/local/droidstage-work ]; then
  mkdir -p "$R/mnt/droidstage-work"
  $BB mount --bind /data/local/droidstage-work "$R/mnt/droidstage-work" 2>/dev/null
fi
hostname "${DROIDSTAGE_HOST:-droidstage}" 2>/dev/null

if [ $# -eq 0 ]; then set -- /bin/bash -l; fi
exec $BB chroot "$R" /usr/bin/env -i \
  HOME=/root TERM=xterm-256color \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  "$@"
