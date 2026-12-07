#!/usr/bin/env python3
"""Find the phone and set it up, with no addresses or codes to type.

    gb-phone-pair.py --work W                  find (or QR-pair) the phone, then run gb-phone-setup.sh on it
    gb-phone-pair.py --work W --name N --password P    the same, for a QR code someone else shows (the installer)

On the phone first: Settings > Developer options > Wireless debugging ON (phone and PC on the same Wi-Fi).

1. A phone this PC is already paired with is found by its own announcement on the network and connected to.
2. Otherwise the QR code is shown (in this terminal when run by hand); on the phone tap "Pair device with QR code" on
   the Wireless debugging screen and scan it. The PC then finds the phone, pairs, and connects.
3. gb-phone-setup.sh runs on the phone it connected to (every other argument is passed on to it).
"""
import argparse
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "lib"))
import gbos_adb_pair as ap  # noqa: E402


def say(msg):
    print(msg, flush=True)


def adb_connect(ip, port):
    r = subprocess.run(["adb", "connect", "%s:%d" % (ip, port)], capture_output=True, text=True, timeout=15)
    out = (r.stdout + r.stderr).strip()
    if not out.startswith(("connected", "already connected")):
        return False
    # "connected" is printed before the key check: an unpaired phone shows up as unauthorized/offline
    state = subprocess.run(["adb", "-s", "%s:%d" % (ip, port), "get-state"], capture_output=True, text=True,
                           timeout=10).stdout.strip()
    if state != "device":
        subprocess.run(["adb", "disconnect", "%s:%d" % (ip, port)], capture_output=True, timeout=10)
        return False
    return True


def known_phone():
    """The phone this PC was last linked with (the services record it), or ""."""
    state = os.environ.get("GB_STATE") or os.path.join(os.environ.get("XDG_CACHE_HOME") or
                                                       os.path.expanduser("~/.cache"), "gbos")
    try:
        return open(os.path.join(state, "phone-ip")).read().strip()
    except OSError:
        return ""


def print_qr(payload):
    try:
        import qrcode
    except ImportError:
        say("(python3-qrcode is not installed, so the QR code cannot be shown here: sudo apt install python3-qrcode)")
        return False
    q = qrcode.QRCode(border=2)
    q.add_data(payload)
    q.make(fit=True)
    q.print_ascii(invert=True)
    return True


def main():
    ap_ = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap_.add_argument("--name")
    ap_.add_argument("--password")
    ap_.add_argument("--timeout", type=int, default=180, help="seconds to wait for the QR code to be scanned")
    a, rest = ap_.parse_known_args()

    say("== looking for the phone (Wireless debugging must be on)")
    phones = ap.phones_announcing()
    prefer = known_phone()
    phones.sort(key=lambda p: p[0] != prefer)
    for ip, port in phones:
        if adb_connect(ip, port):
            say("found the phone at %s:%d (already paired with this PC)" % (ip, port))
            return setup(ip, port, rest)
    if phones:
        say("a phone announces Wireless debugging, but this PC is not paired with it yet: pairing by QR code")
    else:
        say("no phone announces Wireless debugging yet: pairing by QR code")

    name, password = a.name, a.password
    if not (name and password):
        name, password = ap.new_qr_secret()
        say("")
        say("On the phone: Settings > Developer options > Wireless debugging (tap the words) > Pair device with QR")
        say("code, and scan this from there (not with the camera app, which reads it as a Wi-Fi network):")
        print_qr(ap.qr_payload(name, password))
    say("== waiting for the phone to scan the QR code (up to %d s)" % a.timeout)
    found = ap.wait_for_pairing(name, a.timeout)
    if not found:
        say("No phone scanned the code in time. Is the phone on the same Wi-Fi as this PC, with Wireless debugging "
            "on? Then try again.")
        return 1
    ip, pport = found
    ok, out = ap.adb_pair(ip, pport, password)
    if not ok:
        say("pairing failed: " + out)
        return 1
    say("paired with the phone at %s" % ip)
    say("== finding its debugging port")
    port = ap.connect_port(ip)
    if not port or not adb_connect(ip, port):
        say("Paired, but the phone's debugging port was not found. On the phone, the Wireless debugging screen shows "
            "\"IP address & Port\": run  gb-phone-setup.sh --connect IP:PORT  with it.")
        return 1
    say("connected to %s:%d" % (ip, port))
    return setup(ip, port, rest)


def setup(ip, port, rest):
    sys.stdout.flush()
    os.execv(os.path.join(HERE, "gb-phone-setup.sh"),
             [os.path.join(HERE, "gb-phone-setup.sh"), "--connect", "%s:%d" % (ip, port)] + rest)


if __name__ == "__main__":
    sys.exit(main())
