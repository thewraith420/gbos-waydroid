"""Uninstalling GBOS in stages, each one including the ones before it.

    gbos-install.py uninstall status [--json]      what is installed here, with sizes (changes nothing)
    gbos-install.py uninstall plan  STAGE OPTIONS [--json]   the steps a run would take (changes nothing)
    gbos-install.py uninstall run   STAGE OPTIONS --yes      do it (asks for sudo once, for the root part)

Stages:
    1  back to the phone link: remove the GBOS desktop, keep the phone link and the GNOME extension (the same as a
       GNOME Integration install)
    2  also remove the phone link and the extension: nothing of GBOS left on this PC
    3  also delete the downloads, work, backup and add-on folders

Options:
    --waydroid restore|fresh|remove   stage 1 on a full install: what Waydroid becomes. restore = stock Android with the
                                      data that was set aside when GBOS was installed; fresh = stock Android, empty;
                                      remove = uninstall the Waydroid package and its system folders
    --data keep|delete                GBOS's Android data (accounts, apps): set aside renamed (kept), or deleted
    --phone                           stage 2: also uninstall GBOS Cast and stop the helper on the phone (Wireless
                                      debugging on); without it the phone is left as it is (another PC may use it)

The root part and the user part are separate subcommands (`root`, `user`) so the installer window can run the root part
through one password prompt; `run` calls both.
"""
import argparse
import glob
import json
import os
import pwd
import re
import shlex
import shutil
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
# The root part runs as root with SUDO_USER set: everything below must describe that user's install, and gbos_update
# works out its folders (settings, extension, ...) from $HOME when imported. FOUND 2026-12-07 on the x360: stage 3 read
# root's (missing) installer settings and deleted none of the 22 GB of folders.
if os.geteuid() == 0 and os.environ.get("SUDO_USER") not in (None, "", "root"):
    os.environ["HOME"] = pwd.getpwnam(os.environ["SUDO_USER"]).pw_dir
    for _v in ("XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME"):
        os.environ.pop(_v, None)
import gbos_update  # noqa: E402  config(), find_phone(), the folder layout

STAGES = {1: "Back to the phone link", 2: "Remove the phone link too", 3: "Also delete downloads and builds"}
EXTRA_IMAGES = "/etc/waydroid-extra/images"
WAYDROID_LIB = "/var/lib/waydroid"
UDEV_RULES = ["/etc/udev/rules.d/65-waydroid-input-ignore.rules", "/etc/udev/rules.d/66-waydroid-loop-ignore.rules",
              "/etc/udev/rules.d/99-waydroid-input-ignore.rules"]
MODULES_LOAD = "/etc/modules-load.d/waydroid-iptables.conf"
PHONE_PKG = "com.gbos.cast"


def say(msg=""):
    print(msg, flush=True)


# ---- who and where -----------------------------------------------------------------------------------------------

def user_home():
    """The installing user's home: $HOME as the user, SUDO_USER's when run as root."""
    if os.geteuid() == 0 and os.environ.get("SUDO_USER") not in (None, "", "root"):
        return pwd.getpwnam(os.environ["SUDO_USER"]).pw_dir
    return os.path.expanduser("~")


def waydroid_data():
    return os.path.join(user_home(), ".local", "share", "waydroid", "data")


def data_set_aside():
    """Android data GBOS's Build and reset moved aside (newest first): what `restore` brings back."""
    return sorted(glob.glob(waydroid_data() + ".before-gbos-*"), reverse=True)


def du(path):
    """Bytes used under path (0 if missing). Root-owned Android data may be unreadable to the user: then None."""
    if not os.path.exists(path):
        return 0
    r = subprocess.run(["du", "-sb", path], capture_output=True, text=True)
    if r.returncode != 0 or not r.stdout:
        return None
    return int(r.stdout.split()[0])


def human(n):
    if n is None:
        return "size unknown (needs root to read)"
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return ("%d %s" % (n, unit)) if unit == "B" else ("%.1f %s" % (n, unit))
        n /= 1024.0


def full_installed():
    """Full GBOS is here: its images in Waydroid's extra-images folder, or its GBOS-only services."""
    units = os.path.join(user_home(), ".config", "systemd", "user")
    return (os.path.exists(os.path.join(EXTRA_IMAGES, "system.img")) and not gbos_update.integration_env()) or \
        os.path.exists(os.path.join(units, "gb-appcast.service"))


def phonelink_installed():
    return os.path.isdir(os.path.join(user_home(), ".local", "share", "gbos", "phonehub"))


def system_parts():
    return [p for p, u in gbos_update.SYSTEM_UNITS.items() if os.path.exists("/etc/systemd/system/" + u)]


def waydroid_package():
    """The distro package that owns /usr/bin/waydroid and the command that removes it, or (None, None)."""
    if not os.path.exists("/usr/bin/waydroid"):
        return None, None
    if shutil.which("dpkg"):
        r = subprocess.run(["dpkg", "-S", "/usr/bin/waydroid"], capture_output=True, text=True)
        if r.returncode == 0:
            return r.stdout.split(":")[0], ["apt-get", "remove", "-y", r.stdout.split(":")[0]]
    if shutil.which("rpm"):
        r = subprocess.run(["rpm", "-qf", "/usr/bin/waydroid"], capture_output=True, text=True)
        if r.returncode == 0:
            return r.stdout.strip(), ["dnf", "remove", "-y", r.stdout.strip()]
    if shutil.which("pacman"):
        r = subprocess.run(["pacman", "-Qqo", "/usr/bin/waydroid"], capture_output=True, text=True)
        if r.returncode == 0:
            return r.stdout.strip(), ["pacman", "-R", "--noconfirm", r.stdout.strip()]
    return None, None


def folders():
    """The installer's own folders for stage 3: [(key, path, bytes)] of those that exist and are safe to delete."""
    cfg = gbos_update.config()
    home = os.path.realpath(user_home())
    out = []
    for key in ("downloads", "work", "backups", "addons"):
        p = cfg.get(key)
        if not p or not os.path.isdir(p):
            continue
        real = os.path.realpath(p)
        # only a real folder inside the home folder, never the home folder itself or anything above it
        if real == home or not real.startswith(home + os.sep) or os.path.islink(p):
            continue
        out.append((key, real, du(real)))
    return out


def status():
    data = waydroid_data()
    pkg, _ = waydroid_package()
    return {
        "full": full_installed(),
        "phonelink": phonelink_installed(),
        "extension": gbos_update.ext_installed(),
        "system": system_parts(),
        "gpu": os.path.exists(os.path.join(WAYDROID_LIB, "gbos-gpu.json")),
        "data": {"path": data, "exists": os.path.exists(data), "bytes": du(data)},
        "data_aside": [{"path": p, "bytes": du(p)} for p in data_set_aside()],
        "waydroid_package": pkg,
        "folders": [{"key": k, "path": p, "bytes": b} for k, p, b in folders()],
    }


# ---- the plan ------------------------------------------------------------------------------------------------------

def plan(stage, waydroid, data, phone):
    st = status()
    me = [sys.executable, os.path.join(HERE, "gbos-install.py"), "uninstall"]
    opts = ["--stage", str(stage), "--waydroid", waydroid or "none", "--data", data or "keep"] + (["--phone"] if phone else [])
    steps, said = [], []
    if st["full"]:
        steps.append({"id": "session_stop", "kind": "session_stop", "title": "Stop the GBOS session",
                      "argv": ["waydroid", "session", "stop"]})
        said.append("GBOS desktop: removed (its image, overlay, host tweaks and the container's LAN, Wi-Fi and "
                    "Bluetooth services)")
        said.append({"restore": "Waydroid: stock Android again (downloads about 1 GB), with the data set aside when "
                                "GBOS was installed",
                     "fresh": "Waydroid: stock Android again (downloads about 1 GB), starting empty",
                     "remove": "Waydroid: uninstalled (package and system folders)"}.get(waydroid, "Waydroid: left "
                                                                                          "uninitialised"))
        if st["data"]["exists"]:
            size = st["data"]["bytes"]
            said.append("GBOS's Android data%s: %s" % ((" (%s)" % human(size)) if size is not None else "",
                                                      "deleted" if data == "delete" else "set aside, renamed"))
    if stage >= 2:
        said.append("Phone link, its services and the GNOME extension: removed, with their settings and pairing")
        if phone:
            said.append("On the phone: GBOS Cast uninstalled, the helper stopped and Desktop windows switched off")
    if stage >= 3:
        for f in st["folders"]:
            said.append("Folder %s (%s): deleted" % (f["path"], human(f["bytes"])))
    steps.append({"id": "root", "root": True, "title": "Remove the system parts (asks for your password)",
                  "argv": me + ["root"] + opts})
    steps.append({"id": "user", "title": "Remove your own parts", "argv": me + ["user"] + opts})
    if stage == 1 and not st["full"]:
        said.insert(0, "This is already a phone-link-only install: stage 1 has nothing to remove")
    return {"stage": stage, "steps": steps, "summary": said, "status": st}


# ---- the root part -------------------------------------------------------------------------------------------------

def run(argv, check=False, **kw):
    say("$ " + " ".join(shlex.quote(a) for a in argv))
    r = subprocess.run(argv, **kw)
    if check and r.returncode:
        raise RuntimeError("failed (exit status %d): %s" % (r.returncode, " ".join(argv)))
    return r.returncode


def _set_data_aside(data, tag):
    if not os.path.exists(data):
        return
    keep = "%s.%s-%s" % (data, tag, time.strftime("%Y%m%d-%H%M%S"))
    os.rename(data, keep)
    say("Android data kept at: %s (delete it when you are sure you do not need it)" % keep)


def root_part(a):
    if os.geteuid() != 0:
        say("the root part needs root: sudo %s" % " ".join(sys.argv))
        return 1
    st = status()
    host = os.path.join(ROOT, "host", "install-host.sh")
    if st["full"]:
        say("== the GBOS desktop")
        run(["waydroid", "container", "stop"])
        # a container service out of file descriptors leaves lxc-start running: stop it directly (TROUBLESHOOTING.md)
        run(["lxc-stop", "-P", WAYDROID_LIB + "/lxc", "-n", "waydroid", "-k"], stderr=subprocess.DEVNULL)
        if st["gpu"]:
            run([os.path.join(ROOT, "gpu", "gbos-gpu"), "disable", "--purge"])
        parts = [p for p in st["system"] if p != "firewall"]        # the phone link uses the firewall
        if parts:
            run([host, "system"] + parts + ["--remove"])
        for f in UDEV_RULES:
            if os.path.exists(f):
                os.remove(f)
                say("removed " + f)
        run(["udevadm", "control", "--reload-rules"])
        # the Android data
        data = waydroid_data()
        if os.path.exists(data):
            if a.data == "delete":
                run(["rm", "-rf", "--one-file-system", data], check=True)
                say("deleted GBOS's Android data")
            else:
                _set_data_aside(data, "gbos")
        # GBOS's image and overlay
        for img in ("system.img", "vendor.img"):
            p = os.path.join(EXTRA_IMAGES, img)
            if os.path.exists(p):
                os.remove(p)
                say("removed " + p)
        for d in ("overlay", "overlay_rw", "overlay_work"):
            p = os.path.join(WAYDROID_LIB, d)
            if os.path.isdir(p):
                run(["rm", "-rf", "--one-file-system", p], check=True)
        if a.waydroid in ("restore", "fresh"):
            say("== stock Android in Waydroid (Waydroid downloads its own images, about 1 GB)")
            # Not the Android 16 images in the downloads folder: those are WayDroid-ATV builds, GBOS's donor parts.
            # An empty extra-images folder would still be preferred by waydroid init: take it away.
            for d in (EXTRA_IMAGES, os.path.dirname(EXTRA_IMAGES)):
                if os.path.isdir(d) and not os.listdir(d):
                    os.rmdir(d)
            run(["waydroid", "init", "-f", "-s", "VANILLA"], check=True)
            if a.waydroid == "restore":
                aside = data_set_aside()
                if aside:
                    data = waydroid_data()
                    if os.path.exists(data):            # waydroid init may have made an empty one
                        _set_data_aside(data, "empty")
                    os.rename(aside[0], data)
                    say("brought back the Android data from before GBOS: %s" % aside[0])
                else:
                    say("no Android data from before GBOS was found: stock Android starts empty")
        elif a.waydroid == "remove":
            say("== Waydroid itself")
            run(["systemctl", "disable", "--now", "waydroid-container"])
            _pkg, remove = waydroid_package()
            if remove:
                run(remove)
            else:
                say("Waydroid was not installed by the package manager here: remove it the way you installed it.")
            for p in (WAYDROID_LIB, os.path.dirname(EXTRA_IMAGES)):
                if os.path.isdir(p):
                    run(["rm", "-rf", "--one-file-system", p], check=True)
            if os.path.exists(MODULES_LOAD):
                os.remove(MODULES_LOAD)
                say("removed " + MODULES_LOAD)
            addon = "/lib/modules/%s/updates/gbos-netfilter" % os.uname().release
            if os.path.isdir(addon):
                shutil.rmtree(addon)
                run(["depmod", "-a"])
                say("removed the kernel add-ons " + addon)
    if a.stage >= 2:
        if "firewall" in st["system"]:
            say("== the phone link's firewall")
            run([host, "system", "firewall", "--remove"])
        if os.path.isdir("/etc/gbos"):              # the firewall's trusted networks (gb-network-trust writes them)
            shutil.rmtree("/etc/gbos")
            say("removed /etc/gbos (the trusted networks)")
    if a.stage >= 3:
        say("== the installer's folders")
        home = os.path.realpath(user_home())
        for key, path, size in folders():
            run(["rm", "-rf", "--one-file-system", path], check=True)
            say("deleted the %s folder %s (%s)" % (key, path, human(size)))
            # and the folder that held them (~/gbos by default) once it is empty; never the home folder itself
            parent = os.path.dirname(path)
            if parent != home and parent.startswith(home + os.sep) and os.path.isdir(parent) and not os.listdir(parent):
                os.rmdir(parent)
                say("removed the empty folder " + parent)
    # an empty extra-images folder (left by GBOS) would still be preferred by a later `waydroid init`
    for d in (EXTRA_IMAGES, os.path.dirname(EXTRA_IMAGES)):
        if os.path.isdir(d) and not os.listdir(d):
            os.rmdir(d)
            say("removed the empty folder " + d)
    run(["systemctl", "daemon-reload"])
    return 0


# ---- the user part -------------------------------------------------------------------------------------------------

def phone_cleanup():
    serial = gbos_update.find_phone() if shutil.which("adb") else None
    if not serial:
        say("The phone was not found over Wireless debugging: GBOS Cast stays on it (uninstall it there by hand, "
            "like any app).")
        return
    say("found the phone at %s" % serial)
    sh = ["adb", "-s", serial, "shell"]
    run(sh + ["pkill", "-f", "gb-touch.jar"], stderr=subprocess.DEVNULL)
    run(sh + ["rm", "-f", "/data/local/tmp/gb-touch.jar", "/data/local/tmp/gb-phone-agent.sh"])
    # phone setup switched these on for windows on the Phone Desktop; back to Android's default
    for key in ("enable_freeform_support", "force_desktop_mode_on_external_displays"):
        run(sh + ["settings", "put", "global", key, "0"])
    run(["adb", "-s", serial, "uninstall", PHONE_PKG])


def _drop_favourites(prefixes):
    r = subprocess.run(["gsettings", "get", "org.gnome.shell", "favorite-apps"], capture_output=True, text=True)
    if r.returncode:
        return
    favs = re.findall(r"'([^']+)'", r.stdout)
    keep = [f for f in favs if not f.startswith(prefixes)]
    if keep != favs:
        subprocess.run(["gsettings", "set", "org.gnome.shell", "favorite-apps",
                        "[%s]" % ", ".join("'%s'" % f for f in keep)])


def user_part(a):
    if os.geteuid() == 0:
        say("the user part runs as your normal user")
        return 1
    st = status()
    host = os.path.join(ROOT, "host", "install-host.sh")
    apps = os.path.join(user_home(), ".local", "share", "applications")
    cfg = gbos_update.config()
    if st["full"] or a.stage == 1:
        # GBOS's Android apps in the app grid (Waydroid writes them; a stock Waydroid writes its own again)
        for f in glob.glob(os.path.join(apps, "waydroid.*.desktop")):
            os.remove(f)
        _drop_favourites(("waydroid.",))
        if a.stage == 1 and st["phonelink"]:
            say("== the phone link, without GBOS")
            run([host, "phonehub", "--remove"])
            run([host, "integration", "--work", cfg["work"]], check=True)
        gbos_update.save_mode("gnome")
    if a.stage >= 2:
        if a.phone:
            say("== the phone")
            phone_cleanup()
        say("== the phone link and the GNOME extension")
        run([host, "phonehub", "--remove"])
        if st["extension"]:
            run([host, "gnome-extension", "--remove"])
        for pat in ("com.gbos.offstage.*.desktop", "gbos-continue.desktop", gbos_update.APP_ID + ".desktop"):
            for f in glob.glob(os.path.join(apps, pat)):
                os.remove(f)
        icon = os.path.join(user_home(), ".local", "share", "icons", "hicolor", "scalable", "apps",
                            gbos_update.APP_ID + ".svg")
        if os.path.exists(icon):
            os.remove(icon)
        _drop_favourites(("com.gbos.", "gbos-"))
        runtime = os.path.join(os.environ.get("XDG_RUNTIME_DIR") or "/run/user/%d" % os.getuid(), "gbos")
        for d in (os.path.join(user_home(), ".local", "share", "gbos"), os.path.join(user_home(), ".cache", "gbos"),
                  runtime):
            if os.path.isdir(d):
                shutil.rmtree(d)
                say("removed " + d)
        # settings and pairing last: the steps above read the installer's settings
        conf = gbos_update.CONF_DIR
        if os.path.isdir(conf):
            shutil.rmtree(conf)
            say("removed " + conf + " (settings, the phone pairing and its keys)")
    say("")
    say("Done: %s." % STAGES[a.stage].lower())
    return 0


# ---- entry ---------------------------------------------------------------------------------------------------------

def _args(argv):
    ap = argparse.ArgumentParser(prog="gbos-install.py uninstall")
    ap.add_argument("action", choices=["status", "plan", "run", "root", "user"])
    ap.add_argument("stage_pos", nargs="?", type=int, choices=[1, 2, 3])
    ap.add_argument("--stage", type=int, choices=[1, 2, 3])
    ap.add_argument("--waydroid", choices=["restore", "fresh", "remove", "none"], default="none")
    ap.add_argument("--data", choices=["keep", "delete"], default="keep")
    ap.add_argument("--phone", action="store_true")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--yes", action="store_true")
    a = ap.parse_args(argv)
    a.stage = a.stage or a.stage_pos
    return a


def main(argv):
    a = _args(argv)
    if a.action == "status":
        st = status()
        if a.json:
            print(json.dumps(st))
            return 0
        say("Full GBOS: %s" % ("installed" if st["full"] else "not installed"))
        say("Phone link: %s; GNOME extension: %s" % ("installed" if st["phonelink"] else "not installed",
                                                     "installed" if st["extension"] else "not installed"))
        if st["data"]["exists"]:
            say("GBOS's Android data: %s" % human(st["data"]["bytes"]))
        for d in st["data_aside"]:
            say("Android data from before GBOS: %s (%s)" % (d["path"], human(d["bytes"])))
        for f in st["folders"]:
            say("Folder %s: %s" % (f["path"], human(f["bytes"])))
        return 0
    if not a.stage:
        say("name a stage: 1 (back to the phone link), 2 (remove the phone link too), 3 (also delete downloads and "
            "builds)")
        return 2
    if a.stage >= 1 and full_installed() and a.waydroid == "none" and a.action in ("plan", "run"):
        say("on a full install, choose what Waydroid becomes: --waydroid restore, fresh or remove")
        return 2
    if a.action == "plan":
        p = plan(a.stage, a.waydroid, a.data, a.phone)
        if a.json:
            print(json.dumps(p))
        else:
            say("Stage %d: %s" % (a.stage, STAGES[a.stage]))
            for s in p["summary"]:
                say("  - " + s)
        return 0
    if a.action == "root":
        return root_part(a)
    if a.action == "user":
        return user_part(a)
    # run: both parts, after a confirmation
    p = plan(a.stage, a.waydroid, a.data, a.phone)
    say("Stage %d: %s" % (a.stage, STAGES[a.stage]))
    for s in p["summary"]:
        say("  - " + s)
    if not a.yes:
        say("Nothing was changed. Add --yes to do this.")
        return 2
    if p["status"]["full"]:
        run(["waydroid", "session", "stop"])
    opts = ["--stage", str(a.stage), "--waydroid", a.waydroid, "--data", a.data] + (["--phone"] if a.phone else [])
    rc = run(["sudo", sys.executable, os.path.join(HERE, "gbos-install.py"), "uninstall", "root"] + opts)
    if rc:
        say("the system part failed (see above): nothing of your own was removed yet; fix it and run this again")
        return rc
    return user_part(a)
