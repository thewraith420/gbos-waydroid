"""Continue On in the Linux taskbar: the app open on the phone as a launcher with a small blue phone badge.

While Continue On has a candidate (the app open on the phone, no cast window showing it), this keeps one launcher,
gbos-continue.desktop ("Continue Chrome"), in the user's favourite apps, so docks and taskbars that show favourites
(GNOME's dash, Dash to Panel) show it like any GBOS app. Clicking it opens the app in an App Cast window through the
link daemon. With no candidate the launcher is taken out of the favourites again. Only that one entry is ever added or
removed; the rest of the list is left as it is.

Why a launcher and not a top-bar icon: an icon that appears and disappears inside the top bar stopped Dash to Panel's
intellihide from revealing the panel (MEASURED 2026-11-30), while taskbar entries come and go all the time.
"""
import json
import os
import re
import subprocess
import threading
from pathlib import Path

DESKTOP_ID = "gbos-continue.desktop"


def _ring_colour(pb):
    """A light shade of the icon's main colour, "#rrggbb", or None for an icon without one (grey, black and white).
    The main colour is the hue that most strongly coloured pixels share; the shade keeps that hue at the lightness and
    saturation of GBOS's ring for the Play Store (#f0d279 from its yellow)."""
    import colorsys
    from gi.repository import GdkPixbuf
    small = pb.scale_simple(48, 48, GdkPixbuf.InterpType.BILINEAR)
    px, n, rs = small.get_pixels(), small.get_n_channels(), small.get_rowstride()
    bins = [0.0] * 36
    hues = [[] for _ in range(36)]
    for y in range(48):
        for x in range(48):
            i = y * rs + x * n
            if n == 4 and px[i + 3] < 128:
                continue
            h, l, sat = colorsys.rgb_to_hls(px[i] / 255, px[i + 1] / 255, px[i + 2] / 255)
            if sat < 0.35 or not 0.2 < l < 0.85:
                continue
            b = int(h * 36) % 36
            bins[b] += sat
            hues[b].append(h)
    best = max(range(36), key=lambda b: bins[b])
    if bins[best] < 20:                               # under ~1% of the icon really coloured
        return None
    h = sum(hues[best]) / len(hues[best])
    r, g, b = colorsys.hls_to_rgb(h, 0.71, 0.8)
    return "#%02x%02x%02x" % (round(r * 255), round(g * 255), round(b * 255))


class ContinueDock:
    def __init__(self, gbos_env, opener_path):
        self._env = gbos_env
        self._opener = opener_path
        state = Path(os.environ.get("GB_STATE") or (Path.home() / ".cache" / "gbos"))
        self._apps_dir = Path(os.environ.get("GB_APPS_DIR") or (state / "apps"))
        self._icon_dir = state / "continue-icons"
        self._desktop = Path(os.environ.get("XDG_DATA_HOME") or (Path.home() / ".local/share")) / "applications" / DESKTOP_ID
        self._lock = threading.Lock()
        self._want = None
        self._shown = None
        self._wake = threading.Event()
        self._enabled = os.environ.get("GB_CONTINUE_DOCK", "1") != "0"

    def start(self):
        if not self._enabled:
            return
        self._set_favourite(False)          # a launcher left over from a previous run (crash, reboot) goes first
        try:
            self._desktop.unlink()
        except OSError:
            pass
        threading.Thread(target=self._loop, name="gb-continue-dock", daemon=True).start()

    def update(self, pkg):
        """Called with the Continue On candidate (None when there is none). Cheap; the work happens on our thread."""
        if not self._enabled:
            return
        with self._lock:
            self._want = pkg
        self._wake.set()

    # ---- worker
    def _loop(self):
        while True:
            self._wake.wait()
            self._wake.clear()
            with self._lock:
                want = self._want
            if want == self._shown:
                continue
            try:
                if want:
                    self._write_launcher(want)
                    self._set_favourite(True)
                else:
                    self._set_favourite(False)
                    # and gone from the app grid too, where it stayed after leaving the favourites (FOUND
                    # 2026-12-07). Not NoDisplay=true instead: GNOME's dash drops hidden apps from the favourites.
                    try:
                        self._desktop.unlink()
                    except OSError:
                        pass
                self._shown = want
            except Exception as e:      # never take the Continue On bridge down with us
                print(f"[gb-continue-dock] {e}", flush=True)

    def _label(self, pkg):
        try:
            for a in json.loads((self._apps_dir / "apps.json").read_text()):
                if a.get("pkg") == pkg and a.get("label"):
                    return str(a["label"]).strip()
        except (OSError, ValueError, AttributeError):
            pass
        return pkg.rsplit(".", 1)[-1]

    def _badged_icon(self, pkg):
        """The Continue icon, drawn like GBOS's own Continue On in its taskbar (MEASURED 2026-12-09 from a GBOS
        screenshot): the app's icon cut to a circle inside a ring in a light shade of the app's own colour (Play Store:
        #f0d279, its yellow), and a blue phone badge on the ring at the bottom right. A PNG; just the ring and badge when the app has no icon. The ring sets it apart from GBOS's own
        app launchers, which carry a corner badge too."""
        import base64
        import gi
        gi.require_version("GdkPixbuf", "2.0")
        from gi.repository import GdkPixbuf
        self._icon_dir.mkdir(parents=True, exist_ok=True)
        out = self._icon_dir / f"{pkg}.ring.png"       # .ring: the earlier corner-badge PNGs are not reused
        src = self._apps_dir / "icons" / f"{pkg}.png"
        if out.exists() and src.exists() and out.stat().st_mtime >= src.stat().st_mtime:
            return out
        size = 128
        app = ""
        ring = "#d8d8dc"                                 # no colour to take: a neutral light grey
        if src.exists():
            pb = GdkPixbuf.Pixbuf.new_from_file(str(src))
            ring = _ring_colour(pb) or ring
            # A full square (most phone icons) fills the inner circle like on the phone; an icon with its own shape
            # (transparent corners) sits a little smaller on white so its edges are not cut.
            full = not pb.get_has_alpha() or all(
                pb.get_pixels()[y * pb.get_rowstride() + x * pb.get_n_channels() + 3] > 200
                for x, y in ((0, 0), (pb.get_width() - 1, 0), (0, pb.get_height() - 1),
                             (pb.get_width() - 1, pb.get_height() - 1)))
            data = base64.b64encode(src.read_bytes()).decode()
            d, o = (102, 13) if full else (80, 24)
            app = (f'<image x="{o}" y="{o}" width="{d}" height="{d}" clip-path="url(#in)" '
                   f'preserveAspectRatio="xMidYMid slice" href="data:image/png;base64,{data}"/>')
        svg = f"""<svg xmlns="http://www.w3.org/2000/svg" width="{size}" height="{size}" viewBox="0 0 128 128">
<defs><clipPath id="in"><circle cx="64" cy="64" r="51"/></clipPath></defs>
<circle cx="64" cy="64" r="63" fill="{ring}"/>
<circle cx="64" cy="64" r="51" fill="#ffffff"/>
{app}
<circle cx="98" cy="94" r="23" fill="#1a73e8"/>
<rect x="91" y="81.5" width="14" height="25" rx="3" fill="none" stroke="#ffffff" stroke-width="3"/>
<line x1="96" y1="101" x2="100" y2="101" stroke="#ffffff" stroke-width="2.5" stroke-linecap="round"/>
</svg>""".encode()
        loader = GdkPixbuf.PixbufLoader.new_with_type("svg")
        loader.set_size(size, size)
        loader.write(svg)
        loader.close()
        tmp = out.with_suffix(".tmp")
        loader.get_pixbuf().savev(str(tmp), "png", [], [])
        os.replace(tmp, out)
        return out

    def _write_launcher(self, pkg):
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,256}", pkg):
            raise ValueError(f"bad package {pkg!r}")
        label = self._label(pkg).replace("\n", " ")
        icon = self._badged_icon(pkg)
        text = (
            "[Desktop Entry]\n"
            "Type=Application\n"
            f"Name=Continue {label}\n"
            f"Comment=Continue {label} from your phone in an App Cast window\n"
            f"Exec={self._opener} {pkg}\n"
            f"Icon={icon}\n"
            "Terminal=false\n"
            "StartupNotify=false\n"
            "Categories=X-GBOS;\n"
        )
        self._desktop.parent.mkdir(parents=True, exist_ok=True)
        tmp = self._desktop.with_suffix(".tmp")
        tmp.write_text(text)
        os.replace(tmp, self._desktop)

    @staticmethod
    def _favourites():
        r = subprocess.run(["gsettings", "get", "org.gnome.shell", "favorite-apps"],
                           capture_output=True, text=True, timeout=5)
        if r.returncode != 0:
            raise OSError(r.stderr.strip() or "gsettings failed")
        return re.findall(r"'([^']*)'", r.stdout)

    def _set_favourite(self, on):
        try:
            favs = self._favourites()
        except (OSError, subprocess.SubprocessError):
            return                          # no GNOME settings (another desktop): nothing to do
        has = DESKTOP_ID in favs
        if on == has:
            return
        favs = favs + [DESKTOP_ID] if on else [f for f in favs if f != DESKTOP_ID]
        value = "[" + ", ".join("'%s'" % f for f in favs) + "]"
        subprocess.run(["gsettings", "set", "org.gnome.shell", "favorite-apps", value],
                       capture_output=True, timeout=5)
