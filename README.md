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
> The shell app is a **70 KB APK with zero dependencies** (pure Java,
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

## What it's actually for

This stack exists because its owner works night shifts and sleeps
through the day. The phone has to be a trustworthy unattended
worker while its human is asleep — and still be a normal phone the
moment he picks it up. The daily-driver uses, in order of how much
they hurt without it:

- **Notifications become alarms.** A work group chat announces
  something time-critical at a random minute (in our case: the
  canteen is serving, in a 25-minute window). A human asleep with
  the phone on silent misses it. droidstage's notification listener
  watches the group while the phone sleeps, matches the keyword,
  and sets a real alarm for a few minutes later — the one sound
  that is allowed to wake him. No cloud, no polling a server: the
  listener, the matcher and the alarm all live on the phone.
- **Scheduled chores run themselves.** Daily check-ins, coupon
  grabs at fixed minutes, points tasks: an agent wakes the phone,
  unlocks it behind a black curtain, does the taps on a virtual
  display, relocks. The owner sees none of it.
- **The real screen stays yours.** Automation happens on a virtual
  display with an accessibility element tree, not by hijacking the
  screen you're looking at. If you pick the phone up mid-task,
  nothing fights you for it.
- **It survives the OEM freezer.** ColorOS (and friends) freeze
  background apps aggressively; naive automation dies silently at
  3 a.m. The guard + thawkeeper keep the daemon and bridge alive,
  and commd can thaw and relaunch the app on demand.
- **A real Linux box in your pocket.** Debian 13 with apt, sshd,
  cron, Python, OCR, coding agents — on the phone's own network,
  reachable over Tailscale, with the phone's sensors and SIMs
  one bridge call away.
- **Unlocking doesn't mean exposing.** When an agent unlocks the
  phone unattended, the physical screen goes pure black (below)
  and relocks itself when the session ends.

> **Who this is for:** primarily assistants in the Muse mould — an
> AI agent with its own cloud VM / always-on sandbox that needs
> hands on a real phone. The agent lives in the cloud (reasoning,
> scheduling, memory); droidstage is its on-device body: the
> container, daemon and shell app it drives over the commd
> protocol. It is not a consumer app and has no UI to speak of —
> if there is no agent on the other end, there is nothing to see.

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

## Connecting your agent — no VPS needed

Most people running a Muse-class assistant have exactly one
always-on machine: the assistant's cloud VM. That is enough. The
connection direction is the trick — **the agent dials out to the
phone**, never the other way:

1. The phone's container runs a full `tailscaled` and joins your
   tailnet (e.g. as `phone-linux`). commd listens on the phone's
   tailnet address (`tailnet_bind` in `commd.json`, e.g.
   `100.x.y.z:18710`).
2. The assistant's VM joins the same tailnet with its built-in
   Tailscale client. That client is outbound-only — it cannot
   accept inbound connections — but outbound is all this needs:
   the agent opens a TCP connection to the phone's tailnet
   address and speaks the commd protocol (token auth, JSON-lines).
3. No VPS, no relay, no port forwarding, no public endpoint. The
   phone works from any network (home Wi-Fi, mobile data) as long
   as its container's `tailscaled` is up; the guard keeps it that
   way.

The optional relay path in commd exists for setups where the agent
cannot join a tailnet at all.

That case — an assistant whose sandbox cannot join a tailnet
(e.g. Gemini on the web) and no VPS — has a ready-made template:
[`deploy/cf-worker/`](deploy/cf-worker/) is a zero-cost
Cloudflare Worker that accepts the phone's outbound relay
WebSocket and exposes it to the assistant as an MCP server
(`phone_call` / `phone_status`), dangerous tools denied by
default.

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
