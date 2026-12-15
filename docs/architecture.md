# Architecture

Three layers, one endpoint.

## 1. Container (`container/`)

Debian arm64 rootfs from linuxcontainers.org (lxc-images), unpacked to
`/data/local/droidstage/rootfs` (mode 700). `enter.sh` re-executes itself
under `busybox unshare -m -u -i`, makes mounts private, mounts
proc/sys/dev/devpts/shm/run, bind-mounts `/sdcard` to `/mnt/sdcard`, then
`chroot`s. An optional `rootfs.ext4` loop image is mounted in the host
namespace first, so all entries share one mount and boot-time media scans
do not walk a loose rootfs tree.

Why chroot and not LXC/proot: the kernel already provides namespaces;
chroot + private mounts is the smallest thing that gives a real root
userland with working apt, sshd, Tailscale (userspace mode) and agent
CLIs, at ~zero overhead.

## 2. commd (`commd/`, Rust)

The sole network endpoint, running as root inside the container:

- Transports: relay WebSocket (outbound), tailnet TCP listener, loopback
  TCP listener for the app. JSON-lines envelopes `{id, tool, args}`.
- TTL + idempotency ledger: results cached by command id; replays and
  expired commands never re-execute.
- Per-tool concurrency slots so a long shell call cannot starve ping.
- Owns host/container tools (shell, files with approval, lock.unlock,
  on-demand app wake); forwards app-role tools (vscreen, notify, a11y)
  to droidstage and relays responses, including chunked base64 screenshots.
- Survives OEM freezing: it lives in the freezer root cgroup, parented
  to init via the guard, so killing/freezing the app cannot take it down.

## 3. droidstage (`app/`, Java)

A deliberately thin shell — only what Android APIs gate behind an app:

- Accessibility service (element tree, gestures, screenshot)
- Notification listener (self-recorded notification log)
- Virtual display core (headless display + element extraction)
- Curtain overlay, boot receiver, loopback bridge to commd

Everything else moved into commd over time; the app holds no network
listener and no business logic worth freezing.

## Supervision (`container/service.d/`, `container/thawkeeper.sh`)

- `commd-guard.sh`: 60 s loop; relaunches the commd run loop, repairs
  stale `/mnt/sdcard` mounts after BFU unlock by comparing device:inode
  of the live mount namespace against the host.
- `thawkeeper.sh`: keeps droidstage thawed (cgroup v2 `cgroup.freeze=0`,
  cgroup v1 PID migration only — never flips global freezer state),
  holds a wake lock, rebinds the notification listener when it drops.
