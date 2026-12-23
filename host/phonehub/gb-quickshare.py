#!/usr/bin/env python3
"""gb-quickshare: receive files on this PC with Android's Quick Share, without another app.

While it runs (and is switched on), this PC shows up in the Quick Share list of Android phones and Windows PCs on the
same network, as a laptop with this PC's name. A transfer pops up a notification with the 4-digit code the phone shows
too, and Accept / Decline; accepted files go to your Downloads folder. Wi-Fi LAN only, like other Linux Quick Share apps:
both devices on the same network, one that lets devices see each other.

    gb-quickshare.py run        the service (gb-quickshare.service runs this)
    gb-quickshare.py status     whether it would be visible now, and why

Off switch: ~/.config/gbos/quickshare-off (the extension's settings write it); the service notices within seconds.
With the GBOS firewall installed (/etc/gbos/trusted-networks), it is visible only on networks you trust, the same rule
as the phone link's ports. The protocol itself is in lib/gb_quickshare.py. Needs python3-cryptography.

Logs say what happened, never who sent what: no device names and no file names (they can be personal).
"""
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import gb_quickshare as qs  # noqa: E402

PORT = int(os.environ.get("GB_QS_PORT", "8102"))
OFF_FLAG = os.path.join(os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config"), "gbos", "quickshare-off")
TRUSTED = os.environ.get("GB_FIREWALL_TRUSTED", "/etc/gbos/trusted-networks")
CHECK_SECONDS = 5
MAX_CONNECTIONS = 4
ASK_SECONDS = 60                # Android gives up waiting for the answer after about a minute too
KEEP_ALIVE_SECONDS = 10
READ_TIMEOUT = 40               # the sender's keep-alives come every 10 s
NOTIFY_APP = "Quick Share"


def log(msg):
    print("[gb-quickshare] %s" % msg, flush=True)


# ---------------------------------------------------------------------------------------------------- settings

def _cached(seconds):
    """Remember a function's result for `seconds` (it runs a program; the service asks every few seconds)."""
    def wrap(fn):
        box = {}

        def inner():
            now = time.monotonic()
            if "t" not in box or now - box["t"] > seconds:
                box["v"], box["t"] = fn(), now
            return box["v"]
        return inner
    return wrap


@_cached(30)
def device_name():
    name = os.environ.get("GB_QS_NAME", "").strip()
    if not name:
        try:
            name = subprocess.run(["hostnamectl", "--pretty"], capture_output=True, text=True, timeout=5).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            name = ""
    return name or socket.gethostname() or "Linux PC"


def downloads_dir():
    try:
        from gi.repository import GLib
        d = GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_DOWNLOAD)
    except Exception:
        d = None
    return d or os.path.expanduser("~/Downloads")


@_cached(30)
def active_networks():
    """NetworkManager's active connection names, without loopback and bridges (as gb-firewall.sh counts them)."""
    try:
        out = subprocess.run(["nmcli", "-t", "-e", "no", "-f", "NAME,TYPE", "con", "show", "--active"],
                             capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    names = []
    for line in out.splitlines():
        name, _, typ = line.rpartition(":")
        if name and typ not in ("loopback", "bridge"):
            names.append(name)
    return names


def visibility():
    """(visible?, why)."""
    if os.path.exists(OFF_FLAG):
        return False, "switched off (%s)" % OFF_FLAG
    if not qs.crypto_available():
        return False, "python3-cryptography is not installed"
    if not os.path.exists(TRUSTED):
        return True, "no GBOS firewall installed: visible on every network"
    try:
        with open(TRUSTED) as f:
            trusted = {ln.rstrip() for ln in f if ln.strip() and not ln.lstrip().startswith(("#", "!"))}
    except OSError:
        return False, "cannot read %s" % TRUSTED
    nets = active_networks()
    if any(n in trusted for n in nets):
        return True, "on a trusted network"
    return False, "not on a trusted network" if nets else "no network"


# ---------------------------------------------------------------------------------------------------- D-Bus helpers

class Notifier:
    """Notifications with buttons over D-Bus (not notify-send: Ubuntu's AppArmor profile for it drops the buttons).
    The signal handler runs on the main loop; workers wait on an Event."""

    def __init__(self, bus):
        from gi.repository import Gio
        self.bus = bus
        self._waiters = {}          # id -> (Event, box)
        self._on_action = {}        # id -> callback(action) for notifications nobody waits on
        self._early = []
        self._lock = threading.Lock()
        bus.signal_subscribe("org.freedesktop.Notifications", "org.freedesktop.Notifications", None,
                             "/org/freedesktop/Notifications", None, Gio.DBusSignalFlags.NONE, self._signal)

    def _signal(self, _c, _sender, _path, _iface, member, params):
        if member not in ("ActionInvoked", "NotificationClosed"):
            return          # GNOME sends ActivationToken just before ActionInvoked: not an answer
        args = params.unpack()
        nid = args[0]
        action = args[1] if member == "ActionInvoked" else None
        with self._lock:
            w = self._waiters.pop(nid, None)
            cb = self._on_action.pop(nid, None) if (w is None) else None
            if w is None and cb is None:
                self._early.append((nid, action, time.monotonic()))
                self._early = [e for e in self._early if time.monotonic() - e[2] < 5]
        if w:
            w[1]["action"] = action
            w[0].set()
        elif cb and action:
            threading.Thread(target=cb, args=(action,), daemon=True).start()

    def notify(self, summary, body, actions=(), urgency=1, replace=0, icon="folder-download-symbolic"):
        from gi.repository import Gio, GLib
        flat = [x for a in actions for x in a]
        try:
            r = self.bus.call_sync("org.freedesktop.Notifications", "/org/freedesktop/Notifications",
                                   "org.freedesktop.Notifications", "Notify",
                                   GLib.Variant("(susssasa{sv}i)", (NOTIFY_APP, replace, icon, summary, body, flat,
                                                                    {"urgency": GLib.Variant("y", urgency)}, 0)),
                                   GLib.VariantType("(u)"), Gio.DBusCallFlags.NONE, -1, None)
            return r.unpack()[0]
        except GLib.Error as e:
            log("could not show a notification: %s" % e.message)
            return 0

    def close(self, nid):
        from gi.repository import Gio, GLib
        if not nid:
            return
        try:
            self.bus.call_sync("org.freedesktop.Notifications", "/org/freedesktop/Notifications",
                               "org.freedesktop.Notifications", "CloseNotification", GLib.Variant("(u)", (nid,)),
                               None, Gio.DBusCallFlags.NONE, -1, None)
        except GLib.Error:
            pass

    def ask(self, summary, body, actions, timeout, cancelled=None):
        """Show a notification with buttons; the action chosen, or None (closed, timed out, or `cancelled` set)."""
        ev, box = threading.Event(), {}
        nid = self.notify(summary, body, actions, urgency=2)
        if not nid:
            return None
        with self._lock:
            early = next((e for e in self._early if e[0] == nid), None)
            if early:
                return early[1]
            self._waiters[nid] = (ev, box)
        deadline = time.monotonic() + timeout
        while not ev.wait(0.5):
            if time.monotonic() > deadline or (cancelled is not None and cancelled.is_set()):
                with self._lock:
                    self._waiters.pop(nid, None)
                self.close(nid)
                return None
        return box.get("action")

    def on_action(self, nid, callback):
        if nid:
            with self._lock:
                self._on_action[nid] = callback


class Advertiser:
    """The mDNS service, through Avahi on the system bus. IPv4 only, all interfaces."""

    def __init__(self, bus):
        self.bus = bus
        self.group = None
        self.endpoint_id = None

    def _call(self, path, iface, method, args=None, reply=None):
        from gi.repository import Gio, GLib
        return self.bus.call_sync("org.freedesktop.Avahi", path, iface, method, args,
                                  GLib.VariantType(reply) if reply else None, Gio.DBusCallFlags.NONE, 10000, None)

    def publish(self, name):
        from gi.repository import GLib
        self.withdraw()
        try:
            self.group = self._call("/", "org.freedesktop.Avahi.Server", "EntryGroupNew", reply="(o)").unpack()[0]
            for _attempt in range(3):
                self.endpoint_id = qs.new_endpoint_id()
                txt = [b"n=" + qs.b64u(qs.endpoint_info(name)).encode()]
                try:
                    self._call(self.group, "org.freedesktop.Avahi.EntryGroup", "AddService",
                               GLib.Variant("(iiussssqaay)", (-1, 0, 0, qs.mdns_name(self.endpoint_id), qs.SERVICE_TYPE,
                                                              "", "", PORT, txt)))
                    break
                except GLib.Error as e:
                    if "Collision" not in e.message:
                        raise
            self._call(self.group, "org.freedesktop.Avahi.EntryGroup", "Commit")
            return None
        except GLib.Error as e:
            self.group = None
            return "could not advertise over mDNS (is avahi-daemon running?): %s" % e.message

    def withdraw(self):
        from gi.repository import GLib
        if not self.group:
            return
        try:
            self._call(self.group, "org.freedesktop.Avahi.EntryGroup", "Free")
        except GLib.Error:
            pass
        self.group = None

    def alive(self):
        """False once Avahi forgot our group (avahi-daemon restarted)."""
        from gi.repository import GLib
        if not self.group:
            return False
        try:
            state = self._call(self.group, "org.freedesktop.Avahi.EntryGroup", "GetState", reply="(i)").unpack()[0]
            return state in (1, 2)          # registering, established
        except GLib.Error:
            return False


# ---------------------------------------------------------------------------------------------------- receiving

def safe_name(name):
    name = os.path.basename((name or "").replace("\\", "/")).replace("\0", "")
    name = re.sub(r"[\x00-\x1f]", "", name).strip().lstrip(".")
    raw = name.encode()[:200]
    name = raw.decode("utf-8", "ignore")
    return name or "file"


def unique_path(folder, name, taken):
    base, ext = os.path.splitext(name)
    path, n = os.path.join(folder, name), 1
    while os.path.exists(path) or os.path.exists(path + ".part") or path in taken:
        path = os.path.join(folder, "%s (%d)%s" % (base, n, ext))
        n += 1
    taken.add(path)
    return path


def human(n):
    for unit in ("bytes", "KB", "MB", "GB"):
        if n < 1000 or unit == "GB":
            return ("%d %s" % (n, unit)) if unit == "bytes" else ("%.1f %s" % (n, unit))
        n /= 1000.0


class Incoming:
    """One incoming connection, on its own thread."""

    def __init__(self, svc, sock, addr):
        self.svc, self.addr = svc, addr
        self.ch = qs.Channel(sock)
        self.done = threading.Event()
        self.files = {}             # payload id -> dict(name, size, path, fh, got)
        self.texts = {}             # payload id -> dict(title, kind)
        self.received = []          # final paths
        self.text_results = []
        self.accepted = False
        self.peer = "A device"
        self.note = 0

    # -- file chunks (called by PayloadReader)
    def on_file(self, pid, total, offset, body, last):
        f = self.files.get(pid)
        if f is None or not self.accepted:
            raise qs.ProtoError("file chunk for a payload that was not accepted")
        if offset != f["got"]:
            raise qs.ProtoError("file chunk out of order")
        if f["got"] + len(body) > f["size"] or (total and total != f["size"]):
            raise qs.ProtoError("file larger than announced")
        if f["fh"] is None:
            f["fh"] = open(f["path"] + ".part", "xb")
        f["fh"].write(body)
        f["got"] += len(body)
        if last:
            f["fh"].close()
            f["fh"] = None
            if f["got"] != f["size"]:
                raise qs.ProtoError("file shorter than announced")
            os.replace(f["path"] + ".part", f["path"])
            f["done"] = True
            self.received.append(f["path"])

    def all_done(self):
        return all(f.get("done") for f in self.files.values()) and all(t.get("done") for t in self.texts.values())

    def keep_alive(self):
        while not self.done.wait(KEEP_ALIVE_SECONDS):
            try:
                self.ch.send_keep_alive()
            except Exception:
                return

    def run(self):
        try:
            self.ch.sock.settimeout(READ_TIMEOUT)
            _pid, info = qs.server_handshake(self.ch)
            dtype, name = qs.parse_endpoint_info(info)
            self.peer = name or {1: "A phone", 2: "A tablet", 3: "A laptop"}.get(dtype, "A device")
            threading.Thread(target=self.keep_alive, daemon=True).start()
            self.ch.send_sharing(qs.SH_PAIRED_KEY_ENCRYPTION, 4, qs.paired_key_encryption())
            reader = qs.PayloadReader(self.on_file)
            while True:
                ftype, v1 = qs.parse_offline(self.ch.recv())
                if ftype == qs.OFF_DISCONNECTION:
                    break
                if ftype != qs.OFF_PAYLOAD_TRANSFER:
                    continue            # keep-alives; no bandwidth upgrade is ever offered from here
                data = reader.feed(v1)
                if data is None:
                    if self.accepted and self.all_done():
                        self.finish()
                        self.accepted = False       # reported; now wait for the sender to disconnect
                    continue
                pid = self.last_pid(v1)
                if pid in self.texts:
                    self.got_text(pid, data)
                    if self.all_done():
                        self.finish()
                        self.accepted = False
                    continue
                stype, sv1 = qs.parse_sharing(data)
                if stype == qs.SH_PAIRED_KEY_ENCRYPTION:
                    self.ch.send_sharing(qs.SH_PAIRED_KEY_RESULT, 5, qs.paired_key_result())
                elif stype == qs.SH_INTRODUCTION:
                    if not self.introduction(sv1.msg(2)):
                        break
                elif stype == qs.SH_CANCEL:
                    raise qs.Closed("the sender cancelled")
            try:
                self.ch.send_disconnection()
            except Exception:
                pass
        except (qs.Closed, qs.ProtoError, socket.timeout, OSError) as e:
            self.failed(e)
        except Exception as e:          # a bug: say so, keep the service up
            log("unexpected error: %r" % e)
            self.failed(e)
        finally:
            self.done.set()
            self.cleanup()
            self.ch.close()

    @staticmethod
    def last_pid(v1):
        return v1.msg(4).msg(2).sint(1)

    def introduction(self, intro):
        files, texts = intro.msgs(1), intro.msgs(2)
        if not files and not texts:
            log("refused a transfer with nothing this PC can take (Wi-Fi details or an app)")
            self.ch.send_sharing(qs.SH_RESPONSE, 3, qs.pb((1, qs.UNSUPPORTED_ATTACHMENT)))
            return False
        folder = downloads_dir()
        os.makedirs(folder, exist_ok=True)
        total = sum(max(0, f.sint(4)) for f in files)
        if total > shutil.disk_usage(folder).free - (200 << 20):
            log("refused a transfer of %s: not enough free space" % human(total))
            self.ch.send_sharing(qs.SH_RESPONSE, 3, qs.pb((1, qs.NOT_ENOUGH_SPACE)))
            self.svc.notifier.notify("Quick Share: not enough space",
                                     "%s tried to send %s, more than the free space in Downloads." % (self.peer, human(total)))
            return False
        names = [safe_name(f.str(1)) for f in files]
        if files:
            what = names[0] if len(files) == 1 else "%d files: %s" % (len(files), ", ".join(names[:3]) + ("\u2026" if len(names) > 3 else ""))
            what += " (%s)" % human(total)
        else:
            kinds = {t.int(3) for t in texts}
            what = "a link" if kinds == {qs.TEXT_URL} and len(texts) == 1 else "text"
        log("transfer offered: %d file(s), %s, %d text item(s)" % (len(files), human(total), len(texts)))
        answer = self.svc.notifier.ask(
            "%s wants to share" % self.peer,
            "%s\nCode on the other device: %s" % (what, self.ch.keys.pin),
            [("accept", "Accept"), ("decline", "Decline")], ASK_SECONDS, cancelled=self.done)
        if answer != "accept":
            log("transfer %s" % ("declined" if answer == "decline" else "not answered"))
            self.ch.send_sharing(qs.SH_RESPONSE, 3, qs.pb((1, qs.REJECT if answer == "decline" else qs.TIMED_OUT)))
            return False
        taken = set()
        for f, name in zip(files, names):
            self.files[f.sint(3)] = {"name": name, "size": max(0, f.sint(4)), "got": 0, "fh": None,
                                     "path": unique_path(folder, name, taken)}
        for t in texts:
            self.texts[t.sint(4)] = {"title": t.str(2), "kind": t.int(3)}
        self.accepted = True
        self.ch.send_sharing(qs.SH_RESPONSE, 3, qs.pb((1, qs.ACCEPT)))
        log("accepted; receiving")
        if files:
            self.note = self.svc.notifier.notify("Receiving from %s" % self.peer, what, urgency=0)
        return True

    def got_text(self, pid, data):
        t = self.texts[pid]
        t["done"] = True
        self.text_results.append((t["kind"], data.decode("utf-8", "replace")))

    def finish(self):
        n = self.svc.notifier
        n.close(self.note)
        self.note = 0
        log("received %d file(s), %d text item(s)" % (len(self.received), len(self.text_results)))
        for kind, text in self.text_results:
            if kind == qs.TEXT_URL and re.match(r"^https?://\S+$", text.strip()):
                url = text.strip()
                nid = n.notify("Link from %s" % self.peer, url, [("default", "Open"), ("open", "Open")])
                n.on_action(nid, lambda _a, u=url: open_uri(u))
            else:
                nid = n.notify("Text from %s" % self.peer, text[:400], [("copy", "Copy")])
                n.on_action(nid, lambda _a, t=text: copy_text(t))
        if self.received:
            paths = list(self.received)
            if len(paths) == 1:
                body = os.path.basename(paths[0])
                actions = [("default", "Open"), ("open", "Open"), ("show", "Show in Files")]
            else:
                body = "%d files in %s" % (len(paths), os.path.basename(os.path.dirname(paths[0])) or "Downloads")
                actions = [("default", "Show in Files"), ("show", "Show in Files")]
            nid = n.notify("Received from %s" % self.peer, body, actions)

            def act(action, paths=paths):
                if action == "open" or (action == "default" and len(paths) == 1):
                    open_uri("file://" + paths[0])
                else:
                    show_in_files(paths)
            n.on_action(nid, act)

    def failed(self, err):
        if self.done.is_set():
            return
        partial = any(f["got"] and not f.get("done") for f in self.files.values())
        log("connection ended: %s%s" % (type(err).__name__, ": %s" % err if not isinstance(err, OSError) else ""))
        if self.accepted or partial:
            self.svc.notifier.close(self.note)
            self.svc.notifier.notify("Quick Share: transfer failed",
                                     "Receiving from %s stopped before it was complete." % self.peer,
                                     icon="dialog-warning-symbolic")

    def cleanup(self):
        for f in self.files.values():
            if f["fh"] is not None:
                f["fh"].close()
                f["fh"] = None
            if not f.get("done"):
                try:
                    os.unlink(f["path"] + ".part")
                except OSError:
                    pass


def open_uri(uri):
    try:
        from gi.repository import Gio
        Gio.AppInfo.launch_default_for_uri(uri, None)
    except Exception as e:
        log("could not open it: %s" % e)


def show_in_files(paths):
    from gi.repository import Gio, GLib
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        bus.call_sync("org.freedesktop.FileManager1", "/org/freedesktop/FileManager1", "org.freedesktop.FileManager1",
                      "ShowItems", GLib.Variant("(ass)", (["file://" + p for p in paths], "")), None,
                      Gio.DBusCallFlags.NONE, 10000, None)
    except GLib.Error:
        open_uri("file://" + os.path.dirname(paths[0]))


def copy_text(text):
    for cmd in (["wl-copy"], ["xclip", "-selection", "clipboard"]):
        if shutil.which(cmd[0]):
            try:
                subprocess.run(cmd, input=text, text=True, timeout=5)
                return
            except (OSError, subprocess.SubprocessError):
                pass
    # no clipboard tool: keep it as a file in Downloads, and open that
    path = unique_path(downloads_dir(), "Shared text %s.txt" % time.strftime("%Y-%m-%d %H.%M.%S"), set())
    with open(path, "w") as f:
        f.write(text)
    open_uri("file://" + path)


# ---------------------------------------------------------------------------------------------------- the service

class Service:
    def __init__(self):
        from gi.repository import Gio
        self.session = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.system = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
        self.notifier = Notifier(self.session)
        self.adv = Advertiser(self.system)
        self.sock = None
        self.visible = False
        self.name = None
        self.active = 0
        self.lock = threading.Lock()
        self.problem = None         # the last problem logged, so a lasting one is logged once, not every few seconds

    def trouble(self, msg):
        if msg != self.problem:
            log(msg)
        self.problem = msg

    def start_listening(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("0.0.0.0", PORT))
        s.listen(8)
        self.sock = s
        threading.Thread(target=self.accept_loop, args=(s,), daemon=True).start()

    def stop_listening(self):
        if self.sock:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            self.sock.close()
            self.sock = None

    def accept_loop(self, s):
        while True:
            try:
                conn, addr = s.accept()
            except OSError:
                return              # closed by stop_listening
            with self.lock:
                if self.active >= MAX_CONNECTIONS:
                    conn.close()
                    continue
                self.active += 1
            threading.Thread(target=self.serve, args=(conn, addr), daemon=True).start()

    def serve(self, conn, addr):
        try:
            Incoming(self, conn, addr).run()
        finally:
            with self.lock:
                self.active -= 1

    def check(self):
        """Every few seconds: follow the switch, the network and Avahi."""
        want, why = visibility()
        name = device_name()
        if want and (not self.visible or name != self.name or not self.adv.alive()):
            try:
                if not self.sock:
                    self.start_listening()
            except OSError as e:
                self.trouble("cannot listen on port %d: %s" % (PORT, e))
                return True
            err = self.adv.publish(name)
            if err:
                self.trouble(err)
                return True
            if not self.visible:
                log("visible as a laptop on port %d (%s)" % (PORT, why))
            self.visible, self.name, self.problem = True, name, None
        elif not want and self.visible:
            self.adv.withdraw()
            self.stop_listening()
            self.visible = False
            log("hidden: %s" % why)
        return True

    def run(self):
        from gi.repository import GLib
        want, why = visibility()
        if not want:
            log("starting hidden: %s" % why)
        self.check()
        GLib.timeout_add_seconds(CHECK_SECONDS, self.check)
        GLib.MainLoop().run()


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "run"
    if cmd == "status":
        want, why = visibility()
        print("Quick Share: %s (%s); name shown: %s; port %d" % ("visible" if want else "hidden", why, device_name(), PORT))
        return 0
    if cmd == "run":
        Service().run()
        return 0
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main())
