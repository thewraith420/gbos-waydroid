#!/usr/bin/env python3
"""gb-quickshare-send: send files from this PC with Android's Quick Share.

    gb-quickshare-send.py [FILE...]         no files: it asks for them first (or drop them on the window)

The window lists where the files can go:
  * Your phone (with the phone link set up): the phone helper opens Quick Share on the phone for this one transfer,
    and the phone takes the files without asking.
  * Nearby: everything showing itself to Quick Share on this network (Android phones with Quick Share open, Windows
    PCs, Linux PCs running GBOS or Packet). The other side asks its user, with a code to compare.
  * Another phone: it scans the QR code with its camera; Quick Share opens there and takes the files without asking.

Files in Files' right-click menu (Send with Quick Share), the Phone Hub menu (Send files) and the app grid open this.
The protocol is in lib/gb_quickshare.py. Logs keep counts and sizes, never device or file names.
"""
import os
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "lib"))
import gb_quickshare as qs  # noqa: E402

import gi  # noqa: E402
gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
from gi.repository import Adw, Gdk, Gio, GLib, Gtk  # noqa: E402

APP_ID = "com.gbos.QuickShare"
PHONE_WAIT = 25                 # seconds for the own phone to show up once its helper opened Quick Share
REFRESH = 2                     # seconds between re-reading devices' details (a phone adds its QR token in place)


def log(msg):
    print("[gb-quickshare-send] %s" % msg, file=sys.stderr, flush=True)


def human(n):
    for unit in ("bytes", "KB", "MB", "GB"):
        if n < 1000 or unit == "GB":
            return ("%d %s" % (n, unit)) if unit == "bytes" else ("%.1f %s" % (n, unit))
        n /= 1000.0


def file_entry(path):
    """(path, name, size, mime) for a regular file, else None."""
    try:
        st = os.stat(path)
    except OSError:
        return None
    if not os.path.isfile(path):
        return None
    name = os.path.basename(path)
    ctype, _uncertain = Gio.content_type_guess(name, None)
    return (os.path.abspath(path), name, st.st_size, Gio.content_type_get_mime_type(ctype) if ctype else None)


# ---------------------------------------------------------------------------------------------------- the phone

def _phone_link():
    """(phone address, link token), or (None, None) without a phone link on this PC."""
    try:
        import gbos_env
    except ImportError:
        return None, None
    ip = ""
    for f in (gbos_env.run_path("gb-appcast-phone-ip"), os.path.join(gbos_env.STATE, "phone-ip")):
        try:
            ip = open(f).read().strip()
        except OSError:
            continue
        if ip:
            break
    token = gbos_env.agent_token()
    return (ip, token) if ip and token else (None, None)


def phone_locked():
    """True / False from the helper's status line, None if unknown (no phone, or a helper that doesn't say)."""
    line = phone_helper("cast status", timeout=5)
    if not line or " locked=" not in " " + line:
        return None
    return " locked=yes" in " " + line


def phone_unlock(pin):
    """Pocket mode's unlock: the helper types the PIN into the phone's PIN pad. Only over the helper's TLS port (the
    phone proven by its pinned certificate); never logged. "ok", "wrong", "failed", "unsupported" or "unreachable"."""
    import gbos_files_tls
    ip, token = _phone_link()
    if not ip:
        return "unreachable"
    line = gbos_files_tls.phone_call(ip, token, "unlock %s" % pin, timeout=10.0)
    if line is None:
        return "unreachable"
    return line.split()[2] if line.startswith("OK unlock ") and len(line.split()) > 2 else "unsupported"


def phone_helper(cmd, timeout=10.0):
    """One command to the phone helper over the phone link's TLS control channel (the token never leaves this PC
    in clear). Its answer, or None when there is no phone link or the phone can't be reached."""
    try:
        import gbos_files_tls
    except ImportError:
        return None
    ip, token = _phone_link()
    if not ip:
        return None
    try:
        with gbos_files_tls.control_connect(ip, token, timeout=3.0) as s:
            s.settimeout(timeout)
            s.sendall(("%s %s\n" % (token, cmd)).encode())
            data = b""
            while b"\n" not in data and len(data) < 4096:
                chunk = s.recv(1024)
                if not chunk:
                    break
                data += chunk
        return data.decode("utf-8", "replace").strip()
    except OSError:
        return None


# ---------------------------------------------------------------------------------------------------- discovery

class Discovery:
    """Quick Share receivers on this network, through Avahi (IPv4). Details are read again every few seconds: a phone
    that opened our link adds its token to the record it already had. on_change runs on the main loop."""

    def __init__(self, on_change):
        self.on_change = on_change
        self.bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
        self.items = {}             # mDNS name -> set of (interface, protocol, domain)
        self.devices = {}           # mDNS name -> {"name", "type", "hidden", "info", "addr", "port"}
        self.pending = set()
        self.path = None
        self.error = None
        self.bus.signal_subscribe("org.freedesktop.Avahi", "org.freedesktop.Avahi.ServiceBrowser", None, None, None,
                                  Gio.DBusSignalFlags.NONE, self._signal)
        try:
            self.path = self.bus.call_sync(
                "org.freedesktop.Avahi", "/", "org.freedesktop.Avahi.Server2", "ServiceBrowserPrepare",
                GLib.Variant("(iissu)", (-1, 0, qs.SERVICE_TYPE, "", 0)), GLib.VariantType("(o)"),
                Gio.DBusCallFlags.NONE, 5000, None).unpack()[0]
            self.bus.call_sync("org.freedesktop.Avahi", self.path, "org.freedesktop.Avahi.ServiceBrowser", "Start",
                               None, None, Gio.DBusCallFlags.NONE, 5000, None)
        except GLib.Error as e:
            self.error = "Can't look for devices: is avahi-daemon running?"
            log("Avahi: %s" % e.message)
        GLib.timeout_add_seconds(REFRESH, self._refresh)

    def _signal(self, _c, _sender, path, _iface, member, params):
        if path != self.path:
            return
        if member == "ItemNew":
            iface, proto, name, _typ, dom, flags = params.unpack()
            if flags & 8:           # published by this PC: its own receiver
                return
            self.items.setdefault(name, set()).add((iface, proto, dom))
            self._resolve(name)
        elif member == "ItemRemove":
            iface, proto, name, _typ, dom, _flags = params.unpack()
            where = self.items.get(name)
            if where is not None:
                where.discard((iface, proto, dom))
                if not where:
                    del self.items[name]
                    if self.devices.pop(name, None) is not None:
                        self.on_change()

    def _resolve(self, name):
        if name in self.pending or name not in self.items:
            return
        iface, proto, dom = sorted(self.items[name])[0]
        self.pending.add(name)
        self.bus.call("org.freedesktop.Avahi", "/", "org.freedesktop.Avahi.Server", "ResolveService",
                      GLib.Variant("(iisssiu)", (iface, proto, name, qs.SERVICE_TYPE, dom, 0, 0)), None,
                      Gio.DBusCallFlags.NONE, 4000, None, self._resolved, name)

    def _resolved(self, bus, res, name):
        self.pending.discard(name)
        try:
            r = bus.call_finish(res).unpack()
        except GLib.Error:
            return
        if name not in self.items:
            return
        info = b""
        for t in r[9]:
            t = bytes(t)
            if t.startswith(b"n="):
                try:
                    info = qs.unb64u(t[2:].decode())
                except (ValueError, UnicodeDecodeError):
                    info = b""
        ep = qs.parse_endpoint_info_full(info)
        dev = {"name": ep["name"], "type": ep["type"], "hidden": ep["hidden"], "info": info, "addr": r[7], "port": r[8]}
        if self.devices.get(name) != dev:
            self.devices[name] = dev
            self.on_change()

    def _refresh(self):
        for name in list(self.items):
            self._resolve(name)
        return True


# ---------------------------------------------------------------------------------------------------- the window

DEVICE_ICONS = {1: ["phone-symbolic"], 2: ["tablet-symbolic", "phone-symbolic"], 3: ["computer-symbolic"],
                5: ["phone-symbolic"]}


class QrCode(Gtk.DrawingArea):
    """A QR code drawn from the qrcode module's matrix: dark on white whatever the theme, so cameras read it."""

    def __init__(self, text):
        super().__init__(content_width=232, content_height=232, halign=Gtk.Align.CENTER)
        self.matrix = None
        try:
            import qrcode
            q = qrcode.QRCode(border=3, error_correction=qrcode.constants.ERROR_CORRECT_M)
            q.add_data(text)
            q.make(fit=True)
            self.matrix = q.get_matrix()
        except ImportError:
            pass
        self.set_draw_func(self._draw)

    def _draw(self, _area, cr, w, h):
        if not self.matrix:
            return
        n = len(self.matrix)
        cell = int(min(w, h) / n) or 1
        x0, y0 = (w - cell * n) // 2, (h - cell * n) // 2
        cr.set_source_rgb(1, 1, 1)
        cr.rectangle(x0, y0, cell * n, cell * n)
        cr.fill()
        cr.set_source_rgb(0, 0, 0)
        for y, row in enumerate(self.matrix):
            for x, dark in enumerate(row):
                if dark:
                    cr.rectangle(x0 + x * cell, y0 + y * cell, cell, cell)
        cr.fill()


class SendWindow(Adw.ApplicationWindow):

    def __init__(self, app, paths):
        super().__init__(application=app, title="Quick Share", default_width=440, default_height=760)
        self.files = []
        self.my_name = qs.device_name()
        self.qr = qs.QrKey()
        self.rows = {}              # mDNS name -> Adw.ActionRow
        self.busy = False           # a transfer is under way (or its result is showing)
        self.phone_until = 0        # waiting for the own phone to show up until this time
        self.sender = None

        self.toast = Adw.ToastOverlay()
        view = Adw.ToolbarView()
        header = Adw.HeaderBar()
        self.wtitle = Adw.WindowTitle(title="Quick Share")
        header.set_title_widget(self.wtitle)
        self.add_btn = Gtk.Button(icon_name="list-add-symbolic", tooltip_text="Add files")
        self.add_btn.connect("clicked", lambda _b: self.choose_files())
        header.pack_start(self.add_btn)
        view.add_top_bar(header)
        self.stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE)
        self.stack.add_named(self._empty_page(), "empty")
        self.stack.add_named(self._pick_page(), "pick")
        self.stack.add_named(self._progress_page(), "progress")
        self.stack.add_named(self._unlock_page(), "unlock")
        view.set_content(self.stack)
        self.toast.set_child(view)
        self.set_content(self.toast)

        drop = Gtk.DropTarget.new(Gdk.FileList, Gdk.DragAction.COPY)
        drop.connect("drop", self._on_drop)
        self.add_controller(drop)
        self.connect("close-request", self._on_close)

        self.discovery = Discovery(self.devices_changed)
        if self.discovery.error:
            self.near_hint.set_title(self.discovery.error)
        self.add_paths(paths)
        if not self.files:
            GLib.idle_add(self.choose_files)
        threading.Thread(target=self._check_phone, daemon=True).start()

    # -- pages
    def _empty_page(self):
        page = Adw.StatusPage(icon_name="document-send-symbolic", title="Send Files with Quick Share",
                              description="Choose files, or drop them here")
        btn = Gtk.Button(label="Choose Files\u2026", halign=Gtk.Align.CENTER, css_classes=["pill", "suggested-action"])
        btn.connect("clicked", lambda _b: self.choose_files())
        page.set_child(btn)
        return page

    def _pick_page(self):
        page = Adw.PreferencesPage()
        self.phone_group = Adw.PreferencesGroup(visible=False)
        self.phone_row = Adw.ActionRow(title="Your phone", subtitle="Takes the files without asking", activatable=True)
        self.phone_row.add_prefix(Gtk.Image(icon_name="phone-symbolic"))
        self.phone_row.add_suffix(Gtk.Image(icon_name="go-next-symbolic"))
        self.phone_row.connect("activated", lambda _r: self.send_to_phone())
        self.phone_group.add(self.phone_row)
        page.add(self.phone_group)

        self.near_group = Adw.PreferencesGroup(
            title="Nearby", description="Devices showing themselves to Quick Share on this network")
        self.near_hint = Adw.ActionRow(title="Looking for devices\u2026",
                                       subtitle="An Android phone shows up while its Quick Share is open")
        self.near_hint.add_prefix(Adw.Spinner())
        self.near_group.add(self.near_hint)
        page.add(self.near_group)

        qr_group = Adw.PreferencesGroup(title="Another Phone")
        exp = Adw.ExpanderRow(title="Show a QR code", subtitle="Scan it with the phone's camera")
        exp.add_prefix(Gtk.Image(icon_name="camera-photo-symbolic"))
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_top=12, margin_bottom=12)
        self.qr_area = QrCode(self.qr.url)
        box.append(self.qr_area)
        box.append(Gtk.Label(label="Quick Share opens on the phone and the files go straight to it.",
                             wrap=True, justify=Gtk.Justification.CENTER, css_classes=["dim-label"]))
        exp.add_row(box)
        qr_group.add(exp)
        page.add(qr_group)
        return page

    def _unlock_page(self):
        page = Adw.StatusPage(icon_name="system-lock-screen-symbolic", title="Your Phone Is Locked",
                              description="Quick Share can only receive on an unlocked phone. Unlock it, or type "
                                          "its PIN here and the phone link enters it for you (it isn't saved).")
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18, halign=Gtk.Align.CENTER, width_request=300)
        lb = Gtk.ListBox(selection_mode=Gtk.SelectionMode.NONE, css_classes=["boxed-list"])
        self.pin_row = Adw.PasswordEntryRow(title="Phone PIN")
        self.pin_row.connect("entry-activated", lambda _r: self._unlock_with_pin())
        lb.append(self.pin_row)
        box.append(lb)
        buttons = Gtk.Box(spacing=12, halign=Gtk.Align.CENTER)
        back = Gtk.Button(label="Cancel", css_classes=["pill"])
        back.connect("clicked", lambda _b: self.back())
        self.unlock_btn = Gtk.Button(label="Unlock and Send", css_classes=["pill", "suggested-action"])
        self.unlock_btn.connect("clicked", lambda _b: self._unlock_with_pin())
        buttons.append(back)
        buttons.append(self.unlock_btn)
        box.append(buttons)
        page.set_child(box)
        return page

    def _progress_page(self):
        self.status = Adw.StatusPage(icon_name="document-send-symbolic")
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18, halign=Gtk.Align.CENTER)
        self.bar = Gtk.ProgressBar(show_text=True, width_request=300)
        box.append(self.bar)
        buttons = Gtk.Box(spacing=12, halign=Gtk.Align.CENTER)
        self.cancel_btn = Gtk.Button(label="Cancel", css_classes=["pill"])
        self.cancel_btn.connect("clicked", lambda _b: self.cancel())
        self.back_btn = Gtk.Button(label="Back", css_classes=["pill"])
        self.back_btn.connect("clicked", lambda _b: self.back())
        self.close_btn = Gtk.Button(label="Close", css_classes=["pill", "suggested-action"])
        self.close_btn.connect("clicked", lambda _b: self.close())
        for b in (self.cancel_btn, self.back_btn, self.close_btn):
            buttons.append(b)
        box.append(buttons)
        self.status.set_child(box)
        return self.status

    def show_progress(self, icon, title, description="", bar=None, cancel=True, done=False):
        self.status.set_icon_name(icon)
        self.status.set_title(title)
        self.status.set_description(description)
        self.bar.set_visible(bar is not None)
        if bar is not None:
            self.bar.set_fraction(bar)
        self.cancel_btn.set_visible(cancel and not done)
        self.back_btn.set_visible(done)
        self.close_btn.set_visible(done)
        self.add_btn.set_sensitive(False)
        self.stack.set_visible_child_name("progress")

    # -- files
    def add_paths(self, paths):
        skipped = 0
        have = {f[0] for f in self.files}
        for p in paths:
            f = file_entry(p)
            if f is None:
                skipped += 1
            elif f[0] not in have:
                self.files.append(f)
                have.add(f[0])
        if skipped:
            self.toast.add_toast(Adw.Toast(title="Only files can be sent, not folders" if skipped == 1 else
                                           "%d items skipped: only files can be sent" % skipped))
        total = sum(f[2] for f in self.files)
        if self.files:
            what = self.files[0][1] if len(self.files) == 1 else "%d files" % len(self.files)
            self.wtitle.set_subtitle("%s \u00b7 %s" % (what, human(total)))
            if self.stack.get_visible_child_name() == "empty":
                self.stack.set_visible_child_name("pick")
        else:
            self.wtitle.set_subtitle("")
            self.stack.set_visible_child_name("empty")

    def choose_files(self):
        dialog = Gtk.FileDialog(title="Choose Files to Send", modal=True)
        dialog.open_multiple(self, None, self._chosen)
        return False

    def _chosen(self, dialog, res):
        try:
            files = dialog.open_multiple_finish(res)
        except GLib.Error:
            if not self.files:
                self.close()        # nothing chosen and nothing to send
            return
        self.add_paths([f.get_path() for f in files if f.get_path()])

    def _on_drop(self, _target, value, _x, _y):
        if self.busy:
            return False
        self.add_paths([f.get_path() for f in value.get_files() if f.get_path()])
        return True

    # -- devices
    def _check_phone(self):
        pong = phone_helper("ping", timeout=5)
        GLib.idle_add(self._phone_checked, pong)

    def _phone_checked(self, pong):
        if pong is None:
            return              # no phone link on this PC, or the phone is away: no row
        self.phone_group.set_visible(True)
        if "quickshare" not in pong.split():
            self.phone_row.set_sensitive(False)
            self.phone_row.set_subtitle("Needs a newer phone helper: press Re-arm in GBOS Cast")

    def devices_changed(self):
        live = {}
        for key, dev in self.discovery.devices.items():
            if dev["hidden"] and self.qr.match(dev["info"]) is None:
                continue            # hidden from everyone but its owner's contacts: can't be reached from here
            live[key] = dev
        for key in list(self.rows):
            if key not in live:
                self.near_group.remove(self.rows.pop(key))
        for key, dev in live.items():
            label = dev["name"] or "Unnamed device"
            row = self.rows.get(key)
            if row is None:
                row = Adw.ActionRow(activatable=True)
                row.add_prefix(Gtk.Image.new_from_gicon(Gio.ThemedIcon.new_from_names(
                    DEVICE_ICONS.get(dev["type"], ["computer-symbolic"]))))
                row.add_suffix(Gtk.Image(icon_name="go-next-symbolic"))
                row.connect("activated", lambda _r, k=key: self.send_to(k))
                self.rows[key] = row
                self.near_group.add(row)
            row.set_title(GLib.markup_escape_text(label))
        self.near_hint.set_visible(not self.rows)
        # a phone that opened our link (helper or QR code): it is waiting for exactly these files
        if not self.busy or self.phone_until:
            for key, dev in live.items():
                if self.qr.match(dev["info"]) is not None:
                    self.phone_until = 0
                    self.send_to(key, auto=True)
                    break

    # -- sending
    def send_to_phone(self):
        if self.busy or not self.files:
            return
        self.busy = True
        self.show_progress("phone-symbolic", "Getting your phone ready\u2026", "", None)

        def check():
            locked = phone_locked()
            GLib.idle_add(self._phone_lock_checked, locked)
        threading.Thread(target=check, daemon=True).start()

    def _phone_lock_checked(self, locked):
        if not self.busy:
            return
        if locked:
            self.pin_row.set_text("")
            self.unlock_btn.set_sensitive(True)
            self.add_btn.set_sensitive(False)
            self.stack.set_visible_child_name("unlock")
            self.pin_row.grab_focus()
            GLib.timeout_add_seconds(2, self._watch_unlock)
            return
        self._open_on_phone()

    def _watch_unlock(self):
        """While the lock page shows: carry on as soon as the phone is unlocked by hand."""
        if not self.busy or self.stack.get_visible_child_name() != "unlock":
            return False

        def check():
            if phone_locked() is False:
                GLib.idle_add(self._unlocked)
        threading.Thread(target=check, daemon=True).start()
        return True

    def _unlocked(self):
        if self.busy and self.stack.get_visible_child_name() == "unlock":
            log("phone unlocked")
            self._open_on_phone()
        return False

    def _unlock_with_pin(self):
        pin = self.pin_row.get_text().strip()
        if not pin:
            return
        if not pin.isalnum() or not 4 <= len(pin) <= 32:
            self.toast.add_toast(Adw.Toast(title="A PIN is 4 to 32 digits or letters"))
            return
        self.unlock_btn.set_sensitive(False)

        def run():
            st = phone_unlock(pin)
            GLib.idle_add(self._pin_result, st)
        threading.Thread(target=run, daemon=True).start()

    def _pin_result(self, st):
        self.pin_row.set_text("")
        self.unlock_btn.set_sensitive(True)
        if self.stack.get_visible_child_name() != "unlock":
            return False
        if st == "ok":
            log("phone unlocked with its PIN")
            self._open_on_phone()
        elif st == "wrong":
            self.toast.add_toast(Adw.Toast(title="Wrong PIN"))
        else:
            self.toast.add_toast(Adw.Toast(title={"unreachable": "The phone link can't reach your phone",
                                                  "unsupported": "The phone helper is too old to unlock it"}.get(
                st, "Couldn't unlock it: unlock the phone by hand")))
        return False

    def _open_on_phone(self):
        self.phone_until = time.monotonic() + PHONE_WAIT
        self.show_progress("phone-symbolic", "Opening Quick Share on your phone\u2026", "", None)
        key = qs.b64u(self.qr.key)

        def ask():
            ans = phone_helper("qsopen " + key)
            GLib.idle_add(self._phone_opened, ans)
        threading.Thread(target=ask, daemon=True).start()
        GLib.timeout_add_seconds(PHONE_WAIT, self._phone_timeout)

    def _phone_opened(self, ans):
        if not self.phone_until:
            return
        if ans != "qsopen ok":
            self.phone_until = 0
            self.finish_with("dialog-warning-symbolic", "Your Phone Didn't Respond",
                             "The phone link can't reach it right now." if ans is None else
                             "Quick Share didn't open on the phone.")
            return
        log("phone helper opened Quick Share; waiting for the phone")
        self.show_progress("phone-symbolic", "Waiting for your phone\u2026",
                           "Quick Share is opening on it", None)
        self.devices_changed()      # it may already be there

    def _phone_timeout(self):
        if self.phone_until and time.monotonic() >= self.phone_until - 0.5:
            self.phone_until = 0
            log("the phone did not show up in time")
            self.finish_with("dialog-warning-symbolic", "Your Phone Didn't Show Up",
                             "Unlock it, check that it is on the same Wi-Fi as this PC, and try again.")
        return False

    def send_to(self, key, auto=False):
        dev = self.discovery.devices.get(key)
        if dev is None or not self.files or (self.busy and not auto):
            return
        self.busy = True
        name = dev["name"] or self.qr.match(dev["info"]) or "the device"
        if auto and not dev["name"]:
            name = "your phone" if self.phone_row.get_visible() else "the phone"
        qr = self.qr if self.qr.match(dev["info"]) is not None else None
        self.target_name = name
        self.show_progress("document-send-symbolic", "Connecting to %s\u2026" % name, "", None)
        files = list(self.files)
        total = sum(f[2] for f in files)
        log("sending %d file(s), %s%s" % (len(files), human(total), " (link/QR: no prompt)" if qr else ""))

        def run():
            try:
                sock = socket.create_connection((dev["addr"], dev["port"]), timeout=10)
                sock.settimeout(60)
                self.sender = qs.Sender(
                    sock, self.my_name, files, qr=qr,
                    on_code=lambda pin: GLib.idle_add(self._on_code, pin, qr is not None),
                    on_waiting=lambda: None,
                    on_progress=lambda sent, tot: GLib.idle_add(self._on_progress, sent, tot))
                result = self.sender.send()
                GLib.idle_add(self._on_result, result, None)
            except Exception as e:      # noqa: BLE001 - shown in the window
                GLib.idle_add(self._on_result, None, e)
        threading.Thread(target=run, daemon=True).start()

    def _on_code(self, pin, auto):
        if auto:
            self.show_progress("document-send-symbolic", "Sending to %s" % self.target_name, "", 0.0)
        else:
            self.show_progress("document-send-symbolic", "Waiting for %s" % self.target_name,
                               "Code <b>%s</b>\nCheck that it shows the same code, then accept there." % pin, None)

    def _on_progress(self, sent, total):
        if self.stack.get_visible_child_name() != "progress":
            return
        if self.status.get_title().startswith("Waiting"):
            self.show_progress("document-send-symbolic", "Sending to %s" % self.target_name, "", 0.0)
        self.bar.set_fraction(sent / total if total else 1.0)
        self.bar.set_text("%s of %s" % (human(sent), human(total)))

    def _on_result(self, result, err):
        self.sender = None
        name = self.target_name
        if err is not None:
            log("failed: %s" % type(err).__name__)
            if getattr(self, "_cancelled", False):
                self._cancelled = False
                self.back()
                return
            self.finish_with("dialog-warning-symbolic", "Sending Failed",
                             "The connection to %s was lost." % name if isinstance(err, (qs.Closed, OSError)) else
                             "%s answered in a way this PC doesn't understand." % name.capitalize())
            return
        log("result %s" % result)
        n = len(self.files)
        if result == qs.ACCEPT:
            self.finish_with("emblem-ok-symbolic", "Sent",
                             "%s sent to %s" % ("1 file" if n == 1 else "%d files" % n, name), ok=True)
        else:
            why = {qs.REJECT: "%s declined." % name.capitalize(),
                   qs.NOT_ENOUGH_SPACE: "%s doesn't have enough space." % name.capitalize(),
                   qs.UNSUPPORTED_ATTACHMENT: "%s can't take these files." % name.capitalize(),
                   qs.TIMED_OUT: "%s didn't answer in time." % name.capitalize()}.get(result, "%s said no." % name)
            self.finish_with("dialog-information-symbolic", "Not Sent", why)

    def finish_with(self, icon, title, text, ok=False):
        self.show_progress(icon, title, text, 1.0 if ok else None, done=True)
        self.back_btn.set_label("Send Again" if ok else "Back")

    def cancel(self):
        self.phone_until = 0
        if self.sender is not None:
            self._cancelled = True
            threading.Thread(target=self.sender.abort, daemon=True).start()
        else:
            self.back()

    def back(self):
        """To the list, with a fresh key (the old one may still make a phone accept)."""
        self.busy = False
        self.phone_until = 0
        self.qr = qs.QrKey()
        self.qr_area.matrix = QrCode(self.qr.url).matrix
        self.qr_area.queue_draw()
        self.add_btn.set_sensitive(True)
        self.stack.set_visible_child_name("pick" if self.files else "empty")

    def _on_close(self, _w):
        if self.sender is not None:
            threading.Thread(target=self.sender.abort, daemon=True).start()
        return False


class App(Adw.Application):
    def __init__(self):
        super().__init__(application_id=APP_ID, flags=Gio.ApplicationFlags.HANDLES_OPEN | Gio.ApplicationFlags.NON_UNIQUE)

    def do_activate(self):
        SendWindow(self, []).present()

    def do_open(self, files, _n, _hint):
        SendWindow(self, [f.get_path() for f in files if f.get_path()]).present()


def main():
    if not qs.crypto_available():
        print("Quick Share needs python3-cryptography (sudo apt install python3-cryptography)", file=sys.stderr)
        return 1
    return App().run(sys.argv)


if __name__ == "__main__":
    sys.exit(main())
