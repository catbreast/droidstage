# Compatibility

## Tested

| Device | ROM | Root | Notes |
|---|---|---|---|
| OnePlus 13 | ColorOS (Android 16/17) | KernelSU | loop-image rootfs, guard v6 lineage |
| realme GT7 | realme UI / ColorOS family | KernelSU | loose-directory rootfs |

## Expected to work, untested

- Magisk / APatch: busybox paths are auto-detected
  (`/data/adb/magisk/busybox`, `/data/adb/ap/bin/busybox`); service.d
  semantics are similar. The thawkeeper's freezer paths are
  ColorOS-specific and may be no-ops elsewhere.
- Other arm64 devices whose kernel enables namespaces
  (`CONFIG_NAMESPACES`, mount/ipc/uts) — most modern GKI kernels do.

## Will not work

- **No root.** Real `chroot`/`unshare`/mount, `/data/local` placement,
  freezer control, boot autostart and lock-screen PIN entry all require
  root. A proot-based userland (Termux proot-distro, UserLAnd) can run
  the Debian tools, and Shizuku + accessibility can approximate some
  app-side features, but that is a different, weaker stack — not this one.
- x86_64 devices/emulators (rootfs and commd builds are arm64).
- ROMs that block `service.d` scripts or kill root daemons aggressively
  beyond what the guard/thawkeeper can repair.

## Kernel notes

The container shares the Android kernel. Debian userland version is
independent of the kernel; upgrading bookworm -> trixie in place works.
systemd inside the chroot is not supported (no PID 1); use the guard
scripts for supervision.
