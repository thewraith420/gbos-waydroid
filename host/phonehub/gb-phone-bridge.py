#!/usr/bin/env python3
"""gb-phone-bridge.py: the phone's notifications as native GNOME notifications, kept in sync both ways.

The GBOS Cast app (NotifListener + PhoneBridge.java) dials this on TCP 8093 and streams JSON lines:

  phone -> laptop                                   laptop -> phone
  {"t":"hello","v":1,"dev":"Pixel 7"}               {"t":"dismiss","key":K}     user closed it in GNOME
  {"t":"icon","pkg":P,"png":base64}                 {"t":"reply","key":K,"text":S}
  {"t":"snapshot","keys":[K,...]}  (after connect)  {"t":"hb"}
  {"t":"notif","key":K,"pkg":P,"app":L,"title":T,"text":B,"reply":bool,"silent":bool,"ongoing":bool}
  {"t":"removed","key":K}
  {"t":"hb"}

Handshake: the phone first sends "GBPHONE1 <token>\\n" (the token the other phone->laptop channels use) and gets "OK\\n".

Behaviour (chosen 2026-11-29):
  * every notification is shown unless its package is in ~/.config/gbos/notification-blocklist (one per line, # comments);
  * clearing one anywhere clears it everywhere: GNOME dismiss -> phone cancels it (which also clears GBOS's mirror);
    phone removal -> closed here;
  * clicking one opens it Offstage (link daemon OPEN_NOTIF); "Reply" asks for text and sends it to the app's reply action;
  * the phone's quiet levels are kept: a silent phone notification goes to the tray without a banner (low urgency).
"""
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "lib"))
import gbos_env  # noqa: E402
import gbos_files_tls  # noqa: E402  TLS for what the phone sends us
import gb_phone_extras  # noqa: E402  phone battery + Do Not Disturb sync
import gb_phone_media  # noqa: E402  phone now-playing as an MPRIS player
import base64
import ipaddress
import json
import os
import signal
import socket
import subprocess
import threading
import time

import gi
gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

PORT = int(os.environ.get("GB_PHONE_BRIDGE_PORT", "8093"))
TOKEN = os.environ.get("GB_PHONE_TOKEN", "gbos-cast-v1")     # = CaptureService.INPUT_TOKEN on the phone
LINK_DAEMON = ("127.0.0.1", 8092)
BLOCKLIST = os.path.expanduser("~/.config/gbos/notification-blocklist")
NOTIF_SYNC_OFF = os.path.expanduser("~/.config/gbos/notif-sync-off")
ACTIVE_IDS_FILE = gbos_env.run_path("gb-phone-bridge-notifs.json")
ICON_DIR = os.path.join(gbos_env.STATE, "phone-icons")
PHONE_SILENT_S = 10          # no heartbeat for this long = phone gone (its notifications stay until it says otherwise)

NOTIF_BUS, NOTIF_PATH, NOTIF_IFACE = "org.freedesktop.Notifications", "/org/freedesktop/Notifications", \
    "org.freedesktop.Notifications"
REASON_DISMISSED = 2         # NotificationClosed reason: closed by the user


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}][phone-bridge] {msg}", flush=True)


def private_peer(ip):
    try:
        a = ipaddress.ip_address(ip)
        return a.is_private or a.is_loopback
    except ValueError:
        return False


class Blocklist:
    def __init__(self, path):
        self.path, self.mtime, self.pkgs = path, None, set()
        if not os.path.exists(path):
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write("# Phone apps whose notifications are NOT shown on this laptop. One package name per line.\n"
                        "# GBOS Cast's own \"casting\" status notification:\n"
                        "com.gbos.cast\n")

    def blocked(self, pkg):
        try:
            m = os.path.getmtime(self.path)
            if m != self.mtime:
                self.mtime = m
                with open(self.path) as f:
                    self.pkgs = {ln.split("#", 1)[0].strip() for ln in f} - {""}
        except OSError:
            self.pkgs = set()
        return pkg in self.pkgs


class Bridge:
    def __init__(self):
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.block = Blocklist(BLOCKLIST)
        self.lock = threading.Lock()
        self.send_lock = threading.Lock()
        self.by_key = {}          # phone key -> {"id": GNOME id, "sig": content signature, "pkg": pkg}
        self.by_id = {}           # GNOME id -> phone key
        self.last_notifs = {}     # phone key -> last notif payload (for instant replay when sync resumes)
        self.closing = set()      # GNOME ids we close ourselves (their NotificationClosed must not echo back)
        # GNOME ids the user clicked: GNOME follows ActionInvoked with NotificationClosed(reason=dismissed), and taking
        # that as "cleared" cancelled the phone's notification before the open arrived, so the app opened at its home
        # screen instead of the notification's own screen (MEASURED 2026-11-29 21:26: cancel 0.84 s ahead of the open).
        self.activated = set()
        self.notif_enabled = not os.path.exists(NOTIF_SYNC_OFF)
        self.conn = None          # the phone's socket
        self.peer = None          # and its address
        self.media = gb_phone_media.PhoneMedia(
            self.bus, self.send, log, playing_file=gbos_env.run_path("gb-phone-media-playing")
        )
        self.extras = gb_phone_extras.PhoneExtras(self.phone_ip, log)
        self.extras.start()
        os.makedirs(ICON_DIR, exist_ok=True)
        self.bus.signal_subscribe(NOTIF_BUS, NOTIF_IFACE, "ActionInvoked", NOTIF_PATH, None,
                                  Gio.DBusSignalFlags.NONE, self._on_action)
        self.bus.signal_subscribe(NOTIF_BUS, NOTIF_IFACE, "NotificationClosed", NOTIF_PATH, None,
                                  Gio.DBusSignalFlags.NONE, self._on_closed)
        self._cleanup_persisted_ids()
        GLib.timeout_add_seconds(1, self._poll_notif_toggle)

    # ---- to the phone
    def send(self, obj):
        # One writer at a time: the heartbeat thread and the main loop (dismiss / reply) both send, and two concurrent
        # sendall() calls on one socket can interleave their bytes.
        data = (json.dumps(obj) + "\n").encode()
        with self.lock:
            c = self.conn
        if c is None:
            return False
        with self.send_lock:
            try:
                c.sendall(data)
                return True
            except OSError:
                return False

    # ---- GNOME notifications
    def _notify(self, n, replaces_id):
        pkg = n.get("pkg", "")
        icon = os.path.join(ICON_DIR, pkg + ".png")
        actions = ["default", "Open"]
        if n.get("reply"):
            actions += ["reply", "Reply"]
        # Resident: clicking keeps it in the panel (GNOME otherwise deletes a clicked notification, so one clicked while
        # GBOS was off was simply lost). The phone removes it once it is really opened, and remove() mirrors that.
        hints = {"urgency": GLib.Variant("y", 0 if n.get("silent") else 1), "resident": GLib.Variant("b", True)}
        if os.path.exists(icon):
            hints["image-path"] = GLib.Variant("s", "file://" + icon)
        if n.get("silent") or n.get("ongoing"):
            hints["suppress-sound"] = GLib.Variant("b", True)
        res = self.bus.call_sync(
            NOTIF_BUS, NOTIF_PATH, NOTIF_IFACE, "Notify",
            GLib.Variant("(susssasa{sv}i)", (n.get("app") or pkg, replaces_id, icon if os.path.exists(icon) else "",
                                             n.get("title") or "", n.get("text") or "", actions, hints, -1)),
            GLib.VariantType("(u)"), Gio.DBusCallFlags.NONE, 5000, None)
        return res.unpack()[0]

    def _close(self, nid):
        self.closing.add(nid)
        try:
            self.bus.call_sync(NOTIF_BUS, NOTIF_PATH, NOTIF_IFACE, "CloseNotification", GLib.Variant("(u)", (nid,)),
                               None, Gio.DBusCallFlags.NONE, 5000, None)
        except GLib.Error:
            pass

    def _save_active_ids(self):
        try:
            tmp = ACTIVE_IDS_FILE + ".tmp"
            with open(tmp, "w") as f:
                json.dump(sorted(self.by_id.keys()), f)
            os.replace(tmp, ACTIVE_IDS_FILE)
        except OSError:
            pass

    def _cleanup_persisted_ids(self):
        try:
            with open(ACTIVE_IDS_FILE) as f:
                ids = json.load(f)
        except (OSError, ValueError):
            return
        if isinstance(ids, list):
            for nid in ids:
                if isinstance(nid, int) and nid > 0:
                    self._close(nid)
        self._save_active_ids()

    def close_all(self):
        nids = list(self.by_id.keys())
        self.by_key.clear()
        self.by_id.clear()
        self.activated.clear()
        for nid in nids:
            self._close(nid)
        self._save_active_ids()

    def _poll_notif_toggle(self):
        enabled = not os.path.exists(NOTIF_SYNC_OFF)
        if enabled != self.notif_enabled:
            self.notif_enabled = enabled
            if not enabled:
                log("notification sync paused (flag file)")
                self.close_all()
            else:
                log("notification sync resumed")
                for n in list(self.last_notifs.values()):
                    self.show(n)
        return True

    def show(self, n):
        key, pkg = n.get("key"), n.get("pkg", "")
        if key:
            self.last_notifs[key] = n
        if not self.notif_enabled or not key or self.block.blocked(pkg):
            return
        sig = (n.get("title"), n.get("text"), n.get("reply"), n.get("silent"))
        cur = self.by_key.get(key)
        if cur and cur["sig"] == sig:
            return                                   # unchanged (snapshot replay, ongoing refresh): no new banner
        nid = self._notify(n, cur["id"] if cur else 0)
        self.by_key[key] = {"id": nid, "sig": sig, "pkg": pkg}
        self.by_id[nid] = key
        self._save_active_ids()
        log(f"notif: {pkg} (id={nid})")

    def remove(self, key):
        self.last_notifs.pop(key, None)
        cur = self.by_key.pop(key, None)
        if cur:
            self.activated.discard(cur["id"])
            self.by_id.pop(cur["id"], None)
            self._close(cur["id"])
            self._save_active_ids()
            log(f"removed: {cur['pkg']} (id={cur['id']})")

    def reconcile(self, keys):
        """After a reconnect: anything we still show that the phone no longer has was cleared while we were apart."""
        keep = set(keys)
        log(f"snapshot: {len(keys)} active")
        for k in [k for k in self.last_notifs if k not in keep]:
            self.last_notifs.pop(k, None)
        for k in [k for k in self.by_key if k not in keep]:
            self.remove(k)

    def _on_action(self, _c, _s, _p, _i, _sig, params):
        nid, action = params.unpack()
        key = self.by_id.get(nid)
        if key is None:
            return
        pkg = self.by_key.get(key, {}).get("pkg", "")
        self.activated.add(nid)
        if action == "default":
            threading.Thread(target=self._open_or_prompt, args=(pkg, key), daemon=True).start()
        elif action == "reply":
            threading.Thread(target=self._ask_reply, args=(key,), daemon=True).start()

    def _open_or_prompt(self, pkg, key):
        """A clicked phone notification: open it in App Cast or native Direct Offstage; ask to boot GBOS only if needed."""
        if gbos_running():
            open_offstage(pkg, key)
            return
        if try_open_direct(pkg, key):
            return
        if gbos_env.integration_only():
            _notify_info("Could not open it on this PC",
                         "The phone did not answer. Check that USB debugging is on, press Re-arm in GBOS Cast, then click again.")
            return
        if _boot_lock.locked():
            return                     # already booting for an earlier click
        try:
            r = subprocess.run([os.path.join(os.path.dirname(os.path.abspath(__file__)), "gb-boot-prompt")],
                               capture_output=True, timeout=600)
        except (OSError, subprocess.SubprocessError) as e:
            log(f"could not ask about booting GBOS: {e}")
            return
        if r.returncode == 0:
            boot_and_open(pkg, key)

    def _on_closed(self, _c, _s, _p, _i, _sig, params):
        nid, reason = params.unpack()
        if nid in self.closing:
            self.closing.discard(nid)
            return
        key = self.by_id.pop(nid, None)
        if key is None:
            return
        self.by_key.pop(key, None)
        self._save_active_ids()
        if nid in self.activated:      # clicked, not cleared: the phone clears it itself once it's opened
            self.activated.discard(nid)
            return
        if reason == REASON_DISMISSED:
            self.send({"t": "dismiss", "key": key})   # cleared here -> cleared on the phone (and GBOS's mirror)

    def _ask_reply(self, key):
        title = "Reply"
        try:
            r = subprocess.run(["zenity", "--entry", "--title", title, "--text", "Reply from this laptop:",
                                "--ok-label", "Send"], capture_output=True, text=True, timeout=600)
        except Exception as e:
            log(f"reply box failed: {e}")
            return
        text = r.stdout.strip()
        if r.returncode == 0 and text:
            ok = self.send({"t": "reply", "key": key, "text": text})
            log(f"reply {'sent' if ok else 'NOT sent (phone not connected)'}")

    def phone_ip(self):
        """The connected phone's address, or None. (Not asked of the socket: self.conn is accept_link's local end.)"""
        return self.peer if self.conn is not None else None

    # ---- phone connection
    def serve(self, conn, addr):
        ip = addr[0]
        if not private_peer(ip):
            conn.close()
            return
        try:
            conn = gbos_files_tls.accept_link(conn)
        except OSError as e:
            log(f"refused {ip}: {e}")
            return
        conn.settimeout(PHONE_SILENT_S)
        f = conn.makefile("rb")
        try:
            if f.readline(256).decode("utf-8", "replace").strip() != f"GBPHONE1 {TOKEN}":
                log(f"refused {ip}: bad handshake")
                return
            if not gbos_env.trusted_phone(ip):
                # The handshake's password is shared and public: without this, anything on the network could post
                # notifications on the desktop and receive the replies typed to them.
                log(f"refused {ip}: not our phone")
                return
            conn.sendall(b"OK\n")
            with self.lock:
                old, self.conn = self.conn, conn
                self.peer = ip
            if old is not None:
                try:
                    old.close()
                except OSError:
                    pass
            log(f"phone connected from {ip}")
            threading.Thread(target=self._record_phone_ip, args=(ip,), daemon=True).start()
            threading.Thread(target=self._heartbeat, args=(conn,), daemon=True).start()
            for raw in f:
                try:
                    m = json.loads(raw)
                except ValueError:
                    continue
                t = m.get("t")
                if t == "notif":
                    GLib.idle_add(self._main, self.show, m)
                elif t == "removed":
                    GLib.idle_add(self._main, self.remove, m.get("key"))
                elif t == "snapshot":
                    GLib.idle_add(self._main, self.reconcile, m.get("keys") or [])
                elif t == "icon":
                    self._save_icon(m.get("pkg", ""), m.get("png", ""))
                elif t == "media":
                    GLib.idle_add(self._main, self.media.update, m)
                elif t == "hello":
                    log(f"phone says hello: {m.get('dev', '?')} v{m.get('v')}")
                    if m.get("dev"):
                        self.media.identity = str(m["dev"])[:40]
        except (OSError, socket.timeout) as e:
            log(f"phone link ended: {type(e).__name__}")
        finally:
            with self.lock:
                gone = self.conn is conn
                if gone:
                    self.conn = None
            if gone:
                GLib.idle_add(lambda: (self.media.clear(), False)[1])
            try:
                conn.close()
            except OSError:
                pass

    @staticmethod
    def _record_phone_ip(ip):
        if gbos_env.record_phone_ip(ip, verify_helper=True):
            log(f"phone IP updated -> {ip}")

    @staticmethod
    def _main(fn, arg):
        try:
            fn(arg)
        except Exception as e:
            log(f"{fn.__name__} failed: {e}")
        return False

    def _heartbeat(self, conn):
        while True:
            time.sleep(2)
            with self.lock:
                if self.conn is not conn:
                    return
            if not self.send({"t": "hb"}):
                return

    @staticmethod
    def _save_icon(pkg, b64):
        if not pkg or not b64 or "/" in pkg:
            return
        try:
            tmp = os.path.join(ICON_DIR, pkg + ".png.tmp")
            with open(tmp, "wb") as f:
                f.write(base64.b64decode(b64))
            os.replace(tmp, os.path.join(ICON_DIR, pkg + ".png"))
        except (OSError, ValueError):
            pass


_boot_lock = threading.Lock()      # one GBOS boot at a time


def gbos_running():
    if gbos_env.integration_only():
        return False                   # GNOME Integration install: there is no GBOS here
    try:
        r = subprocess.run(["waydroid", "status"], capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.SubprocessError):
        return True                    # can't tell: try the normal open rather than prompting wrongly
    return "RUNNING" in r.stdout.split("Session:", 1)[-1].split("\n", 1)[0]


def _notify_info(summary, body):
    subprocess.run(["notify-send", "-a", "GBOS", "-i", "phone-symbolic", summary, body], capture_output=True)


def _wait_for_cast_ready(log_offset, timeout=360):
    """True once the App Cast supervisor has attached after this boot and the Cross-Device link is up."""
    sup = gbos_env.run_path("gb-appcast-supervisor.log")
    cds = gbos_env.run_path("gb-cds-state")
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        time.sleep(3)
        try:
            with open(sup, "rb") as f:
                f.seek(log_offset if os.path.getsize(sup) >= log_offset else 0)
                attached = b"attached to ambient" in f.read()
            linked = open(cds).read().startswith("connected")
        except OSError:
            continue
        if attached and linked:
            return True
    return False


def boot_and_open(pkg, key):
    """Boot GBOS in the background, then open the clicked notification once App Cast is attached."""
    if not _boot_lock.acquire(blocking=False):
        return
    try:
        sup = gbos_env.run_path("gb-appcast-supervisor.log")
        offset = os.path.getsize(sup) if os.path.exists(sup) else 0
        log("GBOS was off: booting it for a notification click")
        subprocess.Popen(["setsid", "-f", "waydroid", "session", "start"], stdin=subprocess.DEVNULL,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        _notify_info("Starting GBOS", "The notification will open when GBOS is ready (about a minute).")
        if _wait_for_cast_ready(offset):
            time.sleep(3)              # let the session finish wiring its hooks
            open_offstage(pkg, key)
        else:
            log("GBOS did not become ready in time; notification not opened")
            _notify_info("GBOS is taking a while", "Click the notification again once GBOS is up.")
    except (OSError, subprocess.SubprocessError) as e:
        log(f"boot-and-open failed: {e}")
    finally:
        _boot_lock.release()


def try_open_direct(pkg, key=None):
    """Open `pkg` (or its notification deep link when `key` is set) directly in native Offstage; True if opened."""
    if not pkg:
        return False
    try:
        with socket.create_connection(LINK_DAEMON, timeout=5) as s:
            if key:
                b64 = base64.b64encode(key.encode("utf-8")).decode("ascii")
                s.sendall(f"OPEN_NOTIF {pkg} {b64}\n".encode())
            else:
                s.sendall(f"OPEN_APP {pkg}\n".encode())
            rep = s.recv(512).decode("utf-8", "replace").strip()
            return json.loads(rep).get("status") == "opened"
    except (OSError, ValueError):
        return False


def open_offstage(pkg, key):
    """Ask the link daemon to open this notification in a cast window (Offstage on the phone)."""
    try:
        with socket.create_connection(LINK_DAEMON, timeout=5) as s:
            s.sendall(f"OPEN_NOTIF {pkg} {base64.b64encode(key.encode()).decode()}\n".encode())
            s.recv(256)
    except OSError as e:
        log(f"open failed: {e}")


def main():
    bridge = Bridge()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    srv.listen(2)
    log(f"listening on :{PORT} (blocklist {BLOCKLIST})")

    def accept_loop():
        while True:
            c, a = srv.accept()
            threading.Thread(target=bridge.serve, args=(c, a), daemon=True).start()

    threading.Thread(target=accept_loop, daemon=True).start()
    loop = GLib.MainLoop()

    def _on_stop():
        log("stopping: closing active mirrored notifications")
        bridge.close_all()
        loop.quit()
        return GLib.SOURCE_REMOVE

    for sig in (signal.SIGTERM, signal.SIGINT):
        GLib.unix_signal_add(GLib.PRIORITY_HIGH, sig, _on_stop)
    loop.run()


if __name__ == "__main__":
    main()
