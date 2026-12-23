"""Files (Nautilus) right-click menu: "Send with Quick Share" for the selected files.

Installed by install-host.sh into ~/.local/share/nautilus-python/extensions/ (needs python3-nautilus); Files picks it
up the next time it starts (nautilus -q closes it). It only starts gb-quickshare-send.py with the selected paths.
"""
import os
import subprocess

import gi
gi.require_version("Nautilus", "4.0")
from gi.repository import GObject, Nautilus  # noqa: E402

SENDER = "@PHONEHUB@/gb-quickshare-send.py"


class GbosQuickShareMenu(GObject.GObject, Nautilus.MenuProvider):

    def get_file_items(self, files):
        paths = []
        for f in files:
            if f.is_directory() or f.get_uri_scheme() != "file":
                return []           # Quick Share sends files, not folders; and only local ones
            loc = f.get_location()
            path = loc.get_path() if loc else None
            if not path:
                return []
            paths.append(path)
        if not paths or not os.path.exists(SENDER):
            return []
        item = Nautilus.MenuItem(name="GbosQuickShare::send", label="Send with Quick Share",
                                 tip="Send to a phone or PC nearby")
        item.connect("activate", self._send, paths)
        return [item]

    @staticmethod
    def _send(_item, paths):
        subprocess.Popen(["/usr/bin/python3", SENDER] + paths, start_new_session=True,
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
