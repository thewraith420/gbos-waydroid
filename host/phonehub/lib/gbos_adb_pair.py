"""Finding and pairing the phone's wireless debugging without typing addresses or codes.

Android's Wireless debugging can pair by QR code: the PC shows "WIFI:T:ADB;S:<name>;P:<password>;;", the phone scans
it and announces a pairing service named <name> on the local network (mDNS, _adb-tls-pairing._tcp), and the PC pairs
with that address and the password (`adb pair`). Afterwards the phone announces its debugging port
(_adb-tls-connect._tcp), so the PC can connect without being told the address either.

adb has its own mDNS client, but it finds nothing on many hosts (the laptop this was written on among them), so this
asks the network itself: one multicast question with the "answer me directly" bit set, the replies parsed here.
"""
import secrets
import socket
import struct
import subprocess
import time

PAIRING = "_adb-tls-pairing._tcp.local"
CONNECT = "_adb-tls-connect._tcp.local"


def new_qr_secret():
    """(service name, password) for one QR pairing. The name is how we tell our phone's announcement from others."""
    return "gbos-" + secrets.token_hex(4), secrets.token_hex(8)


def qr_payload(name, password):
    return "WIFI:T:ADB;S:%s;P:%s;;" % (name, password)


def _enc_name(name):
    return b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\x00"


def _read_name(pkt, off):
    """(name, offset after it) with DNS compression followed; ("", len) on a malformed packet."""
    labels, jumped, end, hops = [], False, off, 0
    while off < len(pkt):
        ln = pkt[off]
        if ln == 0:
            if not jumped:
                end = off + 1
            return ".".join(labels), end
        if (ln & 0xC0) == 0xC0:
            if off + 1 >= len(pkt):
                break
            if not jumped:
                end = off + 2
            off = ((ln & 0x3F) << 8) | pkt[off + 1]
            jumped = True
            hops += 1
            if hops > 32:
                break
            continue
        labels.append(pkt[off + 1:off + 1 + ln].decode("utf-8", "replace"))
        off += 1 + ln
    return "", len(pkt)


def _parse(pkt):
    """[(instance name, port, target host)] from SRV records, and {host: ipv4} from A records."""
    if len(pkt) < 12:
        return [], {}
    _, _, qd, an, ns, ar = struct.unpack_from("!HHHHHH", pkt, 0)
    off = 12
    for _ in range(qd):
        off = _read_name(pkt, off)[1] + 4
    srv, a = [], {}
    for _ in range(an + ns + ar):
        owner, off = _read_name(pkt, off)
        if off + 10 > len(pkt):
            break
        rtype, _, _, rdlen = struct.unpack_from("!HHIH", pkt, off)
        off += 10
        end = off + rdlen
        if end > len(pkt):
            break
        if rtype == 33 and rdlen >= 6:
            port = struct.unpack_from("!H", pkt, off + 4)[0]
            target = _read_name(pkt, off + 6)[0]
            srv.append((owner, port, target))
        elif rtype == 1 and rdlen == 4:
            a[owner] = ".".join(str(b) for b in pkt[off:off + 4])
        off = end
    return srv, a


def browse(service, timeout=1.5, unicast_to=None):
    """[(instance, ip, port)] announced for `service` on this network. The instance is the first label of the SRV
    owner name (for a QR pairing: the name in the QR code)."""
    q = struct.pack("!HHHHHH", 0, 0, 1, 0, 0, 0) + _enc_name(service) + struct.pack("!HH", 12, 0x8001)
    found = []
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        for dest in ["224.0.0.251"] + ([unicast_to] if unicast_to else []):
            try:
                s.sendto(q, (dest, 5353))
            except OSError:
                pass
        deadline = time.monotonic() + timeout
        while (rem := deadline - time.monotonic()) > 0:
            s.settimeout(rem)
            try:
                data, peer = s.recvfrom(9000)
            except OSError:
                break
            srv, a = _parse(data)
            for owner, port, target in srv:
                if not owner.endswith(service):
                    continue
                inst = owner[:-len(service)].rstrip(".")
                ip = a.get(target) or peer[0]
                if (inst, ip, port) not in found:
                    found.append((inst, ip, port))
    finally:
        s.close()
    return found


def wait_for_pairing(name, timeout=180, say=print):
    """(ip, port) of the phone that scanned the QR code named `name`, or None after `timeout` seconds."""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        for inst, ip, port in browse(PAIRING, timeout=1.0):
            if inst == name:
                return ip, port
    return None


def adb_pair(ip, port, password):
    r = subprocess.run(["adb", "pair", "%s:%d" % (ip, port), password], capture_output=True, text=True, timeout=30)
    out = (r.stdout + r.stderr).strip()
    return "uccessfully" in out, out


def connect_port(ip, timeout=20):
    """The phone's wireless debugging port, from its own announcement; None if it does not announce one in time."""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        for _inst, found_ip, port in browse(CONNECT, timeout=1.0, unicast_to=ip):
            if found_ip == ip:
                return port
    return None


def phones_announcing(timeout=2.0):
    """[(ip, port)] of every phone on this network announcing wireless debugging right now."""
    seen = []
    for _inst, ip, port in browse(CONNECT, timeout=timeout):
        if (ip, port) not in seen:
            seen.append((ip, port))
    return seen
