#!/usr/bin/env python3
"""discover_host.py — let the GBOS Cast app find this laptop without typing an IP.

WHY
---
The app used to require the laptop's address and port typed in by hand, and the laptop's LAN
address moves with DHCP. A wrong address fails in the worst way: the phone says "Casting to
192.0.2.10:8098" and nothing ever connects on either side.

HOW
---
The app broadcasts a one-line probe on the LAN; this answers it with the port it should push
video to. The reply's SOURCE ADDRESS is the laptop's current IP, so the app never has to be told
an address, and a DHCP change needs no edit on the phone.

    phone  ->  UDP broadcast :8096   "GBOSCAST? <challenge>"
    laptop ->  UDP unicast back      "GBOSCAST <video_port> <input_port> <hmac>"

The phone helper (v40+) only accepts a reply signed for its challenge: HMAC-SHA256 under the shared token of
"GBOSCAST|<challenge>|<video_port>|<input_port>", so nothing else on the network can pose as this laptop. A probe
without a challenge (the GBOS Cast app, older helpers) still gets the plain reply.

No mDNS: this host has no working mDNS (`adb mdns services` lists nothing), and a plain
broadcast has no daemon dependency on either side.
"""
import hashlib
import hmac
import os
import re
import socket
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "lib"))
import gbos_env  # noqa: E402

PORT = int(os.environ.get("GB_DISCOVER_PORT", "8096"))
VIDEO_PORT = int(os.environ.get("GB_PHONE_VIDEO_PORT", "8098"))
INPUT_PORT = int(os.environ.get("GB_PHONE_INPUT_PORT", "8100"))


_NONCE = re.compile(r"[0-9a-f]{16,64}")


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}][discover] {msg}", flush=True)


def main():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if hasattr(socket, "SO_REUSEPORT"):
        try:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
        except OSError:
            pass
    try:
        s.bind(("0.0.0.0", PORT))
    except OSError as e:
        log(f"bind 0.0.0.0:{PORT} failed ({e}) — already running?")
        return 0
    log(f"listening on 0.0.0.0:{PORT} — replying with video={VIDEO_PORT} input={INPUT_PORT}")
    last_check = {}

    def _maybe_record(ip):
        if gbos_env.record_phone_ip(ip, verify_helper=True):
            log(f"phone IP updated -> {ip}")

    while True:
        try:
            data, addr = s.recvfrom(512)
        except OSError as e:
            log(f"recvfrom: {e}")
            continue
        msg = data.decode("utf-8", "replace").strip()
        if "GBOSCAST" not in msg.upper():
            continue
        parts = msg.split()
        if len(parts) == 2 and _NONCE.fullmatch(parts[1]):
            token = gbos_env._read_trimmed(os.path.join(gbos_env.STATE, "agent-token"))
            if not token:
                continue                        # nothing to sign with: a reply would be refused anyway
            mac = hmac.new(token.encode(), f"GBOSCAST|{parts[1]}|{VIDEO_PORT}|{INPUT_PORT}".encode(),
                           hashlib.sha256).hexdigest()
            reply = f"GBOSCAST {VIDEO_PORT} {INPUT_PORT} {mac}\n".encode()
        else:
            reply = f"GBOSCAST {VIDEO_PORT} {INPUT_PORT}\n".encode()
        try:
            s.sendto(reply, addr)
            log(f"probe from {addr[0]} -> replied video={VIDEO_PORT}")
            peer = addr[0]
            now = time.monotonic()
            if (
                peer != gbos_env._read_trimmed(gbos_env.run_path("gb-appcast-phone-ip"))
                and now - last_check.get(peer, 0.0) >= 10.0
            ):
                last_check[peer] = now
                threading.Thread(target=_maybe_record, args=(peer,), daemon=True).start()
        except OSError as e:
            log(f"reply to {addr}: {e}")


if __name__ == "__main__":
    sys.exit(main())
