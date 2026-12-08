# GBOS Experience Stack for Linux

**Googlebook OS and your Android phone, on your Linux desktop.**

<img alt="Screenshot: a GNOME desktop with two phone apps in their own windows, the Phone Mirror window and the Phone Hub top-bar menu open" src="assets/readme/shot-hero.jpg" width="100%">

<sub>Screenshot: two phone apps in their own windows, Phone Mirror and the top-bar menu. Message details are covered.</sub>

GBOS is two things that work together:

* **Your phone, on your PC.** Mirror it, open its apps in their own windows, answer its notifications, browse its files
  in GNOME Files. **None of this needs Android running on your PC.**
* **Googlebook OS, when you want it.** The Android 17 "Googlebook" system from a Lenovo Googlebook 15 recovery image,
  running inside [Waydroid](https://waydro.id) with Play Store, ARM apps, sound, Bluetooth and Google's own Phone Hub.

> [!WARNING]
> **Unofficial and experimental.** A hobby bring-up, developed and tested on one laptop (Debian 13, GNOME) and one phone
> (a Pixel 7). Not affiliated with or endorsed by Google, Lenovo or the Waydroid project. "Googlebook", "Android",
> "Pixel" and "Chromium" belong to their owners. Read [Security](#security) before using it.

[What you get](#your-phone-in-linux-windows) ·
[How it fits together](#how-it-fits-together) ·
[Requirements](#requirements) ·
[Install](#install) ·
[Security](#security) ·
[Not finished](#not-finished)

## Your phone, in Linux windows

* **Mirror** shows the phone's own screen, with Back, Home and Recent apps in the title bar. Closing the window sends
  the phone to its home screen; whatever was running keeps running.
* **App windows.** Open a phone app on its own virtual screen on the phone (we call it **Offstage**), shaped and scaled
  like the window, so the phone's own screen stays free. Several apps can be open at once, each with its own taskbar
  icon. Closing a window leaves the app running; the **Quit app** button stops it on the phone. One button switches
  between a phone-shaped and a desktop-shaped window.
* **Desktop** opens a desktop-style workspace from your phone, with your wallpaper, folders and pinned apps, a taskbar
  and a notification shade.
* **Mouse, keyboard and touchpad** work as you'd expect: type on your keyboard, scroll and swipe with two fingers, flick
  sideways in Mirror to go back.
* **Sound** plays on the PC while a window is open, or stays on the phone if you prefer.
* **Locked phone?** App windows need the phone unlocked once; you can enter its PIN from the PC. The PIN is only ever
  sent encrypted.

<img alt="Screenshot: the Phone Desktop window, showing a taskbar and app icons, with the Phone Mirror window beside it" src="assets/readme/shot-desktop-mirror.jpg" width="100%">

<sub>Screenshot of Desktop and Mirror open together, with the windows placed on a plain backdrop.</sub>

## Your phone, part of your desktop

<img align="right" width="300" alt="Screenshot: the GNOME top-bar Phone Hub menu with Desktop and Mirror buttons, three switches, a phone app grid and Ring phone" src="assets/readme/shot-menu.png">

* **Notifications** arrive as normal desktop notifications. Reply from the PC, clear one anywhere and it clears on the
  phone too, click one to open the app in a window. To leave an app out, add its package name to
  `~/.config/gbos/notification-blocklist`.
* **Files.** The phone appears in the GNOME Files sidebar while it's reachable. Browse it, copy both ways, rename and
  delete, over an encrypted connection.

* **Media, battery and focus.** What's playing on the phone shows in the desktop's media controls. Battery level and a
  low-battery warning, two-way **Do Not Disturb** sync, **Ring phone** when you've lost it, and optionally locking the PC
  when the phone leaves.
* **Continue On.** The app open on your phone appears in the dock as "Continue …", and one click opens it in a window.
* **Top-bar menu (GNOME).** An optional Shell extension with the link status, Mirror and Desktop buttons, a searchable
  grid of your phone's apps with recents, and switches for **Pocket mode** (phone screen dark and ignoring touches, but
  usable from the PC; it turns on by itself when you open something while the phone is locked), audio on the laptop,
  and Do Not Disturb sync.
* **Quick Settings tile on the phone.** Tap **GBOS Cast** to start or stop casting without opening anything; stopping
  works even with the PC asleep or out of reach. Hold the tile to open the app.

<sub>The menu at right is a screenshot.</sub>

<br clear="all">

<table>
<tr>
<td valign="top" width="57%"><img alt="Screenshot: a Continue Health icon in the desktop's top panel" src="assets/readme/shot-continue-on.jpg" width="500"></td>
<td valign="top" width="43%"><img alt="Screenshot: the phone's Quick Settings with the GBOS Cast tile showing Casting" src="assets/readme/shot-tile.jpg" width="380"></td>
</tr>
<tr>
<td valign="top"><b>Continue On</b>: the app open on the phone, one click away.</td>
<td valign="top"><b>The Quick Settings tile</b> on the phone, seen in Mirror.</td>
</tr>
</table>

## The whole Googlebook desktop

<img alt="Screenshot: the Googlebook desktop with the Phone Hub widget, the list of phone apps open from the taskbar, and the phone's calculator running in its own window" src="assets/readme/shot-gbos-desktop.jpg" width="100%">

<sub>Screenshot of GBOS with the Phone Hub widget, the phone's app list and the phone's Calculator in an App Cast window.</sub>

* The Googlebook desktop in one window, or **multi-window mode** where GBOS apps sit in your Linux app drawer and open
  in their own windows.
* **ARM apps run on x86.** The Googlebook image brings Google's own ARM translation layer, and the install sets Waydroid
  up to use it, so there is no separate libhoudini or libndk script to add. 64-bit ARM (arm64) only: 32-bit-only apps
  won't run.
* Google account sign-in, Play Store, sound, real Bluetooth (your PC's adapter, Quick Share works), virtual Wi-Fi and a
  place on your LAN, and the Linux Terminal VM.
* Google's own **Phone Hub / Cross-Device** link: notification and Do Not Disturb sync, phone files, "Continue On" in the
  Googlebook taskbar, and a **Phone Hub widget** that shows the link and reconnects it.

<img alt="Screenshot: the GNOME app grid with Android apps from GBOS, marked with a blue badge, beside Linux apps" src="assets/readme/shot-app-grid.jpg" width="100%">

<sub>Screenshot of multi-window mode: GBOS apps (blue badge) in the GNOME app grid beside Linux apps.</sub>

| Works with GBOS shut down | Needs GBOS running |
|---|---|
| Mirror, app windows, Desktop | The Googlebook desktop and its apps |
| Desktop notifications, media controls, battery, Do Not Disturb sync, Ring phone | Google's Cross-Device features inside GBOS |
| Phone files in GNOME Files | The Continue On pill in the Googlebook taskbar |
| "Continue …" launcher in the Linux dock | Refreshing the list of phone apps (it is remembered in between) |
| | Opening the exact screen behind a clicked notification (otherwise the app opens) |

## How it fits together

<img alt="Diagram: the phone runs the GBOS Cast app and a helper; the Linux PC runs Phone Hub services that feed the desktop windows, notifications, files and top-bar menu; GBOS in Waydroid is an additional part you start when you want it" src="assets/readme/architecture.svg" width="100%">

The phone side is a small companion app, **GBOS Cast**, plus a helper that runs with the same rights as `adb shell`. No
root on the phone. More detail in [ARCHITECTURE](docs/ARCHITECTURE.md).

## Requirements

| | |
|---|---|
| **Waydroid** | Already working on your machine, binder included. GBOS replaces the Android image inside Waydroid; it does not install Waydroid. |
| **CPU** | Recent x86-64. Run on a 13th-gen Intel laptop; an 8th-gen chip fails without the optional, slow [emulation module](docs/UNSUPPORTED-HARDWARE.md). The installer's first page tells you. |
| **Desktop** | Wayland. Developed on GNOME; the top-bar menu and dock launcher are GNOME-only. |
| **Distribution** | Developed on Debian 13. Others have had little or no testing; the installer's check names what is missing. |
| **Disk** | About 25 GB free, on a real disk (not a RAM-backed `/tmp`). |
| **Phone** | Android 14 or newer with Wireless debugging for setup. Tested with a Pixel 7 only. |

## Install

> [!CAUTION]
> One step **resets Waydroid**: accounts and apps in your current Waydroid are removed (the old Android data is moved
> aside, not deleted). The installer has a back-up step before it, and asks you to type `reset`.

```sh
git clone https://github.com/thewraith420/gbos-waydroid.git && cd gbos-waydroid
sudo apt install python3-gi gir1.2-gtk-4.0 gir1.2-adw-1
installer/gbos-installer-gui.py          # as your normal user
```

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/screenshots/01-check-dark.png">
  <img alt="The GBOS installer: a sidebar of thirteen steps, with the machine check reporting Ready to install" src="assets/screenshots/01-check-light.png" width="860">
</picture>

Work down the sidebar. Each page has one button, and every command is printed before it runs.

| Steps | What happens |
|---|---|
| 1-3 | Check your machine, download about 10 GB from the original publishers (checksummed), build in a work folder |
| 4-6 | Optional backup, reset Waydroid onto GBOS, install everything on top |
| 7 | Host services: Wi-Fi, LAN, Phone Hub, the GNOME menu and the network firewall |
| 8-9 | Set the main user, sign in with the Google account your phone uses |
| 10-11 | Set up and pair your phone |
| 12-13 | Pick single- or multi-window mode, run the health check |

**[The installer step by step, with screenshots](docs/INSTALLER.md)** ·
[the same thing as commands](docs/INSTALL.md) ·
[trying it on a machine that already runs Waydroid](docs/FIRST-TRIAL.md)

**Updating** an existing install does not need a reset: see [Updating](docs/INSTALL.md#updating).

## Security

The phone link gives a PC a lot of power over a phone, so here is what is and isn't protected today.

**Protected**

* **The phone link is encrypted.** Touch, keyboard, screen video, sound, notifications, the app list, files and PIN
  unlock all travel over TLS 1.3. Each side accepts only the other's certificate, exchanged over adb when you pair the
  phone, and there is no unencrypted fallback.
* **Only your phone and your PC.** Each proves itself to the other before anything is accepted. The phone also follows
  only a signed discovery reply, so another machine on the network can't pose as your PC.
* **Only trusted networks.** A firewall keeps the phone-link ports closed except on networks you've trusted. A
  notification asks the first time you join a new one.

**Still true**

* This is a hobby project that nobody else has audited. Someone on your network can still see that the phone and PC are
  talking, and how much, and can try the open ports.
* The keys are ordinary files in your home folder: anyone who can read them can use the link.

So still prefer networks you control. Note that GBOS itself is a development-grade Android (a userdebug build with
root `adb`, plus `frida` inside the container), and that the Phone Hub setup edits Play services' local databases to
switch on features Google has not rolled out to this device. Details:
[host/README](host/README.md#trust-model-read-this-before-exposing-the-pc-on-an-untrusted-network).

## Not finished

* **A full clean install has not been re-run for this release.** The download-and-build part (`prepare`) was last run
  into an empty folder for v0.4.0-pre; the last full run, up to pairing the phone, was several releases ago. Everything
  newer has been run on the developer's long-running install.
* **The graphical installer's root steps** have never been clicked through on a clean machine. If a step fails, its
  Output pane shows the command to run in a terminal.
* **One test machine, one phone.** Reports from other hardware are very welcome.
* **Setup after a phone reboot** needs one press of **Re-arm** in GBOS Cast, with the services on the PC running.
* **Long trips:** Google's Cross-Device link inside GBOS can stay at "Looking for your nearby devices" after the phone
  has been away a long time. Restarting GBOS clears it.
* **First-run setup wizard:** only its sign-in step runs; the rest needs a Google security chip that doesn't exist here.

The official Phone Hub app streaming is refused on this device because the phone verifies a hardware attestation GBOS
cannot provide, which is why the windows above use this project's own route.

## Bring your own image

This repository contains **no Google, Lenovo, Lineage or Chromium binaries.** The installer downloads each input from its
original publisher, checks its sha256 against [`sources.lock`](sources.lock), and patches **your own copies** with small
scripts that assert the exact bytes they expect and stop on any mismatch. You are responsible for complying with the
license terms of what you download.

A few small Android programs built from this repository's sources are attached to each
[release](https://github.com/thewraith420/gbos-waydroid/releases) and checked against
[`prebuilt.sha256`](prebuilt.sha256) on download. If you'd rather not trust them, the installer can fetch the Android NDK
and build them; the core ones are reproducible.

The code is [MIT](LICENSE), except the kernel modules in [`kernel/`](kernel/README.md) (`vexemu/`, `secctx/`) and the
patch in `kernel/patches/`, which are GPL-2.0 because they link against GPL-only kernel symbols. The CPU-emulation
arithmetic is not in this repository at all (it is fetched at build time from a pinned upstream patch and checked by
sha256).

## Documentation

| | |
|---|---|
| [Installer, step by step](docs/INSTALLER.md) · [Install by command line](docs/INSTALL.md) · [adb tutorial](docs/TUTORIAL-adb.md) | getting it running |
| [Troubleshooting](docs/TROUBLESHOOTING.md) · [Hardware](docs/HARDWARE.md) · [Unsupported hardware](docs/UNSUPPORTED-HARDWARE.md) | when something is off |
| [Architecture](docs/ARCHITECTURE.md) · [Fix catalog](docs/FIX-CATALOG.md) · [Patches](recipe/PATCHES.md) · [Host services](host/README.md) | how and why it works |
| [Releasing](docs/RELEASING.md) | for maintainers |

| Folder | What's in it |
|---|---|
| [`installer/`](installer) | the graphical installer, check/fetch/prepare, backup and the health check |
| [`recipe/`](recipe) | the scripts that build and install the system |
| [`host/`](host) | services on the PC, the phone windows and the GNOME extension |
| [`android/`](android) | sources of the Android apps and the phone helper |
| [`native/`](native), [`kernel/`](kernel/README.md), [`gpu/`](gpu/README.md) | native helpers, optional kernel add-ons, optional hybrid-GPU mode |
| [`tools/`](tools) | `scrub.sh` (run before any commit) and the release script |
