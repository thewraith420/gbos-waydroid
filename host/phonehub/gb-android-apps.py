#!/usr/bin/env python3
"""gb-android-apps: keep GBOS's Android apps out of the desktop's app drawer in single-window mode.

Waydroid writes a launcher for every Android app to ~/.local/share/applications/waydroid.<package>.desktop and
rewrites them at every session start and app install. Those launchers only work well in multi-window mode; in
single-window mode (the default) an app opened from the drawer lands inside the one GBOS window, so they only
clutter the drawer.

Single-window mode: each such launcher gets "NoDisplay=true" plus the marker "X-GBOS-Hidden=true".
Multi-window mode: lines with the marker are removed again (a NoDisplay Waydroid wrote itself is left alone).
The mode is the installer's choice, "multi_windows" in ~/.config/gbos/installer.json (the Window mode page keeps
it in step with Waydroid). Asking Waydroid instead (`waydroid prop get`) would cost its root service file
descriptors on every check (docs/TROUBLESHOOTING.md).

Not touched: GBOS itself (Waydroid.desktop lives in /usr/share), the phone-app and Offstage launchers
(com.gbos.offstage.*), and anything else not named waydroid.<something>.desktop.
Note: GNOME drops launchers marked NoDisplay from the dash favourites as well, so pinned Android apps disappear from
the dash in single-window mode and come back after switching to multi-window mode.

Runs as a user service: applies once, then again whenever the applications folder or installer.json changes
(Gio file monitors, no polling). `gb-android-apps.py --once` applies and exits.
"""
import json
import os
import re
import sys

HOME = os.path.expanduser("~")
APPS = os.path.join(os.environ.get("XDG_DATA_HOME") or os.path.join(HOME, ".local", "share"), "applications")
CFG = os.path.join(os.environ.get("XDG_CONFIG_HOME") or os.path.join(HOME, ".config"), "gbos", "installer.json")
MARK = "X-GBOS-Hidden=true"
NAME = re.compile(r"^waydroid\.[A-Za-z0-9_.]+\.desktop$")


def multi_window():
    try:
        with open(CFG) as f:
            return bool(json.load(f).get("multi_windows"))
    except (OSError, ValueError):
        return False                                   # no installer record: Waydroid's default, single window


def fix_text(text, hide):
    """The launcher text with the [Desktop Entry] group hidden (hide=True) or our hiding undone; same text if no change."""
    lines = text.split("\n")
    try:
        start = lines.index("[Desktop Entry]")
    except ValueError:
        return text
    end = next((i for i in range(start + 1, len(lines)) if lines[i].startswith("[")), len(lines))
    group = lines[start + 1:end]
    while group and group[-1] == "":                   # the blank line before the next group is put back below
        group.pop()
    ours = MARK in group
    if hide:
        if ours or "NoDisplay=true" in group:
            return text
        group = [l for l in group if not l.startswith("NoDisplay=")] + ["NoDisplay=true", MARK]
    else:
        if not ours:
            return text
        group = [l for l in group if l not in (MARK, "NoDisplay=true")]
    if end < len(lines):
        group.append("")
    return "\n".join(lines[:start + 1] + group + lines[end:])


def apply():
    hide = not multi_window()
    changed = 0
    try:
        names = os.listdir(APPS)
    except OSError:
        return 0
    for n in names:
        if not NAME.match(n):
            continue
        p = os.path.join(APPS, n)
        try:
            with open(p) as f:
                old = f.read()
        except OSError:
            continue
        new = fix_text(old, hide)
        if new == old:
            continue
        tmp = p + ".gbos-tmp"
        try:
            with open(tmp, "w") as f:
                f.write(new)
            os.replace(tmp, p)
            changed += 1
        except OSError as e:
            print("could not update %s: %s" % (n, e), file=sys.stderr)
            try:
                os.remove(tmp)
            except OSError:
                pass
    if changed:
        print("%s %d Android app launcher(s) (%s-window mode)" % ("hid" if hide else "restored", changed,
                                                                  "single" if hide else "multi"), flush=True)
    return changed


def main():
    apply()
    if "--once" in sys.argv:
        return
    from gi.repository import Gio, GLib
    pending = {"id": 0}

    def run():
        pending["id"] = 0
        apply()
        return False

    def on_change(_mon, f, _other, event):
        # Waydroid rewrites many launchers in a burst: settle for 2 s, then apply once. Our own writes come back
        # here too and find nothing left to change.
        name = f.get_basename() or ""
        if f.get_path() != CFG and not NAME.match(name):
            return
        if event not in (Gio.FileMonitorEvent.CHANGES_DONE_HINT, Gio.FileMonitorEvent.CREATED,
                         Gio.FileMonitorEvent.MOVED_IN, Gio.FileMonitorEvent.RENAMED, Gio.FileMonitorEvent.CHANGED):
            return
        if pending["id"]:
            GLib.source_remove(pending["id"])
        pending["id"] = GLib.timeout_add_seconds(2, run)

    os.makedirs(APPS, exist_ok=True)
    mons = [Gio.File.new_for_path(APPS).monitor_directory(Gio.FileMonitorFlags.WATCH_MOVES, None),
            Gio.File.new_for_path(CFG).monitor_file(Gio.FileMonitorFlags.WATCH_MOVES, None)]
    for m in mons:
        m.connect("changed", on_change)
    GLib.MainLoop().run()


if __name__ == "__main__":
    main()
