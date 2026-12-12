# GBOS Experience Stack for Linux — v0.6.0-pre

Preview release. The big changes: **GNOME Integration** (your phone on your PC without Waydroid), a rebuilt **Phone
Desktop** with your phone's widgets, a **battery panel**, **one phone with several PCs**, an **updater and
uninstaller**, and a first look at **phone calls** from GNOME.

**Preview quality.** Built and run on the developer's long-running install (a Debian 13 laptop and a Pixel 7). During
this release, full GBOS and GNOME Integration were also installed from scratch on a second machine (an HP Chromebook
x360 with Ubuntu 26.04). Expect to read the docs and do some troubleshooting. Back up first: `try.sh` resets Waydroid.

**Prerequisite:** for full GBOS, a working Waydroid install, binder included. GNOME Integration needs no Waydroid.

> **Upgrading from v0.5.0-pre?** `git pull`, then run **Update** in the installer, with Wireless debugging on so the
> phone gets the new GBOS Cast and phone helper. See [Upgrading](#upgrading-from-v050-pre).

## New since v0.5.0-pre

### GNOME Integration: the phone link without GBOS

- A second install type, chosen on the installer's first page: phone windows, Mirror, Phone Desktop, notifications,
  calls, phone files, sound, the battery panel and the GNOME menu, **without Waydroid**. Nothing is reset, the download
  is about 200 MB of build tools, and it suits machines that can't run the Googlebook desktop.
- A full install can step back to it (Uninstall, first stage), and a GNOME Integration install can become full GBOS
  later.

### Pairing, several PCs and phone restarts

- Phone setup finds the phone on the network, and can pair it with a QR code that you scan from the phone's Wireless
  debugging screen.
- **One phone, several PCs.** Setting the phone up on a second PC no longer unpairs the first. Notifications and media
  controls reach every paired PC, and an app open in a window on one PC moves over when you open it on another.
- **After a phone restart**, GBOS Cast starts the phone helper again by itself once the phone is unlocked and on the
  same network as your PC. Re-arm still does it by hand.
- After moving to another network, the phone looks for your PCs again instead of keeping an old address.
- Re-arm and phone setup replace an outdated phone helper.

### Phone windows and Phone Desktop

- **Phone Desktop** is rebuilt as a workspace: apps open in windows you can move, resize, maximize and close; your
  wallpaper, folders and app icons you can drag; Back, Home and Recents buttons, a searchable app drawer and the
  notification shade; and your phone's **home-screen widgets**, added from a picker, dragged anywhere and resized with
  two fingers. On phones without a desktop mode of their own (like the
  Pixel 7) it no longer shows the phone's taskbar and status bar.
- **Continue On** opens the app as it is on the phone (the same page), instead of starting it over.
- Lower latency: each frame is shown as soon as it arrives instead of waiting for the next one to start, and touch
  events are combined.
- **At most four phone windows**, counted across all your PCs (the phone's limit). A fifth used to open blank; now the
  menu says "Maximum phone windows reached".
- **Locked phone:** opening an app, Mirror or Desktop turns on Pocket mode and asks for the PIN; when the last phone
  window closes, Pocket mode ends and the phone locks again. Notification clicks and the Continue launcher ask for the
  PIN the same way.
- Phone apps opened from Linux always get their own window, never GBOS's cast window.

### The top-bar menu

- A **battery panel**: the phone, every Bluetooth device connected to it that reports a battery (watch, earbuds with
  left, right and case), and Fast Pair earbuds near the phone with their case open (newer ones even with it
  closed).
- A **Pinned** row: drag up to four apps onto it. **Recent**, **Pinned** and **All Apps** each fold away, and the menu
  fits the screen and scrolls on short ones.
- The app list syncs over the encrypted link, with or without GBOS, with a **Sync** button.
- A **Notifications** switch hides phone notifications on this PC without clearing them on the phone.
- Styled like GBOS and following the system colours, with round app icons. It now also loads on GNOME 49 and 50.
- Dragging an app keeps Dash to Panel's auto-hiding panel (and the menu) open.

### Calls (new)

- An incoming call shows a banner with **Answer** and **Decline** that stays on screen until you choose, also in Do Not
  Disturb; once you're talking it offers **Hang up**. The phone presses its own buttons, so the voice stays on the
  phone or your earbuds.
- Only apps that use Android's standard call notification get the buttons. Answering a real call from the banner
  works; Decline and Hang up have been tried with simulated calls only so far.

### Notifications

- Clicking one opens its exact screen in a phone window, without GBOS.
- Restarting the PC's services (or logging in) no longer leaves old copies behind, and the phone's existing
  notifications go into the list quietly instead of popping up one banner each.

### The installer

- **Update** (a page in the installer, or `installer/gbos-install.py update`): pulls the new version with git and
  re-runs only what the changed files feed, puts a newer GBOS Cast and phone helper on the phone, and offers a log out
  when the GNOME extension changed. It never runs Build and reset.
- **Uninstall** in stages: back to the phone link only, everything removed, or the downloads and builds deleted too.
  You see the full list first, and Android's data is only deleted if you choose it.
- **Free up space** deletes the downloads Prepare has already unpacked, and the built system image once Waydroid has
  its copy. It lists everything first.
- Progress for every step, an app-drawer launcher ("GBOS Experience") with its own icon, and the network trust prompt
  now shows its buttons on Ubuntu 26.04.

### Fixes inside GBOS

- A video app could make GBOS close and restart to its boot animation: the display shim passed the compositor a video
  format it rejects. The shim now sends the real format, and skips a frame it can't describe instead.
- On a screen where Android's display is not 1920x1080 (scaling, a side dock), touches landed short of the finger.
  The input bridge now follows the display's live size.
- A fresh install no longer shows "There's an internal problem with your device" at every boot, or Play services'
  "System update: Couldn't update".
- A fresh install's phone link could stay at "Waiting for connections" because GBOS's own Cross-device services switch
  starts off. The install guide covers it and `gb-userfixes.sh` warns about it.
- Waydroid's container service could run out of file descriptors after an hour of setup, and GBOS then failed to
  restart with "Too many open files". The PC's services now read the container's address without asking that service.
- Baking the overlay removes stale copies of the vendor libraries that hid newer ones, and Update re-bakes when a
  release brings new binaries.

## What's in this release

- **Source** (`gbos-0.6.0-pre-src.tar.gz`): the whole repository.
- **Prebuilt Android binaries** (`input-bridge`, `vpd-stub`, `libgb-sf-waydroid.so`, `libgb-hwc-waydroid.so`,
  `vulkan.hybrid64.so`), checked against the committed [`prebuilt.sha256`](prebuilt.sha256) on download.
  `input-bridge` and `libgb-hwc-waydroid.so` are new builds (the fixes above).

```sh
installer/gbos-install.py fetch-prebuilt \
  --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.6.0-pre --dest DIR
```

GBOS Cast (1.25) and the phone helper (v61) are built from source by the installer.

## Upgrading from v0.5.0-pre

You don't need to reinstall, and **don't re-run `try.sh`** (it resets Waydroid).

1. `git pull` in your copy of the repository.
2. Open the installer (`installer/gbos-installer-gui.py`), go to **Update**, press **Check for updates**, then
   **Update**. In a terminal: `installer/gbos-install.py update status`, then `installer/gbos-install.py update`, as
   your normal user (never with sudo).
3. Have **Wireless debugging** on, so Update can put GBOS Cast 1.25 and the phone helper v61 on the phone. If it can't
   find the phone, it asks; skipping is safe, and the next Update does it.
4. Log out and back in when it offers to, so GNOME loads the new extension.

An install from before the updater existed has no record of its version, so its first Update runs every step once. On
full GBOS that includes baking the overlay again, which brings in the fixed display shim and input bridge.

Coming from v0.4.0-pre or earlier? Follow the [v0.5.0-pre upgrade steps](https://github.com/thewraith420/gbos-waydroid/releases/tag/v0.5.0-pre)
first: that release encrypted the phone link, and the phone has to be paired again.

## Known limits

- Decline and Hang up are tested with simulated calls only (Answer also with a real call), and the call's sound stays
  on the phone: talking through the PC is not there yet.
- The clean installs on the second machine were done during this release, before its last changes; those ran only on
  the developer's install. The graphical installer has had few runs outside the developer's machine.
- Starting the phone helper by itself after a phone restart is new and lightly tested.
- At most four phone windows at a time, across all your PCs.
- After a long time away, Google's Cross-Device link inside GBOS can stay at "Looking for your nearby devices" until
  GBOS is restarted.
- Two PCs and one phone. The optional hybrid-GPU mode and kernel add-ons were not re-tested for this release.

## Before you install

- **Full GBOS needs a recent CPU** (run on Intel 13th gen and an Intel N305). `gbos-install.py check` tells you before
  you download anything. GNOME Integration does not have this requirement.
- **`try.sh` resets Waydroid**, deleting existing accounts and apps. `installer/gbos-backup.py` saves and restores them.

## Legal

No Google, Lenovo, Lineage or Chromium binaries are included. The installer fetches each input from its original
publisher and patches your own copies. You are responsible for the license terms of what you download. Code is MIT,
except the GPL-2.0 kernel modules under `kernel/`. Unofficial; not affiliated with or endorsed by Google or Lenovo.

## Earlier releases

See the [releases page](https://github.com/thewraith420/gbos-waydroid/releases).
