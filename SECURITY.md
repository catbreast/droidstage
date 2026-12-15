# Security model

droidstage gives whoever holds a token **root on the phone**. Design
accordingly.

## Trust boundaries

- `token` (tailnet/relay leg): full command execution as root in the
  container and, via host shell tools, on Android itself. Only expose
  commd on a private network (e.g. Tailscale) or through your own relay;
  never port-forward it to the internet.
- `local_token` (loopback leg, 127.0.0.1:18711): reachable by **any app on
  the phone**. It is the only barrier between a random app and a root
  shell, so it must be long and random. There is no default token; commd
  refuses tokens shorter than 16 chars or left as placeholders, and
  refuses a non-loopback `local_bind`.
- The droidstage app stores `local_token` and the optional unlock PIN in its
  private SharedPreferences. Anyone with root (i.e. anyone with a token)
  can read them; the PIN feature is a convenience, not a vault.
- The container directory (`/data/local/droidstage`) is mode 700 so
  ordinary apps cannot walk into the rootfs.

## Built-in guardrails

- Command TTL + idempotency ledger: expired commands do not run, replays
  return cached results instead of re-executing.
- Destructive file writes/deletes outside the safe area require on-phone
  approval (10-minute window) unless explicitly auto-allowed by config.
- commd never logs tokens or the unlock PIN; the unlock script reads the
  PIN at runtime from app prefs and it never appears in command lines
  sent over the wire.

## Blackout curtain boundaries

`lock.unlock` raises a pure-black curtain by default so an
unattended, agent-unlocked phone does not expose its desktop. It is
a privacy / anti-tamper veil, **not** a lock screen:

- The status bar and notification shade still draw above the
  overlay. Hide sensitive notification content in system settings.
- Force-stopping the app, rebooting, or ADB removes the curtain.
- The device underneath is unlocked; the curtain does not replace
  the system lock screen against physical/forensic access.
- OLED panels draw ~no power showing black; LCD panels glow
  faintly (brightness is pinned to minimum while curtained).
- Curtain sessions expire (default 20 min) and commd then relocks
  the device (`KEYCODE_SLEEP`) rather than exposing the desktop.
  Dismissing the curtain yourself (tap sequence, fingerprint/face
  re-unlock, or `curtain.hide`) cancels the auto-relock.

## Reporting

This is a personal project extracted from a daily-driver setup. Open a
GitHub issue for security problems that do not include live tokens or
device identifiers.

## App network access

The app declares the `INTERNET` permission, but only ever connects to
loopback: `127.0.0.1:18711` (commd local leg) and `127.0.0.1:8399`
(virtual-display core). Android requires the permission even for loopback
sockets. The app makes no outbound network connections; all remote access
goes through commd.
