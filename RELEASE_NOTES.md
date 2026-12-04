# GBOS Experience Stack for Linux — v0.4.0-pre

Preview release, and a new name for the project: it has grown from "Googlebook OS on Waydroid" into a stack. Your
phone's screen, apps, notifications and files now work on your Linux desktop **without Android running on the PC**, and
the Googlebook desktop is there when you want it.

**Preview quality.** The new features were built and run on the developer's long-running install (one Debian 13 laptop,
one Pixel 7). `prepare` was run into an empty work folder for this release, but the steps after it (reset, bake,
pairing) have **not** been re-run from clean. Expect to read the docs and do some troubleshooting. Back up first:
`try.sh` resets Waydroid.

**Prerequisite:** a working Waydroid install, binder included.

> **If you tried v0.3.0-pre:** its `prepare` step crashed (`NameError: name 'tools' is not defined`), so it could not be
> installed or upgraded to. That is fixed here. A second problem behind it, on new work folders, is fixed too.

## New since v0.3.0-pre

### Your phone without GBOS running

- **Native phone windows.** Mirror, Desktop and individual phone apps open in GTK/libadwaita windows that follow your
  system theme. Several apps can be open at once, each with its own virtual screen on the phone and its own taskbar icon.
- **Closing a window behaves like a phone.** Closing Mirror sends the phone home; closing an app window leaves the app
  running. A new **Quit app** button stops it. Music keeps playing when a window closes.
- **Better touchpad swipes.** Two-finger swipes no longer depend on where the cursor is: a quick sideways flick in Mirror
  is Back, and longer swipes have room to travel.
- **Scrolling in app windows stays on course.** Each two-finger scroll keeps to one direction until you lift your
  fingers. Chrome windows send your scroll as a finger swipe, so scrolling a page no longer spins a carousel under the
  cursor. Other apps that need this can be listed, one package per line, in `~/.cache/gbos/touch-scroll-apps`.
- **Phone files in GNOME Files.** The phone appears in the sidebar while it's reachable, over TLS.
- **Notifications, media controls, battery, Do Not Disturb sync and Ring phone** work with GBOS shut down.
- **Continue On in the Linux dock**: the app open on your phone appears as a "Continue …" launcher.
- **GNOME menu:** Mirror and Desktop buttons, Pocket mode, audio on laptop or phone, Do Not Disturb sync, PIN unlock,
  Ring phone, Close Desktop UI and Shut Down GBOS.

### Security

- **The phone-link ports open only on networks you trust.** New optional firewall (on by default in the graphical
  installer), with a notification that asks about each new network.
- **The PC verifies the phone with a pinned TLS certificate** before trusting its address. Previously it sent the link
  token in the clear to whatever address it was checking.
- **Signed discovery:** the phone only follows a reply signed with your install's token. Before, anything that answered
  on a network could pose as your PC.
- **PIN unlock only over TLS**, and the local file share rejects requests from web pages (DNS rebinding).
- **Still not encrypted:** touch and keyboard input, video, sound and notifications, and the control channel carries the
  token in the clear. Use it only on networks you control. See [Security](README.md#security).

### Fixes

- A second Cross-Device crash: two association changes at once could crash Google's Cross-Device app. The
  `services.jar` patch now covers it.
- Virtual Wi-Fi could stay unconnected because Android never scanned on its own.
- GBOS's many internal loop devices no longer fill the GNOME Files sidebar.
- GBOS Cast finds the PC again after you change networks.

### Installer

- `check` now reports the libraries the phone windows need, with Debian package names.
- The host-services page offers the network firewall.
- The health check (`gbos-doctor.py`) now covers the phone files service, the network prompt and the firewall.

## What's in this release

- **Source** (`gbos-0.4.0-pre-src.tar.gz`): the whole repository.
- **Prebuilt Android binaries** (`input-bridge`, `vpd-stub`, `libgb-sf-waydroid.so`, `libgb-hwc-waydroid.so`,
  `vulkan.hybrid64.so`), checked against the committed [`prebuilt.sha256`](prebuilt.sha256) on download.

```sh
installer/gbos-install.py fetch-prebuilt \
  --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.4.0-pre --dest DIR
```

GBOS Cast (1.13) and the phone helper (v41) are built from source by the installer.

## Upgrading from v0.3.0-pre

You don't need to reinstall, and **don't re-run `try.sh`**: it resets Waydroid.

```sh
git pull
installer/gbos-install.py check --downloads D --work WORK      # lists any new packages to install
installer/gbos-install.py fetch --downloads D                  # picks up two small new tools (smali, baksmali)
installer/gbos-install.py fetch-prebuilt --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.4.0-pre --dest DIR
installer/gbos-install.py prepare --downloads D --work WORK --prebuilt DIR --phone-hub
host/install-host.sh phonehub --work WORK
host/install-host.sh gnome-extension                           # GNOME; then log out and back in
sudo host/install-host.sh system firewall                      # run this on your home network
sudo install -m 644 recipe/66-waydroid-loop-ignore.rules /etc/udev/rules.d/ && sudo udevadm control --reload
waydroid session stop && sudo waydroid container stop
cd WORK && sudo ./bake-apps.sh
```

Then start Waydroid, update GBOS Cast on the phone with `host/phonehub/gb-phone-setup.sh` over wireless debugging (or
USB), press **Re-arm touch forwarding** in GBOS Cast once, and check with `installer/gbos-doctor.py`.

## Known limits

- Only `prepare` was re-tested from an empty folder; the graphical installer's root steps have not been clicked through on
  a clean machine.
- Opening the exact screen behind a clicked notification needs GBOS running; otherwise the app opens.
- The list of phone apps refreshes only while GBOS runs.
- After a long time away, the Cross-Device link can stay at "Looking for your nearby devices" until GBOS is restarted.
- One test machine and one phone. The optional hybrid-GPU mode and kernel add-ons were not re-tested for this release.

## Before you install

- **Recent CPU required** (run on Intel 13th gen). `gbos-install.py check` tells you before you download anything.
- **`try.sh` resets Waydroid**, deleting existing accounts and apps. `installer/gbos-backup.py` saves and restores them.

## Legal

No Google, Lenovo, Lineage or Chromium binaries are included. The installer fetches each input from its original
publisher and patches your own copies. You are responsible for the license terms of what you download. Code is MIT,
except the GPL-2.0 kernel modules under `kernel/`. Unofficial; not affiliated with or endorsed by Google or Lenovo.

## Earlier releases

See the [releases page](https://github.com/thewraith420/gbos-waydroid/releases).
