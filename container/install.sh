#!/system/bin/sh
# Install the Debian container on a rooted arm64 Android phone.
# Run as root on the phone (e.g. via adb shell + su, or a root terminal):
#   sh install.sh
#
# Env overrides:
#   DROIDSTAGE_BASE  install dir          (default /data/local/droidstage)
#   DEBIAN_RELEASE    trixie | bookworm    (default trixie)
#   ROOTFS_URL        full rootfs.tar.xz URL (default: latest lxc-images build)
#   IMAGE_MIRROR      image server base    (default https://images.linuxcontainers.org)
#                     e.g. https://mirrors.tuna.tsinghua.edu.cn/lxc-images
set -eu
BASE=${DROIDSTAGE_BASE:-/data/local/droidstage}
REL=${DEBIAN_RELEASE:-trixie}
MIRROR=${IMAGE_MIRROR:-https://images.linuxcontainers.org}

[ "$(id -u)" = "0" ] || { echo "must run as root" >&2; exit 1; }
case "$(uname -m)" in aarch64|arm64) ;; *) echo "arm64 only" >&2; exit 1;; esac
[ -d "$BASE/rootfs/etc" ] && { echo "already installed: $BASE/rootfs" >&2; exit 1; }

BB=${BUSYBOX:-}
if [ -z "$BB" ]; then
  for c in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox \
           /data/adb/ap/bin/busybox /system/xbin/busybox; do
    [ -x "$c" ] && { BB=$c; break; }
  done
fi
[ -n "$BB" ] || { echo "busybox not found (set BUSYBOX=)" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl not found" >&2; exit 1; }

URL=${ROOTFS_URL:-}
if [ -z "$URL" ]; then
  INDEX="$MIRROR/images/debian/$REL/arm64/default/"
  echo "finding latest build: $INDEX"
  SERIAL=$(curl -fsSL "$INDEX" | grep -oE '20[0-9]{6}_[0-9]{2}:[0-9]{2}' | sort | tail -n 1)
  [ -n "$SERIAL" ] || { echo "could not discover latest build; set ROOTFS_URL=" >&2; exit 1; }
  URL="$INDEX$SERIAL/rootfs.tar.xz"
fi

mkdir -p "$BASE/rootfs"
echo "downloading $URL"
curl -fL --progress-bar -o "$BASE/rootfs.tar.xz" "$URL"
# A truncated download must never reach tar (learned the hard way).
$BB xz -t "$BASE/rootfs.tar.xz"
echo "extracting..."
$BB tar -xJf "$BASE/rootfs.tar.xz" -C "$BASE/rootfs"
rm -f "$BASE/rootfs.tar.xz"
# The container is root-only: other apps must not walk into it.
chmod 700 "$BASE" "$BASE/rootfs" "$BASE/rootfs/root" 2>/dev/null || true
echo "installed. Try: $BASE/enter.sh cat /etc/os-release"
