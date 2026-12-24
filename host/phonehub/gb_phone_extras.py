"""Phone battery and Do Not Disturb for the Linux desktop, talking to the phone helper (gb-touch) directly over its
TLS control channel.

Runs inside gb-phone-bridge (it already has the GLib main loop and knows when the phone is connected), so it works
with GBOS shut down, like the notifications:

* Battery: polled once a minute while the phone is connected (every 2 minutes while this PC is locked); written to $GB_RUN/gb-phone-battery ("82 charging" /
  "15 discharging") for the GNOME extension and link daemon, and a GNOME notification when it drops to
  GB_LOW_BATTERY % (default 15) while not charging, once per discharge.
* Bluetooth devices: the battery of whatever is connected to the phone (watch, earbuds...), and of Fast Pair earbuds
  whose case is near it, open (helper v60) or closed (v61), polled every 30 s and whenever the Phone Hub menu opens,
  not while this PC is locked, and written as JSON to $GB_RUN/gb-phone-devices for the battery panel in that menu
  (helper v59 "btdevices").
* Do Not Disturb sync (the "Sync Do Not Disturb" switch in the Phone Hub menu, i.e. no ~/.config/gbos/dnd-sync-off;
  GB_DND_SYNC=0 turns it off for good): GNOME's Do Not Disturb (org.gnome.desktop.notifications
  show-banners = false) and the phone's (zen mode) follow each other. Whichever side changed since the last sync wins.
* Lock when the phone leaves (opt-in, GB_LOCK_AWAY_MIN=N): lock the GNOME session once the phone has been gone for N
  minutes, once per absence. It never unlocks anything.

Needs phone helper v17 (battery / dnd verbs); an older helper simply doesn't answer and this backs off.
"""
import json
import os
import subprocess
import threading
import time

import gbos_env
import gbos_files_tls
from gi.repository import Gio, GLib

LOW = int(os.environ.get("GB_LOW_BATTERY", "15"))
DND_SYNC = os.environ.get("GB_DND_SYNC", "1") != "0"
DND_SYNC_OFF_FLAG = os.path.join(os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config"), "gbos",
                                 "dnd-sync-off")


def dnd_sync_on():
    """GB_DND_SYNC=0 in the environment, or the menu switch off (flag file), disables it; checked live."""
    return DND_SYNC and not os.path.exists(DND_SYNC_OFF_FLAG)
try:
    LOCK_AWAY_S = max(0, int(os.environ.get("GB_LOCK_AWAY_MIN", "0"))) * 60
except ValueError:
    LOCK_AWAY_S = 0
BATTERY_FILE = gbos_env.run_path("gb-phone-battery")
DEVICES_FILE = gbos_env.run_path("gb-phone-devices")


def helper(ip, cmd, timeout=3.0):
    """One request to the phone helper; its one-line answer, or '' (unreachable / older helper)."""
    try:
        token = open(os.path.join(gbos_env.STATE, "agent-token")).read().strip()
    except OSError:
        return ""
    if not ip or not token:
        return ""
    return (gbos_files_tls.control_line.ask(ip, token, [cmd], timeout) or [""])[0]


def _kv(line):
    return dict(p.split("=", 1) for p in line.split()[1:] if "=" in p)


class PhoneExtras:
    def __init__(self, phone_ip, log, locked=lambda: False):
        """phone_ip(): the connected phone's address, or None; log(str); locked(): this PC's screen is locked."""
        self.locked = locked
        self._now = threading.Event()   # ask everything now
        self.phone_ip = phone_ip
        self.log = log
        self.low_warned = False
        self.unsupported_until = 0.0
        self.devices_unsupported_until = 0.0
        self.gnome = Gio.Settings.new("org.gnome.desktop.notifications") if DND_SYNC else None
        self.synced_dnd = None          # the value both sides had at the last sync (None = not synced yet)
        if self.gnome is not None:
            self.gnome.connect("changed::show-banners", self._gnome_dnd_changed)

    def start(self):
        threading.Thread(target=self._loop, name="gb-phone-extras", daemon=True).start()

    def refresh(self):
        """Ask the phone everything now: the Phone Hub menu opened, or this PC was unlocked."""
        self._now.set()

    # ---- GNOME side (main loop)
    def _gnome_dnd(self):
        return not self.gnome.get_boolean("show-banners")

    def _gnome_dnd_changed(self, _settings, _key):
        if not dnd_sync_on():
            return
        on = self._gnome_dnd()
        if on == self.synced_dnd:
            return                      # our own change coming back
        ip = self.phone_ip()
        if not ip:
            return
        threading.Thread(target=self._set_phone_dnd, args=(ip, on), daemon=True).start()

    def _set_phone_dnd(self, ip, on):
        rep = helper(ip, "dnd " + ("on" if on else "off"))
        if rep.startswith("dnd "):
            self.synced_dnd = on
            self.log(f"Do Not Disturb {'on' if on else 'off'} on the phone (from GNOME)")

    def _set_gnome_dnd(self, on):
        self.synced_dnd = on
        if self._gnome_dnd() == on:
            return False
        self.gnome.set_boolean("show-banners", not on)
        self.log(f"Do Not Disturb {'on' if on else 'off'} in GNOME (from the phone)")
        return False

    # ---- poll loop (worker thread)
    def _loop(self):
        last_battery = last_dnd = last_devices = 0.0
        seen = time.time()          # treat start-up as "just seen", so a laptop booted without the phone isn't locked
        locked_for_absence = False
        while True:
            if self._now.wait(10):
                self._now.clear()
                last_battery = last_dnd = last_devices = 0.0
            ip = self.phone_ip()
            if not ip:
                self.synced_dnd = None              # resync from scratch on the next connection
                if LOCK_AWAY_S and not locked_for_absence and time.time() - seen >= LOCK_AWAY_S:
                    locked_for_absence = True
                    self.log(f"phone gone for {LOCK_AWAY_S // 60} min: locking the screen")
                    subprocess.run(["loginctl", "lock-session"], capture_output=True)
                continue
            seen = time.time()
            locked_for_absence = False
            if time.time() < self.unsupported_until:
                continue
            locked = self.locked()
            if time.time() - last_battery >= (120 if locked else 60):
                last_battery = time.time()
                if not self._battery(ip):
                    self.unsupported_until = time.time() + 600
                    continue
            if not locked and time.time() - last_devices >= 30 and time.time() >= self.devices_unsupported_until:
                last_devices = time.time()
                if not self._devices(ip):
                    self.devices_unsupported_until = time.time() + 600     # a helper older than v59 never answers
            if self.gnome is not None and time.time() - last_dnd >= (120 if locked else 30):
                last_dnd = time.time()
                if dnd_sync_on():
                    self._dnd_poll(ip)
                else:
                    self.synced_dnd = None          # switched back on later: resync from scratch

    def _battery(self, ip):
        rep = helper(ip, "battery")
        if not rep.startswith("battery "):
            return False
        kv = _kv(rep)
        try:
            level = int(kv.get("level", "-1"))
        except ValueError:
            level = -1
        charging = kv.get("charging") == "true"
        if level < 0:
            return True
        try:
            tmp = BATTERY_FILE + ".tmp"
            with open(tmp, "w") as f:
                f.write(f"{level} {'charging' if charging else 'discharging'}\n")
            os.replace(tmp, BATTERY_FILE)
        except OSError:
            pass
        if charging or level > LOW + 5:
            self.low_warned = False
        elif level <= LOW and not self.low_warned:
            self.low_warned = True
            subprocess.run(["notify-send", "-a", "Phone", "-i", "battery-caution-symbolic", "-u", "critical",
                            "Phone battery low", f"Your phone is at {level}%."], capture_output=True)
            self.log(f"phone battery low: {level}%")
        return True

    def _devices(self, ip):
        rep = helper(ip, "btdevices")
        if not rep.startswith("btdevices "):
            return False
        try:
            devices = json.loads(rep.split(" ", 1)[1])
            if not isinstance(devices, list):
                return True
            tmp = DEVICES_FILE + ".tmp"
            with open(tmp, "w") as f:
                json.dump(devices, f)
            os.replace(tmp, DEVICES_FILE)
        except (ValueError, OSError):
            pass
        return True

    def _dnd_poll(self, ip):
        rep = helper(ip, "dnd status")
        if not rep.startswith("dnd "):
            return
        phone = rep.split()[1] == "on"
        if self.synced_dnd is None:
            # First sync after a (re)connection: the phone's state wins only if GNOME's is the default (off); a
            # GNOME DND you set while the phone was away is pushed to the phone instead.
            gnome = self._gnome_dnd()
            if gnome and not phone:
                self._set_phone_dnd(ip, True)
            else:
                GLib.idle_add(self._set_gnome_dnd, phone)
        elif phone != self.synced_dnd:
            GLib.idle_add(self._set_gnome_dnd, phone)
