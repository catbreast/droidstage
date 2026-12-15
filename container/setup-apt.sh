#!/bin/bash
# Container phase-1 setup: run INSIDE the chroot via enter.sh.
#   enter.sh /bin/bash /mnt/sdcard/setup-apt.sh   (or copy it into the rootfs)
# Env: DEBIAN_RELEASE (default trixie), APT_MIRROR (default deb.debian.org),
#      DNS_SERVERS (default "1.1.1.1 8.8.8.8")
set -eu
REL=${DEBIAN_RELEASE:-trixie}
MIRROR=${APT_MIRROR:-https://deb.debian.org}
rm -f /etc/resolv.conf
for ns in ${DNS_SERVERS:-1.1.1.1 8.8.8.8}; do echo "nameserver $ns"; done > /etc/resolv.conf
cat > /etc/apt/sources.list <<EOF
deb $MIRROR/debian $REL main contrib non-free non-free-firmware
deb $MIRROR/debian $REL-updates main contrib non-free non-free-firmware
deb $MIRROR/debian-security $REL-security main contrib non-free non-free-firmware
EOF
rm -f /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources
apt-get update
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  python3 python3-pip curl ca-certificates procps iproute2 iputils-ping less file
python3 --version
echo SETUP_DONE
