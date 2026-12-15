# droidstage

[中文 README](README.zh-CN.md)

**Turn a rooted Android phone into a remotely operable Linux box — with a real
Debian container, a root daemon that survives OEM app-freezing, and a thin
Android shell app for accessibility, notifications and virtual displays.**

> Status: extracted from a daily-driver setup (OnePlus 13 + realme GT7,
> ColorOS, KernelSU). It works there; other devices/ROMs are untested.
> Root is required. There is no non-root mode — see
> [docs/compatibility.md](docs/compatibility.md).
>
> The shell app is a **62 KB APK with zero dependencies** (pure Java,
> no Gradle); commd is a single static-ish Rust binary (~3 MB stripped).

<p align="center">
  <img src="docs/demo.gif" width="300" alt="An agent driving the calculator on a virtual display: launch, tap 7, tap ×, tap 8, tap =, result 56 — the real screen is never touched">
</p>

*Above: an agent operating an app on a **virtual display** over the
commd protocol — launch, taps, result. The phone's real screen stays
free for its owner.*

## Why

AI agents and automation keep needing a phone that can actually *do* things:
run Linux tools on-device, see the screen as an element tree instead of pixels,
read notifications, tap/swipe on a virtual display without touching the real
one, and stay alive while the OEM freezer tries to kill everything.

Existing options each cover a slice: Termux/proot gives you a fake-root
userland, Shizuku gives shell privilege, Rungic gives a desktop. droidstage
is the opposite trade: **real root, real chroot, no desktop** — a Debian 13
arm64 container plus the smallest Android app that can bridge the gaps a
container cannot cross (accessibility, notification listener, virtual
display, unlock PIN entry).

|  | real root | real Linux userland | screen element tree | virtual display | survives OEM freezing |
|---|---|---|---|---|---|
| **droidstage** | yes | Debian chroot | yes (accessibility) | yes | yes (guard + thawkeeper) |
| Termux + proot | no (fake root) | yes | no | no | no |
| Shizuku | no (shell uid) | no | no | no | partial |
| Linux Deploy / Droidspaces | yes | chroot/container | no | no | no |
| Rungic | yes | desktop-oriented | no | desktop | partial |

## Blackout curtain: AI unlocks, screen stays black

When an agent unlocks the phone to work unattended, the physical
screen should not sit there showing your desktop. `lock.unlock`
therefore raises a **pure-black curtain** by default
(`curtain: "auto"` — only when the call actually unlocked the
device; if you are already using the phone it never interrupts,
and `curtain: "off"` opts out for watched/debug sessions):

- The curtain swallows all touches; to a bystander the phone looks
  asleep. OLED panels draw ~no power showing black, and brightness
  is pinned to minimum.
- You dismiss it with a **custom corner-tap sequence** (3–8 taps on
  the four corners, zero feedback, recordable in the app — change
  the default `0,1,2,3`), or by sleeping the phone and unlocking
  with fingerprint/face as usual, or remotely via `curtain.hide`.
- Sessions are short-lived (default 20 min): on expiry commd
  **relocks the device** instead of leaving the desktop exposed.
- It is a privacy/anti-tamper veil, not a lock screen — see
  [SECURITY.md](SECURITY.md) for the honest boundaries.

## Architecture

```
  you / your agent
        |  TCP JSON-lines (tailnet) or relay WebSocket, token auth
        v
  commd (Rust, ~5 MB RSS)        <- runs as root inside the container,
        |                           survives app freezing/killing
        +-- shell / files / linux.exec     (container + host root)
        +-- lock.unlock, on-demand wake    (thaw + relaunch the app)
        +-- vscreen.*  ------------------> droidstage app (Java thin shell)
        +-- notify / a11y  -------------->   accessibility, notification
                                             listener, virtual display
  Debian 13 arm64 chroot  /data/local/droidstage
    enter.sh: busybox unshare(mount/ipc/uts) + proc/sys/dev mounts + chroot
    optional loop-image rootfs (rootfs.ext4) for fast boot scans
  guard + thawkeeper (service.d): 60 s supervision, anti-freeze watchdog
```

Design points that took real incidents to learn:

- **Endpoint first.** commd is the only network endpoint; the app is a
  replaceable peripheral. If the app is frozen or killed, commd thaws and
  relaunches it on demand.
- **TTL + idempotency ledger.** Every command carries an id and a deadline;
  replays return the cached result instead of re-executing. A retried
  `reboot` must not reboot twice.
- **Approval cards for destructive file ops.** Writes/deletes outside the
  safe area wait for an on-phone approval with a timeout.
- **Virtual display element tree.** `vscreen.see` returns UI elements and a
  screenshot from a headless display; automation does not fight the user
  for the real screen.

## Quickstart

Requirements: arm64 Android, root (KernelSU tested; Magisk/APatch expected),
busybox from your root solution, ~2 GB free.

```sh
# 1. Container (on the phone, as root)
sh container/install.sh            # downloads Debian trixie rootfs (lxc-images)
cp container/enter.sh /data/local/droidstage/
chmod 755 /data/local/droidstage/enter.sh
/data/local/droidstage/enter.sh cat /etc/os-release

# 2. commd — or skip building: grab commd-*-aarch64 + the APK from
#    the Releases page and use those directly.
#    (build anywhere with Rust + aarch64 target)
cargo build --release --manifest-path commd/Cargo.toml \
  --target aarch64-unknown-linux-gnu
# copy binary + a config based on commd/config.example.json (chmod 600)
# into the container at /root/commd/, plus container/commd-run.sh

# 3. App (needs Android SDK: build-tools + platforms;android-35)
ANDROID_HOME=$HOME/Android/Sdk app/build.sh
adb install -r app/droidstage.apk
# open the app, set local_token to match commd.json, grant accessibility +
# notification listener + overlay, allow background running

# 4. Boot persistence (KernelSU/Magisk service.d)
cp container/service.d/*.sh /data/adb/service.d/
cp container/thawkeeper.sh /data/local/droidstage-thawkeeper.sh
chmod 755 /data/adb/service.d/*.sh /data/local/droidstage-thawkeeper.sh
```

Then talk to it (from inside the container, or over your tailnet):

```sh
python3 examples/pcall.py ping '{}'
python3 examples/pcall.py shell '{"cmd": "id; uname -a"}'
python3 examples/pcall.py status '{}'
```

## Security

This is a root remote-control stack. Treat the tokens like SSH keys:
commd refuses placeholder/short tokens and a non-loopback local bind, the
container directory is mode 700, and destructive file operations need
on-phone approval. Read [SECURITY.md](SECURITY.md) before exposing anything.

## Layout

| Path | What |
|---|---|
| `container/` | install/enter scripts, guard, thawkeeper, service.d entries |
| `commd/` | Rust daemon: protocol, ledger, tool dispatch |
| `app/` | droidstage Java thin shell + virtual-display core, no-Gradle build |
| `examples/` | minimal JSON-lines client |
| `docs/` | architecture, compatibility, protocol notes |

## License

MIT. The Debian rootfs is downloaded from
[linuxcontainers.org](https://images.linuxcontainers.org/) at install time
and is not redistributed here.
