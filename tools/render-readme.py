#!/usr/bin/env python3
"""Render the README pictures: the real GTK windows of the phone viewer, filled with made-up phone content.

    tools/render-readme.py [--out assets/readme]

The window chrome (header bar, buttons, dialog) is the shipped code, drawn by GTK. What is inside the phone screen
is demo art drawn here: no phone, no network and no personal data are involved. Runs on a private Broadway display
(gtk4-broadwayd), so nothing appears on your desktop. Needs python3-cairo and gir1.2-pango-1.0 besides the
viewer's own libraries.
"""
import argparse
import importlib.machinery
import importlib.util
import math
import os
import shutil
import subprocess
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PH = os.path.join(ROOT, "host", "phonehub")
SCALE = 2


def private_display():
    """Re-run this script against a Broadway server of its own, with throwaway state directories."""
    if os.environ.get("GB_RENDER_CHILD"):
        return
    tmp = tempfile.mkdtemp(prefix="gb-render-")
    os.chmod(tmp, 0o700)
    num = str(40 + os.getpid() % 50)
    env = dict(os.environ, GB_RENDER_CHILD="1", GDK_BACKEND="broadway", BROADWAY_DISPLAY=":" + num,
               XDG_RUNTIME_DIR=tmp, GB_RUN=tmp + "/run", GB_STATE=tmp + "/state", XDG_DATA_HOME=tmp + "/data",
               GSK_RENDERER="cairo", PYTHONDONTWRITEBYTECODE="1", NO_AT_BRIDGE="1", GTK_A11Y="none",
               GSETTINGS_BACKEND="memory")
    env.pop("WAYLAND_DISPLAY", None)
    srv = subprocess.Popen(["gtk4-broadwayd", ":" + num], env=env, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL)
    try:
        time.sleep(1.0)
        rc = subprocess.run([sys.executable, os.path.abspath(__file__)] + sys.argv[1:], env=env, timeout=180).returncode
    finally:
        srv.terminate()
        srv.wait()
        shutil.rmtree(tmp, ignore_errors=True)
    sys.exit(rc)


private_display()

import cairo  # noqa: E402
import gi  # noqa: E402

gi.require_version("Gtk", "4.0")
gi.require_version("Adw", "1")
gi.require_version("Gdk", "4.0")
gi.require_version("Pango", "1.0")
gi.require_version("PangoCairo", "1.0")
from gi.repository import Adw, Gdk, GLib, Graphene, Gtk, Pango, PangoCairo  # noqa: E402


def load(name):
    path = os.path.join(PH, name)
    loader = importlib.machinery.SourceFileLoader(name.replace("-", "_").replace(".py", ""), path)
    spec = importlib.util.spec_from_loader(loader.name, loader)
    mod = importlib.util.module_from_spec(spec)
    sys.path.insert(0, PH)
    loader.exec_module(mod)
    return mod


viewer = load("gb-offstage-viewer.py")
real_app_label = viewer.app_label


# ------------------------------------------------------------------ drawing helpers
def rgb(hexcol, a=1.0):
    h = hexcol.lstrip("#")
    return tuple(int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)) + (a,)


def rrect(c, x, y, w, h, r):
    c.new_sub_path()
    c.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    c.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    c.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    c.arc(x + r, y + r, r, math.pi, 1.5 * math.pi)
    c.close_path()


def box(c, x, y, w, h, r, col, a=1.0):
    c.set_source_rgba(*rgb(col, a))
    rrect(c, x, y, w, h, r)
    c.fill()


def dot(c, x, y, r, col, a=1.0):
    c.set_source_rgba(*rgb(col, a))
    c.arc(x, y, r, 0, 2 * math.pi)
    c.fill()


def text(c, s, x, y, size, col="#ffffff", bold=False, center=False, a=1.0):
    lay = PangoCairo.create_layout(c)
    fd = Pango.FontDescription("Cantarell")
    fd.set_absolute_size(size * Pango.SCALE)
    if bold:
        fd.set_weight(Pango.Weight.BOLD)
    lay.set_font_description(fd)
    lay.set_text(s, -1)
    w, _h = lay.get_pixel_size()
    c.move_to(x - w / 2 if center else x, y)
    c.set_source_rgba(*rgb(col, a))
    PangoCairo.show_layout(c, lay)


def gradient(c, w, h, top, bottom):
    g = cairo.LinearGradient(0, 0, w * 0.4, h)
    g.add_color_stop_rgb(0, *rgb(top)[:3])
    g.add_color_stop_rgb(1, *rgb(bottom)[:3])
    c.set_source(g)
    c.rectangle(0, 0, w, h)
    c.fill()


def glyph(c, kind, x, y, s):
    """Small white symbols for the made-up app icons; (x, y) is the centre, s the icon size."""
    c.set_source_rgba(1, 1, 1, 0.96)
    c.set_line_width(s * 0.07)
    c.set_line_cap(cairo.LINE_CAP_ROUND)
    u = s / 10
    if kind == "chat":
        rrect(c, x - 2.6 * u, y - 2 * u, 5.2 * u, 3.6 * u, u)
        c.fill()
        c.move_to(x - 1.4 * u, y + 1.4 * u)
        c.line_to(x - 2.1 * u, y + 2.8 * u)
        c.line_to(x + 0.3 * u, y + 1.4 * u)
        c.fill()
    elif kind == "photo":
        c.move_to(x - 2.7 * u, y + 2 * u)
        c.line_to(x - 0.8 * u, y - 1.2 * u)
        c.line_to(x + 0.5 * u, y + 0.7 * u)
        c.line_to(x + 1.3 * u, y - 0.3 * u)
        c.line_to(x + 2.7 * u, y + 2 * u)
        c.fill()
        c.arc(x + 1.4 * u, y - 1.7 * u, 0.7 * u, 0, 2 * math.pi)
        c.fill()
    elif kind == "music":
        c.move_to(x - 0.9 * u, y + 1.6 * u)
        c.line_to(x - 0.9 * u, y - 2 * u)
        c.line_to(x + 2 * u, y - 2.6 * u)
        c.line_to(x + 2 * u, y + 1 * u)
        c.stroke()
        for dx, dy in ((-1.6, 1.7), (1.3, 1.1)):
            c.arc(x + dx * u, y + dy * u, 0.85 * u, 0, 2 * math.pi)
            c.fill()
    elif kind == "note":
        for i, wid in enumerate((4.4, 4.4, 2.8)):
            c.move_to(x - 2.2 * u, y - 1.6 * u + i * 1.6 * u)
            c.line_to(x - 2.2 * u + wid * u, y - 1.6 * u + i * 1.6 * u)
            c.stroke()
    elif kind == "sun":
        c.arc(x, y, 1.3 * u, 0, 2 * math.pi)
        c.fill()
        for k in range(8):
            ang = k * math.pi / 4
            c.move_to(x + math.cos(ang) * 2.1 * u, y + math.sin(ang) * 2.1 * u)
            c.line_to(x + math.cos(ang) * 2.8 * u, y + math.sin(ang) * 2.8 * u)
            c.stroke()
    elif kind == "folder":
        rrect(c, x - 2.7 * u, y - 2 * u, 2.4 * u, 1.4 * u, 0.4 * u)
        c.fill()
        rrect(c, x - 2.7 * u, y - 1.3 * u, 5.4 * u, 3.4 * u, 0.5 * u)
        c.fill()
    elif kind == "clock":
        c.arc(x, y, 2.5 * u, 0, 2 * math.pi)
        c.stroke()
        c.move_to(x, y - 1.5 * u)
        c.line_to(x, y)
        c.line_to(x + 1.2 * u, y + 0.5 * u)
        c.stroke()
    elif kind == "gear":
        c.arc(x, y, 1.7 * u, 0, 2 * math.pi)
        c.stroke()
        for k in range(6):
            ang = k * math.pi / 3
            c.move_to(x + math.cos(ang) * 2 * u, y + math.sin(ang) * 2 * u)
            c.line_to(x + math.cos(ang) * 2.8 * u, y + math.sin(ang) * 2.8 * u)
            c.stroke()


APPS = [("Messages", "chat", "#3b82f6"), ("Photos", "photo", "#e8590c"), ("Music", "music", "#be4bdb"),
        ("Notes", "note", "#f59f00"), ("Weather", "sun", "#15aabf"), ("Files", "folder", "#37b24d"),
        ("Clock", "clock", "#5c5f66"), ("Settings", "gear", "#495057")]


def phone_home(c, w, h):
    """A made-up phone home screen, designed on a 400 x 890 canvas."""
    c.scale(w / 400, h / 890)
    gradient(c, 400, 890, "#1b2a4a", "#5b3a6e")
    dot(c, 330, 210, 150, "#ffffff", 0.05)
    dot(c, 60, 640, 190, "#ffffff", 0.04)
    text(c, "10:24", 22, 12, 15, bold=True)
    for i in range(4):
        box(c, 326 + i * 7, 26 - i * 3, 4, 4 + i * 3, 1, "#ffffff")
    box(c, 360, 15, 22, 12, 3, "#ffffff", 0.9)
    text(c, "Thursday, December 3", 30, 74, 17, a=0.85)
    text(c, "10:24", 26, 92, 76, bold=True)
    box(c, 24, 214, 352, 92, 24, "#ffffff", 0.14)
    glyph(c, "sun", 66, 260, 58)
    text(c, "Clear this afternoon", 108, 236, 17, bold=True)
    text(c, "A good day for a walk", 108, 262, 14, a=0.75)
    for i, (name, kind, col) in enumerate(APPS):
        cx = 62 + (i % 4) * 92
        cy = 462 + (i // 4) * 112
        dot(c, cx, cy, 31, col)
        glyph(c, kind, cx, cy, 62)
        text(c, name, cx, cy + 38, 13, center=True)
    box(c, 20, 706, 360, 90, 30, "#ffffff", 0.14)
    for i, (_n, kind, col) in enumerate(APPS[:4]):
        cx = 66 + i * 90
        dot(c, cx, 751, 29, col)
        glyph(c, kind, cx, 751, 58)
    box(c, 40, 816, 320, 46, 23, "#ffffff", 0.92)
    text(c, "Search your phone", 66, 829, 14, col="#495057")
    box(c, 140, 874, 120, 5, 2.5, "#ffffff", 0.85)


def recipe_app(c, w, h):
    """A made-up recipe app laid out for a wide window, designed on a 960 x 620 canvas."""
    c.scale(w / 960, h / 620)
    box(c, 0, 0, 960, 620, 0, "#fbf7f0")
    box(c, 0, 0, 230, 620, 0, "#f1e9db")
    text(c, "Pantry", 28, 24, 25, col="#2f2a24", bold=True)
    for i, label in enumerate(("Tonight", "Saved", "Shopping list", "Pantry shelves", "Timers")):
        y = 90 + i * 46
        if i == 0:
            box(c, 14, y - 9, 202, 38, 12, "#2b8a3e", 0.16)
        text(c, label, 30, y, 15, col="#2f2a24", bold=(i == 0))
    text(c, "What's for dinner?", 264, 28, 28, col="#2f2a24", bold=True)
    box(c, 264, 82, 668, 44, 22, "#ffffff")
    text(c, "Search 48 recipes", 288, 95, 14, col="#8a8178")
    cards = [("Lemon herb rice", "25 min", "#f59f00", "#fcc419"), ("Roast tomato soup", "40 min", "#e03131", "#ff8787"),
             ("Green bean salad", "15 min", "#2b8a3e", "#8ce99a"), ("Mushroom toast", "20 min", "#8d5524", "#d9a066"),
             ("Berry oat bake", "35 min", "#862e9c", "#e599f7"), ("Sesame noodles", "20 min", "#d9480f", "#ffc078")]
    for i, (name, mins, c1, c2) in enumerate(cards):
        x = 264 + (i % 3) * 228
        y = 152 + (i // 3) * 224
        box(c, x, y, 212, 204, 18, "#ffffff")
        box(c, x + 10, y + 10, 192, 122, 12, c2)
        dot(c, x + 106, y + 71, 46, "#ffffff", 0.9)
        dot(c, x + 106, y + 71, 31, c1)
        dot(c, x + 94, y + 61, 10, c2)
        dot(c, x + 119, y + 80, 7, "#ffffff", 0.75)
        text(c, name, x + 16, y + 144, 15, col="#2f2a24", bold=True)
        text(c, mins, x + 16, y + 170, 13, col="#8a8178")


def screen_texture(draw, w, h):
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, w * SCALE, h * SCALE)
    c = cairo.Context(surf)
    c.scale(SCALE, SCALE)
    draw(c, w, h)
    surf.flush()
    return Gdk.MemoryTexture.new(w * SCALE, h * SCALE, Gdk.MemoryFormat.B8G8R8A8_PREMULTIPLIED,
                                 GLib.Bytes.new(bytes(surf.get_data())), surf.get_stride())


# ------------------------------------------------------------------ rendering windows
def pump(seconds):
    end = time.monotonic() + seconds
    ctx = GLib.MainContext.default()
    while time.monotonic() < end:
        while ctx.pending():
            ctx.iteration(False)
        time.sleep(0.01)


def layout(win, w, h):
    """Lay the window's contents out at w x h by hand: the private display never runs a frame that would."""
    child = win.get_first_child()
    while child is not None:
        child.measure(Gtk.Orientation.HORIZONTAL, -1)
        child.measure(Gtk.Orientation.VERTICAL, w)
        child.allocate(w, h, -1, None)
        child = child.get_next_sibling()


def snapshot(win, w, h, path):
    """Draw the window's widgets into a texture. Without a browser attached the private display never paints a frame,
    so each child is asked to draw itself (it is already laid out) on top of the window's own background colour."""
    snap = Gtk.Snapshot()
    snap.scale(SCALE, SCALE)
    found, bg = win.get_style_context().lookup_color("window_bg_color")
    if not found:
        raise RuntimeError("no window background colour")
    snap.append_color(bg, Graphene.Rect().init(0, 0, w, h))
    child = win.get_first_child()
    while child is not None:
        win.snapshot_child(child, snap)
        child = child.get_next_sibling()
    node = snap.to_node()
    if node is None:
        raise RuntimeError("nothing was drawn")
    rect = Graphene.Rect().init(0, 0, w * SCALE, h * SCALE)
    win.get_native().get_renderer().render_texture(node, rect).save_to_png(path)
    return path


class DemoViewer(viewer.OffstageViewerApp):
    """The shipped viewer window with the phone taken away: no sockets, a still picture instead of the video."""

    def _start_video_server(self):
        pass

    def _start_ctrl_server(self):
        pass

    def _start_remote_offstage(self):
        pass

    def _poll_resize(self):
        return False


def render_viewer(mode, label, width, height, draw, path, dark):
    if label:                           # None keeps the viewer's own title ("Phone Mirror")
        viewer.app_label = lambda _pkg, _mode: label
    else:
        viewer.app_label = real_app_label
    viewer.read_phone_creds = lambda: ("", "", "")
    app = DemoViewer("demo.app", width, height, 180, False, session_id="demo-" + mode, mode=mode,
                     app_id=f"com.gbos.render.{mode}{int(dark)}")
    app.register(None)
    app.do_activate()
    scheme = Adw.ColorScheme.FORCE_DARK if dark else Adw.ColorScheme.FORCE_LIGHT
    Adw.StyleManager.get_default().set_color_scheme(scheme)
    pump(0.3)
    layout(app.win, width, height)
    pw, ph = app.picture.get_width(), app.picture.get_height()
    if not pw or not ph:
        raise RuntimeError("the picture area was never laid out")
    app.picture.set_paintable(screen_texture(draw, pw, ph))
    pump(0.5)
    layout(app.win, width, height)
    snapshot(app.win, width, height, path)
    app.pipeline.set_state(viewer.Gst.State.NULL)
    app.win.destroy()
    pump(0.2)


# ------------------------------------------------------------------ composing the hero picture
def paste(c, path, x, y, width):
    img = cairo.ImageSurface.create_from_png(path)
    k = width / img.get_width()
    height = img.get_height() * k
    for i in range(18, 0, -1):          # soft shadow
        c.set_source_rgba(0, 0, 0, 0.018)
        rrect(c, x - i, y - i + 10, width + 2 * i, height + 2 * i, 18 + i)
        c.fill()
    c.save()
    rrect(c, x, y, width, height, 14)
    c.clip()
    c.translate(x, y)
    c.scale(k, k)
    c.set_source_surface(img, 0, 0)
    c.paint()
    c.restore()
    c.set_source_rgba(1, 1, 1, 0.12)
    c.set_line_width(1)
    rrect(c, x + .5, y + .5, width - 1, height - 1, 14)
    c.stroke()
    return height


def hero(mirror_png, app_png, path):
    w, h = 1600, 920
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, w, h)
    c = cairo.Context(surf)
    gradient(c, w, h, "#16324f", "#2a1f45")
    dot(c, 1330, 130, 330, "#4dabf7", 0.10)
    dot(c, 240, 860, 390, "#da77f2", 0.09)
    paste(c, app_png, 70, 150, 1050)
    paste(c, mirror_png, 1160, 40, 356)
    surf.write_to_png(path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(ROOT, "assets", "readme"))
    a = ap.parse_args()
    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)
    Adw.init()
    for dark in (False, True):
        tag = "dark" if dark else "light"
        render_viewer("mirror", None, 384, 900, phone_home, f"{out}/window-mirror-{tag}.png", dark)
        render_viewer("app", "Pantry", 960, 667, recipe_app, f"{out}/window-app-{tag}.png", dark)
        print("rendered", tag)
    hero(f"{out}/window-mirror-dark.png", f"{out}/window-app-light.png", f"{out}/hero.png")
    print("wrote", out)


if __name__ == "__main__":
    main()
