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
_BADGE_SVG = b"""<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64" viewBox="0 0 64 64">
<circle cx="32" cy="32" r="30" fill="#3584e4" stroke="#ffffff" stroke-width="4"/>
<rect x="22" y="13" width="20" height="38" rx="4" fill="none" stroke="#ffffff" stroke-width="4"/>
<line x1="29" y1="44" x2="35" y2="44" stroke="#ffffff" stroke-width="4" stroke-linecap="round"/>
</svg>"""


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
        """The app's icon with the blue phone badge in its bottom-right corner, as a PNG; falls back to the badge."""
        import gi
        gi.require_version("GdkPixbuf", "2.0")
        from gi.repository import GdkPixbuf
        self._icon_dir.mkdir(parents=True, exist_ok=True)
        out = self._icon_dir / f"{pkg}.png"
        src = self._apps_dir / "icons" / f"{pkg}.png"
        if out.exists() and src.exists() and out.stat().st_mtime >= src.stat().st_mtime:
            return out
        size = 128
        canvas = GdkPixbuf.Pixbuf.new(GdkPixbuf.Colorspace.RGB, True, 8, size, size)
        canvas.fill(0x00000000)
        if src.exists():
            app = GdkPixbuf.Pixbuf.new_from_file_at_scale(str(src), size, size, True)
            app.composite(canvas, 0, 0, size, size, 0, 0, 1, 1, GdkPixbuf.InterpType.BILINEAR, 255)
        loader = GdkPixbuf.PixbufLoader.new_with_type("svg")
        loader.set_size(52, 52)
        loader.write(_BADGE_SVG)
        loader.close()
        badge = loader.get_pixbuf()
        bx = by = size - 52
        badge.composite(canvas, bx, by, 52, 52, bx, by, 1, 1, GdkPixbuf.InterpType.BILINEAR, 255)
        tmp = out.with_suffix(".tmp")
        canvas.savev(str(tmp), "png", [], [])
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
