"""The phone's now-playing as an MPRIS media player on the Linux desktop (GNOME's media controls show it).

gb-phone-bridge feeds update() with GBOS Cast's {"t":"media", ...} messages (PhoneMedia.java on the phone); the
player's buttons come back as send({"t":"mediactl","cmd": ...}). The D-Bus name org.mpris.MediaPlayer2.gbos_phone is
owned only while the phone has a media session, so nothing shows when nothing plays. Album art is cached under
~/.cache/gbos/media-art/.
"""
import base64
import os
import time

from gi.repository import Gio, GLib

BUS_NAME = "org.mpris.MediaPlayer2.gbos_phone"
OBJ = "/org/mpris/MediaPlayer2"
ART_DIR = os.path.join(os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "gbos", "media-art")

XML = """
<node>
  <interface name="org.mpris.MediaPlayer2">
    <method name="Raise"/><method name="Quit"/>
    <property name="CanQuit" type="b" access="read"/>
    <property name="CanRaise" type="b" access="read"/>
    <property name="HasTrackList" type="b" access="read"/>
    <property name="Identity" type="s" access="read"/>
    <property name="DesktopEntry" type="s" access="read"/>
    <property name="SupportedUriSchemes" type="as" access="read"/>
    <property name="SupportedMimeTypes" type="as" access="read"/>
  </interface>
  <interface name="org.mpris.MediaPlayer2.Player">
    <method name="Next"/><method name="Previous"/><method name="Pause"/><method name="PlayPause"/>
    <method name="Stop"/><method name="Play"/>
    <method name="Seek"><arg direction="in" name="Offset" type="x"/></method>
    <method name="SetPosition"><arg direction="in" name="TrackId" type="o"/><arg direction="in" name="Position" type="x"/></method>
    <method name="OpenUri"><arg direction="in" name="Uri" type="s"/></method>
    <signal name="Seeked"><arg name="Position" type="x"/></signal>
    <property name="PlaybackStatus" type="s" access="read"/>
    <property name="Rate" type="d" access="read"/>
    <property name="Metadata" type="a{sv}" access="read"/>
    <property name="Volume" type="d" access="read"/>
    <property name="Position" type="x" access="read"/>
    <property name="MinimumRate" type="d" access="read"/>
    <property name="MaximumRate" type="d" access="read"/>
    <property name="CanGoNext" type="b" access="read"/>
    <property name="CanGoPrevious" type="b" access="read"/>
    <property name="CanPlay" type="b" access="read"/>
    <property name="CanPause" type="b" access="read"/>
    <property name="CanSeek" type="b" access="read"/>
    <property name="CanControl" type="b" access="read"/>
  </interface>
</node>
"""


class PhoneMedia:
    def __init__(self, bus, send, log, identity="Phone", playing_file=None):
        """bus: the session Gio.DBusConnection; send(obj): to the phone; log(str)."""
        self.bus = bus
        self.send = send
        self.log = log
        self.identity = identity
        self.playing_file = playing_file
        self.info = Gio.DBusNodeInfo.new_for_xml(XML)
        self.reg = []
        self.owner = 0
        self.m = {"state": "none"}
        self.at = time.monotonic()
        self.art = ""
        os.makedirs(ART_DIR, exist_ok=True)

    def _write_playing(self, pkg):
        if not self.playing_file:
            return
        try:
            if pkg:
                tmp = self.playing_file + ".tmp"
                with open(tmp, "w") as f:
                    f.write(f"{pkg}\n")
                os.replace(tmp, self.playing_file)
            else:
                os.unlink(self.playing_file)
        except OSError:
            pass

    # ---- called from the bridge (main loop)
    def update(self, m):
        if m.get("art"):
            self.art = self._save_art(m.get("track", "x"), m["art"])
        elif m.get("track") != self.m.get("track"):
            cached = os.path.join(ART_DIR, f"{m.get('track', 'x')}.jpg")
            self.art = "file://" + cached if os.path.exists(cached) else ""
        self.m = m
        self.at = time.monotonic()
        self._write_playing(m.get("pkg", "") if m.get("state") == "playing" else "")
        if m.get("state", "none") == "none":
            self._unexport()
            return
        if not self.reg:
            self._export()
        self._changed(["PlaybackStatus", "Metadata", "CanGoNext", "CanGoPrevious", "CanPlay", "CanPause"])

    def clear(self):
        """The phone disconnected: the player goes away."""
        self.m = {"state": "none"}
        self._write_playing("")
        self._unexport()

    # ---- D-Bus plumbing
    def _export(self):
        try:
            for iface in self.info.interfaces:
                self.reg.append(self.bus.register_object(OBJ, iface, self._call, self._get, None))
            self.owner = Gio.bus_own_name_on_connection(self.bus, BUS_NAME, Gio.BusNameOwnerFlags.NONE, None, None)
            self.log("media: phone player shown in the desktop's media controls")
        except GLib.Error as e:
            self.log(f"media: could not export the player: {e.message}")

    def _unexport(self):
        if self.owner:
            Gio.bus_unown_name(self.owner)
            self.owner = 0
        for r in self.reg:
            self.bus.unregister_object(r)
        if self.reg:
            self.log("media: phone player removed (nothing playing)")
        self.reg = []

    def _changed(self, names):
        if not self.reg:
            return
        props = {n: self._prop(n) for n in names}
        props = {k: v for k, v in props.items() if v is not None}
        self.bus.emit_signal(None, OBJ, "org.freedesktop.DBus.Properties", "PropertiesChanged",
                             GLib.Variant("(sa{sv}as)", ("org.mpris.MediaPlayer2.Player", props, [])))

    def _call(self, _conn, _sender, _path, _iface, method, params, inv):
        cmd = {"Next": "next", "Previous": "previous", "Pause": "pause", "PlayPause": "playpause",
               "Stop": "stop", "Play": "play"}.get(method)
        if cmd:
            self.send({"t": "mediactl", "cmd": cmd})
        inv.return_value(None)

    def _get(self, _conn, _sender, _path, iface, name):
        return self._prop(name)

    def _position_us(self):
        m = self.m
        pos = int(m.get("position_ms", 0))
        if m.get("state") == "playing":
            pos += int((time.monotonic() - self.at) * 1000 * float(m.get("speed", 1) or 1))
        dur = int(m.get("duration_ms", 0) or 0)
        if dur > 0:
            pos = min(pos, dur)
        return max(0, pos) * 1000

    def _prop(self, name):
        m = self.m
        state = m.get("state", "none")
        playing = state == "playing"
        b = lambda v: GLib.Variant("b", v)  # noqa: E731
        if name == "PlaybackStatus":
            return GLib.Variant("s", {"playing": "Playing", "paused": "Paused"}.get(state, "Stopped"))
        if name == "Metadata":
            md = {"mpris:trackid": GLib.Variant("o", f"/org/gbos/phone/track/t{m.get('track', '0')}"),
                  "xesam:title": GLib.Variant("s", m.get("title") or "")}
            if m.get("artist"):
                md["xesam:artist"] = GLib.Variant("as", [m["artist"]])
            if m.get("album"):
                md["xesam:album"] = GLib.Variant("s", m["album"])
            if int(m.get("duration_ms", 0) or 0) > 0:
                md["mpris:length"] = GLib.Variant("x", int(m["duration_ms"]) * 1000)
            if self.art:
                md["mpris:artUrl"] = GLib.Variant("s", self.art)
            return GLib.Variant("a{sv}", md)
        if name == "Position":
            return GLib.Variant("x", self._position_us())
        if name in ("Rate", "MinimumRate", "MaximumRate", "Volume"):
            return GLib.Variant("d", 1.0)
        if name == "CanGoNext":
            return b(bool(m.get("can_next")))
        if name == "CanGoPrevious":
            return b(bool(m.get("can_prev")))
        if name == "CanPlay":
            return b(state in ("paused", "stopped"))
        if name == "CanPause":
            return b(playing)
        if name == "CanSeek":
            return b(False)
        if name == "CanControl":
            return b(True)
        if name in ("CanQuit", "CanRaise", "HasTrackList"):
            return b(False)
        if name == "Identity":
            return GLib.Variant("s", self.identity)
        if name == "DesktopEntry":
            return GLib.Variant("s", "")
        if name in ("SupportedUriSchemes", "SupportedMimeTypes"):
            return GLib.Variant("as", [])
        return None

    @staticmethod
    def _save_art(track, b64):
        safe = "".join(ch for ch in str(track) if ch.isalnum())[:32] or "x"
        path = os.path.join(ART_DIR, f"{safe}.jpg")
        try:
            data = base64.b64decode(b64, validate=True)
            if len(data) > 2_000_000:
                return ""
            with open(path, "wb") as f:
                f.write(data)
            # keep the cache small: the 30 newest covers
            files = sorted((os.path.join(ART_DIR, n) for n in os.listdir(ART_DIR)), key=os.path.getmtime)
            for old in files[:-30]:
                os.unlink(old)
            return "file://" + path
        except (ValueError, OSError):
            return ""
