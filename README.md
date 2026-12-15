# droidstage

[中文 README](README.zh-CN.md)

**Give an AI agent real hands on a rooted Android phone — a Debian 13 container, a root daemon that survives OEM app-freezing, and a 70 KB zero-dependency shell app for accessibility, notifications, and virtual displays.**

Built for cloud-hosted assistants (such as Muse-class agents with their own VM, or web assistants like Gemini via MCP) that live in the cloud for reasoning and scheduling, and need an unattended, trustworthy body on a real phone. It is not a consumer app and has almost no UI — if there is no agent on the other end, there is nothing to see.

> **Status & footprint:** Extracted from a daily-driver setup (OnePlus 13 + realme GT7, ColorOS, KernelSU). Other devices/ROMs are untested. **Root is required** — no non-root mode ([docs/compatibility.md](docs/compatibility.md)). Latest release: **app `v0.12.0`** (~70 KB pure-Java APK, zero dependencies, no Gradle) + **`commd v0.3.3`** (~3 MB Rust binary).

<p align="center">
  <img src="docs/demo.gif" width="300" alt="An agent driving the calculator on a virtual display: launch, tap 7, tap ×, tap 8, tap =, result 56 — the real screen is never touched">
</p>

*An agent operating an app on a **virtual display** over the `commd` protocol — launch, taps, result. The phone's physical screen stays untouched.*

## What It's Actually For

This stack exists because its owner works night shifts and sleeps through the day. The phone has to be a reliable unattended worker while its human is asleep — and turn right back into a normal phone the moment he picks it up:

- **Notifications become alarms.** A work group chat announces something time-critical at a random minute (in our case: the canteen is serving, in a 25-minute window). Asleep with the phone on silent, you miss it. droidstage's notification listener watches the group while the phone sleeps, matches the keyword, and sets a real alarm for a few minutes later — the one sound allowed to wake you. No cloud polling: listener, matcher, and alarm all run on-device.
- **Scheduled chores run themselves.** Daily check-ins, timed coupon grabs, points tasks: an agent wakes the phone, unlocks it behind a pure-black curtain, runs the taps on a virtual display, and relocks. You see none of it.
- **The real screen stays yours.** Automation runs on a headless virtual display via an accessibility element tree, not by hijacking the screen you're looking at. Pick up the phone mid-task and nothing fights you for it.
- **It survives the OEM freezer.** Aggressive ROMs like ColorOS silently kill background automation at 3 a.m. A `service.d` guard + `thawkeeper` watchdog keep the daemon and bridge alive, and `commd` thaws and relaunches the shell app on demand.
- **A real Linux box in your pocket.** Full Debian 13 arm64 (`apt`, `sshd`, `cron`, Python, OCR, coding agents) on the phone's own network, with the phone's sensors, notifications, and SIMs one bridge call away.

## Blackout Curtain: AI Unlocks, Screen Stays Black

When an agent unlocks the phone unattended, your desktop should not sit exposed on the physical screen. `lock.unlock` raises a **pure-black curtain** by default (`curtain: "auto"` — triggers only when the call actually unlocked the device; if you are already using the phone it never interrupts, and `curtain: "off"` opts out for watched/debug sessions):

- Swallows all touches and pins brightness to minimum; OLED panels draw near-zero power, and to bystanders the phone looks asleep.
- Dismiss anytime with a **custom corner-tap sequence** (3–8 taps on the four corners, zero visual feedback, recordable in the app — change the default `0,1,2,3`), or simply sleep and unlock normally with fingerprint/face, or remotely via `curtain.hide`.
- Short-lived by default (20 min TTL): on expiry, `commd` **relocks the device** instead of leaving the desktop exposed.
- This is a privacy/anti-tamper veil, not a lock screen — see [SECURITY.md](SECURITY.md) for its boundaries.

## Connecting Your Agent — No VPS Needed

You do not need a VPS or port forwarding. Pick the path that matches your assistant:

1. **Agent with a cloud VM & Tailscale (e.g. Muse):** **The agent dials out to the phone**, never the other way. The phone's container runs `tailscaled` and `commd` listens on its tailnet IP (`tailnet_bind`, e.g. `100.x.y.z:18710`). Even an outbound-only Tailscale client on the agent's VM can open a TCP JSON-lines connection directly to the phone — zero VPS, zero relay, zero public endpoint, works across Wi-Fi and mobile data.
2. **Web/sandboxed agent with no Tailscale & no VPS (e.g. Gemini on the web):** Use the ready-made [`deploy/cf-worker/`](deploy/cf-worker/) template on Cloudflare Workers' free plan. The phone's `commd` dials out over its built-in relay WebSocket to your Worker (Durable Object), which exposes an authenticated MCP server (`phone_call` / `phone_status`) to your assistant with dangerous tools (`shell`, `linux.exec`, `files.write`, `files.delete`) blocked by default.

## How It Compares

Existing tools each cover a slice. droidstage makes the opposite trade: **real root, real chroot, no desktop** — Debian 13 plus the smallest Android bridge for the few APIs a container cannot reach.

| | Real root | Real Linux userland | Screen element tree | Virtual display | Survives OEM freezing |
|---|---|---|---|---|---|
| **droidstage** | yes | Debian 13 chroot | yes (accessibility) | yes | yes (guard + thawkeeper) |
| Termux + proot | no (fake root) | yes | no | no | no |
| Shizuku | no (`shell` uid) | no | no | no | partial |
| Linux Deploy / Droidspaces | yes | chroot/container | no | no | no |
| Rungic | yes | desktop-oriented | no | desktop | partial |

## Quickstart

Requirements: arm64 Android, root (KernelSU tested; Magisk/APatch expected), `busybox` from your root solution, ~2 GB free.

> Prebuilt binaries (`droidstage-v0.12.0.apk`, `commd-v0.3.3-aarch64`, and `commd-v0.3.3-aarch64-musl`) are available on the [Releases](https://github.com/catbreast/droidstage/releases) page if you prefer not to build from source.

```sh
# 1. Container (on the phone, as root)
sh container/install.sh            # downloads Debian trixie rootfs (lxc-images)
cp container/enter.sh /data/local/droidstage/
chmod 755 /data/local/droidstage/enter.sh
/data/local/droidstage/enter.sh cat /etc/os-release

# 2. commd (build anywhere with Rust + aarch64 target, or grab from Releases)
cargo build --release --manifest-path commd/Cargo.toml \
  --target aarch64-unknown-linux-gnu
# Copy binary + config (based on commd/config.example.json, chmod 600)
# into /root/commd/ inside the container, alongside container/commd-run.sh

# 3. Shell app (needs Android SDK: build-tools + platforms;android-35, or grab APK from Releases)
ANDROID_HOME=$HOME/Android/Sdk app/build.sh
adb install -r app/droidstage.apk
# Open the app, set local_token to match commd config, record a custom curtain
# gesture, grant accessibility + notification listener + overlay, allow background run

# 4. Boot persistence (KernelSU/Magisk service.d)
cp container/service.d/*.sh /data/adb/service.d/
cp container/thawkeeper.sh /data/local/droidstage-thawkeeper.sh
chmod 755 /data/adb/service.d/*.sh /data/local/droidstage-thawkeeper.sh
```

Smoke-test from inside the container or over your tailnet:

```sh
python3 examples/pcall.py ping '{}'
python3 examples/pcall.py shell '{"cmd": "id; uname -a"}'
python3 examples/pcall.py status '{}'
```

## Architecture

```
  you / your agent
        |  TCP JSON-lines (tailnet) or outbound relay WSS, token auth
        v
  commd (Rust, ~5 MB RSS)        <- runs as root inside the container,
        |                           survives app freezing/killing
        +-- shell / files / linux.exec     (container + host root)
        +-- lock.unlock, on-demand wake    (thaw + relaunch the app)
        +-- vscreen.*  ------------------> droidstage app (70 KB Java thin shell)
        +-- notify / a11y / curtain  ---->   accessibility, notification
                                             listener, virtual display, curtain
  Debian 13 arm64 chroot  /data/local/droidstage
    enter.sh: busybox unshare(mount/ipc/uts) + proc/sys/dev mounts + chroot
    optional loop-image rootfs (rootfs.ext4) for fast boot scans
  guard + thawkeeper (service.d): 60 s supervision, anti-freeze watchdog
```

Hard-won design invariants (full details in [docs/architecture.md](docs/architecture.md)):

- **Endpoint first:** `commd` is the only network endpoint; the Android app is a replaceable peripheral that `commd` thaws and relaunches on demand.
- **TTL + idempotency ledger:** Every command carries an `id` and `deadline_ms`; expired commands never run, and replays return cached results (a retried `reboot` never reboots twice).
- **On-phone approval for destructive file ops:** Writes and deletes outside safe paths wait for an on-device approval with a timeout.
- **Element tree over raw pixels:** `vscreen.see` returns structured UI elements alongside a headless screenshot so automation stays fast and non-intrusive.

## Security

This is a root remote-control stack — treat tokens like SSH private keys. `commd` refuses placeholder/short tokens and non-loopback local binds, the container directory is mode `700`, and destructive file ops require on-phone approval. Read [SECURITY.md](SECURITY.md) before exposing any endpoint.

## Repository Layout

| Path | What |
|---|---|
| `container/` | Container install/enter scripts, guard, thawkeeper, `service.d` hooks |
| `commd/` | Rust daemon: protocol, TTL/idempotency ledger, tool dispatch, relay client |
| `app/` | 70 KB pure-Java thin shell + virtual-display core + blackout curtain (no Gradle) |
| `deploy/cf-worker/` | Zero-VPS Cloudflare Worker template (WSS relay + MCP server) |
| `examples/` | Minimal JSON-lines CLI client (`pcall.py`) |
| `docs/` | Architecture, device compatibility, demo capture |

## License

MIT. The Debian rootfs is downloaded from [linuxcontainers.org](https://images.linuxcontainers.org/) at install time and is not redistributed here.
