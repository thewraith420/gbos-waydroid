#!/usr/bin/env python3
"""gb-network-trust: which networks the phone link is open on, decided with a notification instead of a hand edit.

gb-firewall (system part) keeps the phone-link ports closed except on the NetworkManager connections listed in
/etc/gbos/trusted-networks, and the installer makes that file yours. This asks you the first time the laptop joins a
Wi-Fi or wired network that isn't listed: "Trust this network" writes its name, "Not this one" writes "!name" so you
aren't asked again there. Closing the notification decides nothing; you'll be asked next time you join it.

    gb-network-trust.py watch            ask when joining an unknown network (the gb-network-trust user service)
    gb-network-trust.py list             the networks and what was decided for each
    gb-network-trust.py trust [NAME]     trust NAME (default: the network connected now)
    gb-network-trust.py untrust [NAME]   close the ports on NAME and don't ask about it again
    gb-network-trust.py forget NAME      drop NAME from the list (you'll be asked again)
"""
import os
import subprocess
import sys
import threading
import time

TRUSTED = os.environ.get("GB_FIREWALL_TRUSTED", "/etc/gbos/trusted-networks")
ASK_TYPES = ("802-11-wireless", "802-3-ethernet")     # VPNs, bridges, loopback: never asked about
_lock = threading.Lock()


def log(msg):
    print(f"[gb-network-trust] {msg}", flush=True)


def active():
    """[(name, type)] of the active connections we might ask about."""
    try:
        out = subprocess.run(["nmcli", "-t", "-e", "no", "-f", "NAME,TYPE", "con", "show", "--active"],
                             capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.SubprocessError):
        return []
    res = []
    for line in out.splitlines():
        name, sep, typ = line.rpartition(":")     # unescaped: a name may hold ':', the type never does
        if sep and name and typ in ASK_TYPES:
            res.append((name, typ))
    return res


def read_list():
    """(trusted names, declined names) and the raw lines."""
    try:
        with open(TRUSTED) as f:
            lines = f.read().splitlines()
    except OSError:
        return set(), set(), None
    yes, no = set(), set()
    for ln in lines:
        s = ln.rstrip()
        if not s or s.lstrip().startswith("#"):
            continue
        (no.add(s[1:]) if s.startswith("!") else yes.add(s))
    return yes, no, lines


def write_entry(name, trusted):
    """Set NAME to trusted ("name"), declined ("!name"), or None to remove it. Rewrites the file in place (its
    folder belongs to root, so no temp-and-rename)."""
    if "\n" in name or not name.strip():
        raise ValueError("bad network name")
    with _lock:
        _, _, lines = read_list()
        if lines is None:
            raise OSError(f"{TRUSTED} does not exist: install the firewall part first "
                          "(sudo host/install-host.sh system firewall)")
        keep = [ln for ln in lines if ln.rstrip() not in (name, "!" + name)]
        if trusted is not None:
            keep.append(name if trusted else "!" + name)
        with open(TRUSTED, "r+") as f:
            f.write("\n".join(keep) + "\n")
            f.truncate()


def writable():
    return os.path.exists(TRUSTED) and os.access(TRUSTED, os.W_OK)


def notify_choice(summary, body, actions):
    """Show a notification with buttons and wait; the id of the button clicked, or None if it was closed.

    Talks to the notification server over D-Bus itself instead of running notify-send: Ubuntu 26.04's AppArmor
    profile for notify-send lets it send Notify but not GetCapabilities, and not receive NotificationClosed, so
    libnotify drops the buttons (the notification shows none) and --wait never returns."""
    from gi.repository import Gio, GLib
    ctx = GLib.MainContext.new()            # this runs in a worker thread: its own context, not the default one
    ctx.push_thread_default()
    try:
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        loop = GLib.MainLoop.new(ctx, False)
        state = {"id": None, "choice": None, "early": []}

        def on_signal(_c, _sender, _path, _iface, member, params):
            # Only these two end the wait. GNOME sends ActivationToken just before ActionInvoked: stopping on it
            # loses the click.
            if member not in ("ActionInvoked", "NotificationClosed"):
                return
            args = params.unpack()
            if state["id"] is None:         # arrived before Notify returned our id
                state["early"].append((member, args))
                return
            handle(member, args)

        def handle(member, args):
            if args[0] != state["id"]:
                return
            if member == "ActionInvoked":
                state["choice"] = args[1]
            loop.quit()

        sub = bus.signal_subscribe("org.freedesktop.Notifications", "org.freedesktop.Notifications", None,
                                   "/org/freedesktop/Notifications", None, Gio.DBusSignalFlags.NONE, on_signal)
        try:
            flat = [x for a in actions for x in a]
            r = bus.call_sync("org.freedesktop.Notifications", "/org/freedesktop/Notifications",
                              "org.freedesktop.Notifications", "Notify",
                              GLib.Variant("(susssasa{sv}i)", ("GBOS", 0, "network-wireless-symbolic", summary, body,
                                                                flat, {"urgency": GLib.Variant("y", 2)}, 0)),
                              GLib.VariantType("(u)"), Gio.DBusCallFlags.NONE, -1, None)
            state["id"] = r.unpack()[0]
            for member, args in state["early"]:
                handle(member, args)
            if not loop.is_running() and state["choice"] is None and not any(
                    m == "NotificationClosed" and a[0] == state["id"] for m, a in state["early"]):
                loop.run()          # urgency critical: it stays up until answered or closed
        finally:
            bus.signal_unsubscribe(sub)
        return state["choice"]
    finally:
        ctx.pop_thread_default()


def ask(name, typ):
    """Show the question; True if a choice was made (and recorded), False if the notification was just closed."""
    what = "Wi-Fi network" if typ == "802-11-wireless" else "wired network"
    body = (f"Your phone can't reach this laptop on the {what} \u201c{name}\u201d until you trust it. "
            "Trust only your own networks (home, work, your phone's hotspot), not caf\u00e9s, hotels or airports.")
    try:
        choice = notify_choice("Phone link paused on this network", body,
                               [("trust", "Trust this network"), ("no", "Not this one")])
    except Exception as e:                  # no session bus, no notification server, no PyGObject
        log(f"could not show the question: {e}")
        return False
    if choice not in ("trust", "no"):
        return False
    try:
        write_entry(name, choice == "trust")
        log(f"{name}: {'trusted' if choice == 'trust' else 'not trusted'} (your choice)")
    except (OSError, ValueError) as e:
        log(f"could not record {name}: {e}")
        subprocess.run(["notify-send", "-a", "GBOS", "Could not save that choice", str(e)])
    return True


def watch():
    asking = set()          # networks with a notification up now
    closed = set()          # notification closed without a choice: not again until we leave and rejoin

    check_lock = threading.Lock()   # the minute tick and nmcli events both call check

    def check():
        with check_lock:
            _check()

    def _check():
        if not writable():
            return
        yes, no, _ = read_list()
        now = active()
        closed.intersection_update(n for n, _ in now)
        for name, typ in now:
            if name in yes or name in no or name in asking or name in closed:
                continue
            asking.add(name)

            def run(n=name, t=typ):
                try:
                    if not ask(n, t):
                        closed.add(n)
                finally:
                    asking.discard(n)
            threading.Thread(target=run, daemon=True).start()

    def tick():                 # also catches the list becoming ours (firewall installed) without a network change
        while True:
            time.sleep(60)
            check()

    if not writable():
        log(f"{TRUSTED} is missing or not writable by this user: waiting (sudo host/install-host.sh system firewall)")
    check()
    threading.Thread(target=tick, daemon=True).start()
    while True:
        try:
            mon = subprocess.Popen(["nmcli", "monitor"], stdout=subprocess.PIPE, text=True)
        except OSError:
            time.sleep(30)
            continue
        for _ in mon.stdout:
            time.sleep(2)           # a switch prints several lines; let it settle
            check()
        mon.wait()
        time.sleep(5)


def current_name():
    names = [n for n, _ in active()]
    if len(names) != 1:
        sys.exit("connected to " + (", ".join(names) or "no Wi-Fi or wired network") + ": name one")
    return names[0]


def main(argv):
    cmd = argv[1] if len(argv) > 1 else "list"
    if cmd == "watch":
        watch()
    elif cmd == "list":
        yes, no, lines = read_list()
        if lines is None:
            sys.exit(f"{TRUSTED} does not exist (firewall part not installed)")
        now = {n for n, _ in active()}
        for n in sorted(yes | no | now):
            state = "trusted" if n in yes else "not trusted" if n in no else "not decided (closed)"
            print(f"{'*' if n in now else ' '} {n}: {state}")
        print("(* = connected now)")
    elif cmd in ("trust", "untrust"):
        name = argv[2] if len(argv) > 2 else current_name()
        write_entry(name, cmd == "trust")
        print(f"{name}: {'trusted' if cmd == 'trust' else 'not trusted'}; the firewall applies it within seconds")
    elif cmd == "forget" and len(argv) > 2:
        write_entry(argv[2], None)
        print(f"{argv[2]}: removed")
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    try:
        main(sys.argv)
    except (OSError, ValueError) as e:
        sys.exit(str(e))
