# GBOS Experience Stack for Linux — v0.9.0-pre

Quick Share built in, a widget picker with previews, GBOS that sleeps when you're not using it, and a phone link that
asks much less of both the PC and the phone. It follows
[v0.8.4-pre](https://github.com/thewraith420/gbos-waydroid/releases/tag/v0.8.4-pre) and the Android 17 base from
[v0.8.0-pre](https://github.com/thewraith420/gbos-waydroid/releases/tag/v0.8.0-pre).

**Preview quality.** Built and run on the developer's two machines (a Debian 13 laptop and an HP Chromebook x360 with
Ubuntu 26.04) and one Pixel 7. Expect to read the docs and do some troubleshooting.

## New

- **Quick Share, with no extra app.** Your PC shows up in the Quick Share list on Android phones on the same network.
  Each transfer asks first, with a 4-digit code to compare, and files go to Downloads. To send, use **Send with Quick
  Share** in Files' right-click menu or **Send files** in the Phone Hub menu. Your own phone takes the files without a
  tap; if it's locked, unlock it or type its PIN on the PC. Receiving is on by default; the menu's settings turn it off.
- **Auto sleep for GBOS.** Turn it on in the Phone Hub menu, and GBOS goes to sleep 15 seconds after you close its last
  window. It then uses no processor time and gives memory back (1.2 to 1.6 GB on the laptop), and it wakes when you
  open it. Your phone's windows, notifications and files keep working meanwhile. Android apps inside GBOS do nothing
  while it sleeps, so they don't notify you or download. Off by default.
- **A picker for phone widgets, with previews.** **Add widget** now shows each widget as your phone draws it, with its
  size, instead of a plain list. The first opening takes about 15 seconds while the phone draws them all.
- **Choose what the Phone Hub menu shows.** The gear at the top of the menu opens a settings window with a switch for
  each button, tile and app row. It can also put the phone's battery next to its icon in the top bar.
- **Finger scrolling in the Phone Hub menu**, the dialer's contacts and the widget picker. Hold an app for a moment
  before dragging to pin it.

## Faster and lighter

- **Phone windows use the graphics chip to decode video.** A full-size window at 60 frames a second went from about
  56% of one processor core to 8% in a bench test on the laptop. If the chip can't do it, the window uses the processor
  as before.
- **The phone is woken far less often** while no phone window is open: about 320 network packets a minute instead of
  600. The effect on its battery has not been measured.
- **Less work on the PC while idle.** With GBOS asleep, the background services went from 3.7% of one core to 1.1%.
  GBOS itself needs roughly 120 MB less memory.
- **No more constant Wi-Fi scans.** On full GBOS, a service made the PC's Wi-Fi card look for networks about every 35
  seconds.

## Fixes

- **After the PC sleeps or changes networks:** GBOS could be left without Wi-Fi, Bluetooth or a working local network
  address. All three now recover by themselves.
- **Starting GBOS** shows its boot animation in one window, without a black flash.
- **Sound dropping out when GBOS starts:** GBOS announces all of the PC's devices again, and an older version of the
  camera library libcamera then crashed the PC's audio service. Seen on Debian 13 (libcamera 0.4), not on Ubuntu 26.04
  (0.7). Installing or updating full GBOS now adds a small WirePlumber setting that prevents it, on PCs where every
  camera is a USB webcam. Uninstalling removes it.
- **Closed GBOS apps in their own window** could leave their last picture on the screen and keep GBOS from going to
  sleep, because Android's empty desktop was counted as an open app.
- **Phone apps opened inside GBOS:** one failed check could cut the sound, or close the app on the phone, while its
  window was still open.
- **The phone link comes back by itself when the phone helper has stopped.** GBOS Cast now notices and has your PC start
  it again. Before, it did that only after a phone restart, and the link could stay down until you pressed **Re-arm**.
  Notifications, calls and widgets no longer wait for the helper, and the menu says what is going on.
- **The phone link** no longer restarts itself over a connection that had already been replaced.

## Security

Update if you run full GBOS.

- **Any Android app inside GBOS could send commands to the phone link on the PC**: ring the phone, try PINs on it, or
  shut GBOS down. Only the four commands GBOS's own widget needs are accepted now.
- **Other users of the same PC could read the phone link's secret token** in the list of running programs. It is no
  longer there.

## More Linux systems

GBOS now installs on **CachyOS**, an Arch-based system, thanks to
[marufmoinuddin](https://github.com/marufmoinuddin), who found and fixed what stood in the way
([#1](https://github.com/thewraith420/gbos-waydroid/pull/1)): a kernel with neither SELinux nor AppArmor switched on, a
different compression library, and leftovers from an earlier Waydroid setup.

One command now builds and installs every kernel add-on a PC needs:
`installer/gbos-install.py addons --out ~/gbos/addons --build --install`.

## Upgrading

- **From any v0.8 version:**
  1. Install the two packages Quick Share uses: `sudo apt install python3-cryptography python3-nautilus`.
  2. Turn on **Wireless debugging** on the phone. It gets a new GBOS Cast (1.41) and phone helper (v65).
  3. Run `git pull`, then press **Update features** on the installer's Update page (or run
     `installer/gbos-install.py update` as your normal user). On full GBOS, GBOS restarts. Open phone windows close.
  4. Log out and back in to load the new GNOME extension.

  Upgrade GBOS is not needed this time.
- **From v0.7.0-pre:** do the same, then reopen the installer and press **Upgrade GBOS**, as in
  [v0.8.0-pre's upgrade steps](https://github.com/thewraith420/gbos-waydroid/releases/tag/v0.8.0-pre).

## What's in this release

- **Source** (`gbos-0.9.0-pre-src.tar.gz`): the whole repository.
- **Prebuilt Android binaries** (`input-bridge`, `vpd-stub`, `libgb-sf-waydroid.so`, `libgb-hwc-waydroid.so`,
  `libnative_bridge_vdso.so`, `vulkan.hybrid64.so`), checked against the committed [`prebuilt.sha256`](prebuilt.sha256)
  on download. They are the same as in v0.8.1-pre through v0.8.4-pre.

```sh
installer/gbos-install.py fetch-prebuilt \
  --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.9.0-pre --dest DIR
```

GBOS Cast and the phone helper are built from source by the installer.

## Known limits

New in this release:

- **Decoding on the graphics chip was tested on two PCs, both with Intel graphics**, not on AMD. If a phone window shows
  wrong colours, glitches or a black picture, run `touch ~/.config/gbos/hw-decode-off` and open the window again.
- **Quick Share** works over Wi-Fi on the same network only. Sending to someone else's phone by QR code has not been
  tested.
- **Open GBOS** does nothing if you press it in the moment GBOS is falling asleep. Press it again.
- CachyOS was tested by its contributor on one PC, not by the developer.

Found while testing this release:

- **Minimizing a GBOS app that has its own window** with the button in the app's title bar leaves a small picture of it
  in the corner of the screen, and the dock icon doesn't bring it back. Close it from the dock or the overview, or open
  the full GBOS desktop and restore it there.

As before:

- **Upgrade GBOS has had few runs.** It moved one PC to the newer Googlebook image and later to the Android 17 vendor
  image. The other was moved by hand. Until you press **Keep it**, it needs free disk space for both copies of GBOS.
- In multi-window mode, a window that sits behind another may still feel heavier than it should.
- ARM apps were tested on Intel CPUs only.
- The first minute or two after GBOS starts can be slow while Android settles.
- Calls over Bluetooth have no echo cancellation, so headphones sound best. If people say you sound harsh, lower the
  microphone's input volume (about 40% worked here).
- While GBOS's Bluetooth is on, the PC itself has no Bluetooth, so calls can't be talked on the PC then.
- Only apps that use Android's standard call notification get Answer and Decline on the banner.
- At most four phone windows at a time, across all your PCs. Widgets don't count toward them.
- A clean install was not re-run for this release. The graphical installer has had few runs outside the developer's
  machines.

## Before you install

- **Full GBOS needs a recent CPU** (run on Intel 13th gen and an Intel N305). `gbos-install.py check` tells you before
  you download anything. GNOME Integration does not have this requirement.
- **`gbos-image.sh` resets Waydroid on a new install**, deleting existing accounts and apps.
  `installer/gbos-backup.py` saves and restores them.

## Legal

No Google, Lenovo, Lineage or Chromium binaries are included. The installer fetches each input from its original
publisher and patches your own copies. You are responsible for the license terms of what you download. Code is MIT,
except the GPL-2.0 kernel modules under `kernel/`. Unofficial; not affiliated with or endorsed by Google or Lenovo.
`libnative_bridge_vdso.so` is built from Android's open source (Apache 2.0).

## Earlier releases

See the [releases page](https://github.com/thewraith420/gbos-waydroid/releases).
