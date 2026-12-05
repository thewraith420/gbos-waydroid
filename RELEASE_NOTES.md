# GBOS Experience Stack for Linux — v0.5.0-pre

Preview release. The big change: **the whole link between your phone and your PC is now encrypted.**

**Preview quality.** Built and run on the developer's long-running install (one Debian 13 laptop, one Pixel 7). Expect to
read the docs and do some troubleshooting. Back up first: `try.sh` resets Waydroid.

**Prerequisite:** a working Waydroid install, binder included.

> **Upgrading from v0.4.0-pre or earlier? Update both sides.** The old and new phone software cannot talk to each other.
> Follow [Upgrading](#upgrading-from-v040-pre) below, including phone setup, which pairs the two.

## New since v0.4.0-pre

### The phone link is encrypted

- Touch and keyboard input, screen video, sound, notifications, the app list, files, PIN unlock and the control channel
  all use TLS 1.3. Each side accepts only the other's certificate, exchanged over adb when you pair the phone. There is
  no unencrypted fallback.
- The phone's remaining plain ports answer only to the phone itself, and the PC's relays for GBOS listen only on the
  container bridge.
- Phone setup pairs GBOS Cast with your PC and replaces an old short access token with a longer one.
- GBOS Cast no longer needs an accessibility service.

Someone on your network can still see that the phone and PC are talking, and how much, and nobody else has audited this.
See [Security](README.md#security).

### The GBOS Cast Quick Settings tile

- Tap to start or stop casting without a screen opening. Hold it to open the app.
- Stopping works with the PC asleep or on another network.
- If something is wrong, the reason shows under the tile's name, such as **Waiting for laptop**.

### Fixes

- After moving between networks, the phone could keep using the PC's address from the old one for minutes, or until you
  typed it in. It now looks for the PC first, accepts a new address while casting is off, and searches again as soon as
  its Wi-Fi changes.
- A phone helper built by the installer was missing the words of the locked-phone prompt in cast windows. It has them
  now.

## What's in this release

- **Source** (`gbos-0.5.0-pre-src.tar.gz`): the whole repository.
- **Prebuilt Android binaries** (`input-bridge`, `vpd-stub`, `libgb-sf-waydroid.so`, `libgb-hwc-waydroid.so`,
  `vulkan.hybrid64.so`), checked against the committed [`prebuilt.sha256`](prebuilt.sha256) on download.

```sh
installer/gbos-install.py fetch-prebuilt \
  --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.5.0-pre --dest DIR
```

GBOS Cast (1.15) and the phone helper (v43) are built from source by the installer.

## Upgrading from v0.4.0-pre

You don't need to reinstall, **don't re-run `try.sh`** (it resets Waydroid), and nothing inside GBOS needs re-baking.

```sh
git pull
installer/gbos-install.py check --downloads D --work WORK
installer/gbos-install.py fetch --downloads D
installer/gbos-install.py fetch-prebuilt --url https://github.com/thewraith420/gbos-waydroid/releases/download/v0.5.0-pre --dest DIR
installer/gbos-install.py prepare --downloads D --work WORK --prebuilt DIR --phone-hub
host/install-host.sh phonehub --work WORK
```

Then log out and back in so the PC's services restart, and on the phone:

1. Turn on Wireless debugging and run `host/phonehub/gb-phone-setup.sh --connect IP:PORT --work WORK`. This updates
   GBOS Cast and pairs it with the PC.
2. Press **Re-arm touch forwarding** in GBOS Cast once, so the phone runs the new helper.
3. Check with `installer/gbos-doctor.py`.

Coming from v0.3.0-pre or earlier? Follow the [v0.4.0-pre upgrade steps](https://github.com/thewraith420/gbos-waydroid/releases/tag/v0.4.0-pre)
first (that release adds packages and re-bakes GBOS), using this release's source and download address.

## Known limits

- A full install from scratch was not re-run for this release. The prebuilt binaries and the install scripts are
  unchanged since v0.4.0-pre; the two phone programs were built from this release's source archive.
- The graphical installer's root steps have not been clicked through on a clean machine.
- Moving between networks with the new address handling was tested by planting a wrong address, not yet on a real trip.
- Starting casting from the tile right after a phone reboot has not been tested.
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
