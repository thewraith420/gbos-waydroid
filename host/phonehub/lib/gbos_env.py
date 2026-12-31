"""Shared runtime configuration for the GBOS Phone Hub host scripts (stdlib only).

Mirror of lib/gbos-env.sh; the two must agree. Values can be overridden from the environment or
~/.config/gbos/gbos.env (KEY=VALUE lines).

    RUN        private runtime dir for locks, pid files, logs, the phone-agent token  ($XDG_RUNTIME_DIR/gbos)
    STATE      persistent cache                                                       (~/.cache/gbos)
    container()  adb address of the Waydroid container
    lan_iface(), lan_ip()   how the phone is reached from this host
    input_allow()           addresses allowed to inject input into the phone

Nothing is kept in /tmp: it is world-writable, and one of the files used to hold the phone-agent token.
"""
import os
import re
import socket
import subprocess
import sys
import threading
import time


def _load_config():
    path = os.environ.get("GB_CONFIG") or os.path.expanduser("~/.config/gbos/gbos.env")
    try:
        with open(path) as f:
            for line in f:
                m = re.match(r"\s*([A-Z_][A-Z0-9_]*)=(.*?)\s*$", line)
                if m and not line.lstrip().startswith("#"):
                    os.environ.setdefault(m.group(1), m.group(2).strip("'\""))
    except OSError:
        pass


_load_config()


def integration_only():
    """True on a GNOME Integration install: the phone link and its windows without GBOS itself (no Waydroid image).
    Set by host/install-host.sh integration as GB_INTEGRATION_ONLY=1 in gbos.env."""
    return os.environ.get("GB_INTEGRATION_ONLY", "") in ("1", "yes", "true")


def _run_dir():
    d = os.environ.get("GB_RUN")
    if not d:
        x = os.environ.get("XDG_RUNTIME_DIR")
        d = os.path.join(x, "gbos") if x else "/tmp/gbos-%d" % os.getuid()
    os.makedirs(d, mode=0o700, exist_ok=True)
    if os.stat(d).st_uid != os.getuid():
        sys.exit("gbos: %s is not owned by you; refusing to use it" % d)
    return d


RUN = _run_dir()
STATE = os.environ.get("GB_STATE") or os.path.join(
    os.environ.get("XDG_CACHE_HOME") or os.path.expanduser("~/.cache"), "gbos")
BRIDGE_IP = os.environ.get("GB_BRIDGE_IP", "192.168.240.1")
FALLBACK_CONTAINER = "192.168.240.112:5555"      # the address Waydroid's documentation uses; last resort only


def run_path(name):
    """Path of a file inside the private runtime dir."""
    return os.path.join(RUN, name)


_container_memo = (0.0, None)


_lxc_start_pid = None


def _is_lxc_start(pid):
    try:
        with open("/proc/%s/cmdline" % pid, "rb") as f:
            argv = f.read().split(b"\0")
    except OSError:
        return False
    return os.path.basename(argv[0]) == b"lxc-start" and b"/var/lib/waydroid/lxc" in argv


def container_running():
    """True while GBOS's container (Waydroid's lxc-start) runs. Read from the process list, never from `waydroid
    status`: each of those asks the root container service, which runs lxc-info for it, and with this polled every few
    seconds the service ran out of file descriptors (FOUND 2026-12-07: "Too many open files" on every stop attempt,
    its status reading STOPPED while Android kept running). The process found is remembered and only checked again, so the
    whole list is read just while GBOS is off."""
    global _lxc_start_pid
    pid = _lxc_start_pid
    if pid is not None and _is_lxc_start(pid):
        return True
    _lxc_start_pid = None
    try:
        pids = [p for p in os.listdir("/proc") if p.isdigit()]
    except OSError:
        return False
    for pid in pids:
        if _is_lxc_start(pid):
            _lxc_start_pid = pid
            return True
    return False


WAYDROID_CGROUP = "/sys/fs/cgroup/lxc.payload.waydroid"


def container_frozen():
    """True while GBOS's container is running and frozen via cgroup v2 freeze."""
    if not container_running():
        return False
    try:
        with open(WAYDROID_CGROUP + "/cgroup.freeze") as f:
            return f.read().strip() == "1"
    except OSError:
        return False


def container_mem_mb():
    """Current cgroup memory usage of the Waydroid container in MB, or None if unavailable."""
    try:
        with open(WAYDROID_CGROUP + "/memory.current") as f:
            return int(f.read().strip()) // 1048576
    except (OSError, ValueError):
        return None


AUTO_SLEEP_FLAG = os.path.join(
    os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config"), "gbos", "auto-sleep")


def sleep_mode_enabled():
    """True when the user has enabled sticky Auto sleep mode."""
    return os.path.exists(AUTO_SLEEP_FLAG)


def sleep_lock_active(stale_after=15.0):
    """True while GBOS is frozen or entering sleep. Clears gb-sleep.lock immediately after external thaw."""
    if container_frozen():
        return True
    p = run_path("gb-sleep.lock")
    try:
        with open(p) as f:
            state = f.read().strip()
        age = time.time() - os.path.getmtime(p)
    except OSError:
        return False
    if state.startswith("frozen") or age > stale_after:
        try:
            os.unlink(p)
        except OSError:
            pass
        return False
    return True


LEASE_FILES = ("/var/lib/misc/dnsmasq.waydroid0.leases", "/var/lib/dnsmasq/dnsmasq.waydroid0.leases")


def _lease_ip():
    """The container's address from the DHCP lease Waydroid's dnsmasq hands it (newest expiry wins), or None.
    Preferred over `waydroid status`, which costs Waydroid's root container service file descriptors it never gives
    back (about 500 calls exhaust it; see lib/gbos-env.sh gb_container)."""
    best = None
    for path in LEASE_FILES:
        try:
            with open(path) as f:
                for line in f:
                    p = line.split()
                    if len(p) >= 3 and p[0].isdigit() and re.fullmatch(r"\d+\.\d+\.\d+\.\d+", p[2]):
                        if best is None or int(p[0]) > best[0]:
                            best = (int(p[0]), p[2])
        except OSError:
            continue
    return best[1] if best else None


def container():
    """adb address of the container, re-asked at most every 20 s so a long-running daemon follows Waydroid
    restarts (the address is handed out by DHCP) without running `waydroid status` on every call."""
    global _container_memo
    if os.environ.get("GB_CONTAINER"):
        return os.environ["GB_CONTAINER"]
    now = time.monotonic()
    if _container_memo[1] and now - _container_memo[0] < (20 if _container_memo[1] == FALLBACK_CONTAINER else 120):
        return _container_memo[1]
    found = FALLBACK_CONTAINER
    lease_ip = _lease_ip()              # no question for the root service at all (see _lease_ip)
    if lease_ip:
        _container_memo = (now, lease_ip + ":5555")
        return _container_memo[1]
    if not container_running():         # nothing to ask about (and no question for the root service)
        _container_memo = (now, found)
        return found
    try:
        out = subprocess.run(["waydroid", "status"], capture_output=True, text=True, timeout=10).stdout
        m = re.search(r"^IP address:\s*(\d+\.\d+\.\d+\.\d+)", out, re.M)
        if m:
            found = m.group(1) + ":5555"
    except (OSError, subprocess.SubprocessError):
        pass
    _container_memo = (now, found)
    return found


def _route_field(field):
    try:
        out = subprocess.run(["ip", "-4", "route", "get", "8.8.8.8"], capture_output=True, text=True,
                             timeout=5).stdout.split()
        return out[out.index(field) + 1]
    except (OSError, subprocess.SubprocessError, ValueError, IndexError):
        return None


def lan_iface():
    return os.environ.get("GB_LAN_IFACE") or _route_field("dev")


def lan_ip():
    ip = _route_field("src")
    if ip:
        return ip
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return None
    finally:
        s.close()


def container_addresses():
    """Every IPv4 address the container may connect from: eth0 on the bridge, plus eth1 when the LAN presence
    (gb-lan) is on. Asked from the running container; empty entries are dropped."""
    cont = container()
    addrs = {cont.split(":")[0]}
    try:
        out = subprocess.run(["adb", "-s", cont, "shell", "ip -4 -o addr show"], capture_output=True, text=True,
                             timeout=8).stdout
        # only the container's real NICs; loopback and its internal virtual addresses never connect to us
        for m in re.finditer(r"^\d+:\s+eth\d+\s+inet (\d+\.\d+\.\d+\.\d+)/", out, re.M):
            addrs.add(m.group(1))
    except (OSError, subprocess.SubprocessError):
        pass
    return addrs


_container_addr_memo = (0.0, frozenset())


def not_the_phone(ip):
    """Why ip can't be the phone ('' if it can): one of this laptop's own addresses, or GBOS (the bridge subnet, or
    the container's LAN address). MEASURED 2026-11-30: a test helper running inside GBOS cast GBOS's own screen to the
    relay, the relay recorded 192.168.240.112 as "the phone", and the link keeper then saw "the phone" as always
    reachable and restarted Play services every 2 minutes for 1.5 hours."""
    global _container_addr_memo
    if not ip:
        return "no address"
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as t:
            t.bind((ip, 0))
        return "this laptop"
    except OSError:
        pass
    if ip.split(".")[:3] == BRIDGE_IP.split(".")[:3]:
        return "GBOS (container bridge)"
    at, addrs = _container_addr_memo
    if time.monotonic() - at > 300:
        addrs = frozenset(container_addresses())
        _container_addr_memo = (time.monotonic(), addrs)
    if ip in addrs:
        return "GBOS (container LAN address)"
    return ""


def input_allow():
    """Peers allowed to inject input into the phone: this host, the container, and anything listed in
    GB_INPUT_ALLOW_EXTRA. Returned as the comma-separated string input_relay.py expects."""
    peers = {"127.0.0.1"} | container_addresses()
    ip = lan_ip()
    if ip:
        peers.add(ip)
    peers |= {a for a in os.environ.get("GB_INPUT_ALLOW_EXTRA", "").split(",") if a}
    return ",".join(sorted(peers))


def bind_when_ready(sock, addr, who):
    """Bind, waiting for the address to exist. The container bridge address (192.168.240.1) only exists while GBOS
    runs; exiting on that made systemd restart a daemon 134 times in 6 h with GBOS off (MEASURED 2026-11-30)."""
    import errno
    import time
    waiting = False
    while True:
        try:
            sock.bind(addr)
            if waiting:
                print(f"[{who}] {addr[0]} is up: listening", flush=True)
            return
        except OSError as e:
            if not waiting:
                why = "waiting for GBOS to start" if e.errno == errno.EADDRNOTAVAIL else str(e)
                print(f"[{who}] can't bind {addr[0]}:{addr[1]} yet ({why}); retrying every 5 s", flush=True)
                waiting = True
            time.sleep(5)


_phone_ip_lock = threading.Lock()


def _read_trimmed(path):
    try:
        with open(path) as f:
            return f.read().strip()
    except OSError:
        return ""


def agent_token(create=False, renew_old=False):
    """The phone link's token, "" if there is none. create: make one if missing. renew_old: also replace one from
    before the link was encrypted (16 hex digits; it crossed the network in clear), which means pairing the phone
    again, so only the pairing step asks for it."""
    path = os.path.join(STATE, "agent-token")
    token = _read_trimmed(path)
    if (create and not token) or (renew_old and len(token) < 32):
        import secrets
        token = secrets.token_hex(16)
        os.makedirs(STATE, exist_ok=True)
        fd = os.open(path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(token + "\n")
        os.replace(path + ".tmp", path)
    return token


def verify_phone_helper(ip, timeout=2.0):
    """True only if ip is our phone helper, proven over its TLS port with the pinned certificate (gbos_files_tls).
    Never sends the token in clear: the older check sent "<token> ping" to the address it was checking, so anything on
    the network that got itself checked (a discovery probe was enough) received the token (FOUND 2026-12-03)."""
    import gbos_files_tls  # here, not at the top: it imports this module
    return gbos_files_tls.phone_proves_identity(ip, _read_trimmed(os.path.join(STATE, "agent-token")), timeout)


HELPER_STATE = "gb-helper-state"      # run file: what phone_rearm.py last did about the phone helper (note_helper there)

_trust_memo = {}             # ip -> (monotonic time, proven?)
_trust_lock = threading.Lock()


def trusted_phone(ip):
    """True if ip is our phone, proven over TLS (verify_phone_helper); a proof is reused for 10 minutes, a failure for
    10 s (so a flood of impostor connections costs one handshake each 10 s). A proven address is also recorded as the
    phone's. Listeners that accept connections "from the phone" use this instead of trusting the source address or a
    shared password."""
    if not ip:
        return False
    now = time.monotonic()
    with _trust_lock:
        m = _trust_memo.get(ip)
        if m and now - m[0] < (600 if m[1] else 10):
            return m[1]
    ok = verify_phone_helper(ip)
    with _trust_lock:
        _trust_memo[ip] = (time.monotonic(), ok)
    if ok:
        record_phone_ip(ip, verify_helper=False)
    return ok


def record_phone_ip(ip, verify_helper=True):
    """Persist the phone's verified LAN IP to both runtime and cache files; return True if updated."""
    if not ip or not re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", ip):
        return False
    octets = ip.split(".")
    if ip.startswith("127.") or not all(0 <= int(o) <= 255 for o in octets):
        return False
    run_file = run_path("gb-appcast-phone-ip")
    state_file = os.path.join(STATE, "phone-ip")
    with _phone_ip_lock:
        if _read_trimmed(run_file) == ip and _read_trimmed(state_file) == ip:
            return False
        if verify_helper and not verify_phone_helper(ip):
            return False
        for path in (run_file, state_file):
            try:
                os.makedirs(os.path.dirname(path), exist_ok=True)
                tmp = f"{path}.tmp.{os.getpid()}"
                with open(tmp, "w") as f:
                    f.write(ip + "\n")
                os.replace(tmp, path)
            except OSError:
                return False
        return True


def ask_pin(what, timeout=180):
    """Ask for the phone's PIN through the GNOME extension's dialog and wait for it: True unlocked, False cancelled
    (or wrong too often), None when the extension is not there to ask (the caller then says so another way). The PIN
    goes from the dialog to the link daemon; it never passes through here."""
    try:
        import gi
        gi.require_version("Gio", "2.0")
        from gi.repository import Gio, GLib
        bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        r = bus.call_sync("org.gnome.Shell", "/io/github/thewraith420/GbosPhoneHub", "io.github.thewraith420.GbosPhoneHub",
                          "AskPin", GLib.Variant("(s)", (what,)), GLib.VariantType("(b)"), Gio.DBusCallFlags.NONE,
                          timeout * 1000, None)
        return bool(r.unpack()[0])
    except Exception:           # no extension (or an older one without AskPin), no session bus
        return None
