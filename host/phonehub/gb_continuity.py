#!/usr/bin/env python3
"""gb_continuity.py — Host-side Android 17 Task Continuity ("Continue on") bridge.

Accepts a RawTransport TCP connection from com.gbos.continuity.Main inside the
Waydroid container (port 8095 on the bridge interface), polls the paired phone's
live foreground app via gb-touch.jar's `fg` verb, broadcasts TaskStackBroadcastMessage
frames into GBOS's native TaskContinuityManagerService, and handles incoming
HandoffRequestMessage clicks by opening that exact phone app live in App Cast
(`OPEN_APP <pkg>`) and clearing the Continue pill so it doesn't duplicate the
active App Cast taskbar icon.
"""
import os
import re
import shlex
import socket
import struct
import threading
import time
from pathlib import Path

MSG_ONEWAY_TASK_CONTINUITY = 0x43678884

# The phone's cast helper answers this while an Offstage window is open but its virtual display has no app left.
OFFSTAGE_EMPTY = "offstage-empty"

IGNORED_PACKAGES = {
    "",
    "none",
    "offstage-desktop",
    "android",
    "com.android.systemui",
    "com.android.launcher3",
    "com.google.android.apps.nexuslauncher",
    "com.gbos.cast",
    "com.android.permissioncontroller",
    "com.google.android.permissioncontroller",
    "com.google.android.packageinstaller",
    "com.android.intentresolver",
}

EMPTY_PERSISTABLE_BUNDLE = b"<bundle></bundle>\n"


# ── Minimal protobuf encoder/decoder for TaskContinuityMessage ───────────────

def _varint(n):
    out = bytearray()
    n = int(n)
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def _pb_varint(field, val):
    return _varint((field << 3) | 0) + _varint(val)


def _pb_bytes(field, data):
    if isinstance(data, str):
        data = data.encode("utf-8")
    return _varint((field << 3) | 2) + _varint(len(data)) + data


def _read_varint(buf, pos):
    val = 0
    shift = 0
    while pos < len(buf):
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7
    raise ValueError("truncated varint")


def _parse_fields(buf):
    pos = 0
    fields = []
    while pos < len(buf):
        key, pos = _read_varint(buf, pos)
        field_num = key >> 3
        wire_type = key & 7
        if wire_type == 0:
            val, pos = _read_varint(buf, pos)
            fields.append((field_num, wire_type, val))
        elif wire_type == 2:
            ln, pos = _read_varint(buf, pos)
            val = buf[pos : pos + ln]
            pos += ln
            fields.append((field_num, wire_type, val))
        elif wire_type == 1:
            val = buf[pos : pos + 8]
            pos += 8
            fields.append((field_num, wire_type, val))
        elif wire_type == 5:
            val = buf[pos : pos + 4]
            pos += 4
            fields.append((field_num, wire_type, val))
        else:
            break
    return fields


def build_task_stack_broadcast(task_id=None, package_name=None):
    if not task_id or not package_name:
        stack_msg = _pb_varint(1, 1)  # is_stack_empty = true
    else:
        # HandoffOptions: is_handoff_enabled=true, require_package_installed=false
        handoff_opts = _pb_varint(1, 1) + _pb_varint(2, 0)
        now_ms = int(time.time() * 1000)
        remote_task = (
            _pb_varint(1, task_id)
            + _pb_bytes(2, package_name)
            + _pb_varint(3, 1)  # is_in_foreground = true
            + _pb_varint(4, now_ms)
            + _pb_bytes(5, handoff_opts)
        )
        stack_msg = _pb_varint(1, 0) + _pb_bytes(2, remote_task)
    # TaskContinuityMessage.TASK_STACK_BROADCAST = tag 1
    return _pb_bytes(1, stack_msg)


def build_handoff_result(task_id, component_name=None, status_code=0):
    res = _pb_varint(1, status_code) + _pb_varint(2, task_id)
    if component_name:
        # Note: tag 3 (EXTRAS) MUST be present (valid XML PersistableBundle) or Android 17
        # HandoffActivityDataMessage$Builder.build() throws NPE in system_server.
        activity = (
            _pb_bytes(1, component_name)
            + _pb_bytes(3, EMPTY_PERSISTABLE_BUNDLE)
        )
        res += _pb_bytes(3, activity)
    # TaskContinuityMessage.HANDOFF_REQUEST_RESULT = tag 3
    return _pb_bytes(3, res)


def parse_handoff_request_task_id(payload):
    """If payload is a TaskContinuityMessage containing HandoffRequest (tag 2), return task_id."""
    try:
        for fnum, wtype, val in _parse_fields(payload):
            if fnum == 2 and wtype == 2:
                for sub_f, sub_w, sub_v in _parse_fields(val):
                    if sub_f == 1 and sub_w == 0:
                        return int(sub_v)
    except Exception:
        pass
    return None


def _recv_exact(conn, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


# ── Phone foreground app poller (via gb-touch.jar `fg` verb) ─────────────────

class _PhoneFgClient:
    def __init__(self, gbos_env):
        self.gbos_env = gbos_env
        self._sock = None
        self._port = None
        self._ip = None
        self._token = None
        self._has_close = False
        self._no_fg_until = 0.0
        self._warned_no_fg = False

    def _close(self):
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None

    def _load_phone_creds(self):
        ip = ""
        for p in (Path(self.gbos_env.run_path("gb-appcast-phone-ip")), Path(self.gbos_env.STATE) / "phone-ip"):
            try:
                if p.exists():
                    ip = p.read_text().strip()
                    if ip:
                        break
            except OSError:
                pass
        tok = ""
        try:
            tf = Path(self.gbos_env.STATE) / "agent-token"
            if tf.exists():
                tok = tf.read_text().strip()
        except OSError:
            pass
        return ip, tok

    def _connect(self, ip, tok):
        self._close()
        ports = ([self._port] if self._port else []) + [
            p for p in range(8110, 8130) if p != self._port
        ]
        for port in ports:
            s = None
            try:
                s = socket.create_connection((ip, port), timeout=0.8)
                s.settimeout(1.5)
                s.sendall(f"{tok} ping\n".encode())
                data = b""
                while b"\n" not in data and len(data) < 2048:
                    chunk = s.recv(512)
                    if not chunk:
                        break
                    data += chunk
                reply = data.split(b"\n", 1)[0].decode("utf-8", "replace").strip()
                if reply.startswith("pong"):
                    if "fg" not in reply.split():
                        s.close()
                        self._no_fg_until = time.monotonic() + 30.0
                        if not self._warned_no_fg:
                            print("[gb-continuity] phone gb-touch.jar lacks 'fg' verb; re-arm phone to enable live sync", flush=True)
                            self._warned_no_fg = True
                        return False
                    self._sock = s
                    self._port = port
                    self._ip = ip
                    self._token = tok
                    self._has_close = "close" in reply.split()
                    self._warned_no_fg = False
                    print(f"[gb-continuity] connected to phone fg sensor at {ip}:{port} (close={self._has_close})", flush=True)
                    return True
                s.close()
            except OSError:
                if s:
                    try:
                        s.close()
                    except OSError:
                        pass
        return False

    def poll(self):
        """Return foreground package name (str) or None if unavailable/home/locked."""
        if time.monotonic() < self._no_fg_until:
            return None
        ip, tok = self._load_phone_creds()
        if not ip or not tok:
            self._close()
            return None
        if self._sock is None or ip != self._ip or tok != self._token:
            if not self._connect(ip, tok):
                return None
        try:
            self._sock.settimeout(1.5)
            self._sock.sendall(f"{tok} fg\n".encode())
            data = b""
            while b"\n" not in data:
                chunk = self._sock.recv(256)
                if not chunk:
                    raise OSError("eof")
                data += chunk
            line = data.split(b"\n", 1)[0].decode("utf-8", "replace").strip()
            if line.startswith("fg "):
                pkg = line[3:].strip()
                if pkg == OFFSTAGE_EMPTY:
                    return OFFSTAGE_EMPTY
                if pkg in IGNORED_PACKAGES:
                    return None
                if re.fullmatch(r"[A-Za-z0-9._-]{1,256}", pkg):
                    return pkg
            return None
        except OSError:
            self._close()
            return None

    def cast_status(self):
        """Return ShellCast's one-line status using the existing touch connection, or ''."""
        ip, tok = self._load_phone_creds()
        if not ip or not tok:
            return ""
        if self._sock is None or ip != self._ip or tok != self._token:
            if not self._connect(ip, tok):
                return ""
        try:
            self._sock.settimeout(1.5)
            self._sock.sendall(f"{tok} cast status\n".encode())
            data = b""
            while b"\n" not in data:
                chunk = self._sock.recv(512)
                if not chunk:
                    raise OSError("eof")
                data += chunk
            return data.split(b"\n", 1)[0].decode("utf-8", "replace").strip()
        except OSError:
            self._close()
            return ""

    def close_app(self, pkg):
        """Send the phone Home when an App Cast window showing pkg is closed - what you'd do with the phone in hand.
        Not a force-stop (the old `close <pkg>`): that also killed the app's background work, downloads and syncs
        included. The helper delivers Home to the screen the cast was using (its virtual display while Offstage is on,
        else the phone's own), so the phone's screen is left alone when the app wasn't on it."""
        if not pkg or pkg in IGNORED_PACKAGES:
            return False
        ip, tok = self._load_phone_creds()
        if not ip or not tok:
            return False
        if self._sock is None or ip != self._ip or tok != self._token:
            if not self._connect(ip, tok):
                return False
        try:
            self._sock.settimeout(1.5)
            self._sock.sendall(f"{tok} K 0 3 0\n{tok} K 1 3 0\n".encode())
            print(f"[gb-continuity] App Cast closed -> sent Home to phone (was {pkg}; left running)", flush=True)
            return True
        except OSError:
            self._close()
            return False


# ── Continuity Bridge Service ────────────────────────────────────────────────

class ContinuityBridge:
    def __init__(self, gbos_env, run_container_shell, open_app_cb, port=8095, on_candidate=None):
        self._on_candidate = on_candidate    # told the Continue On app (or None) whenever it changes
        self.gbos_env = gbos_env
        self.run_container_shell = run_container_shell
        self.open_app_cb = open_app_cb
        self.host = gbos_env.BRIDGE_IP
        self.port = port

        self._lock = threading.Lock()
        self._conn = None
        self._seq = 1
        self._next_task_id = 100
        self._task_map = {}          # task_id -> package_name
        self._current_pkg = None     # last package broadcast to GBOS
        self._handed_off_pkg = None  # suppress duplicate pill while App Cast is already showing this pkg
        self._appcast_open = False   # tracks AppCastActivity window presence on GBOS
        self._override_pkg = None    # optional manual override for testing
        self._override_until = 0.0
        self._fg_client = _PhoneFgClient(gbos_env)
        self._open_pkg = None        # app the open cast window is showing (closed with the window)
        self._empty_polls = 0        # consecutive "Offstage display empty" answers
        self._no_close = False       # window closed because its app went back to the phone: don't stop it

    def status(self):
        with self._lock:
            return {
                "transport": "attached" if self._conn is not None else "waiting",
                "current_pkg": self._current_pkg,
            }

    def inject_test_pkg(self, pkg, ttl_sec=60.0):
        with self._lock:
            self._override_pkg = pkg if pkg and pkg != "none" else None
            self._override_until = time.monotonic() + ttl_sec if self._override_pkg else 0.0
        self._push_pkg(self._override_pkg)

    def _send_frame_locked(self, msg_type, payload):
        if self._conn is None:
            return False
        seq = self._seq
        self._seq += 1
        hdr = struct.pack(">III", msg_type, seq, len(payload))
        try:
            self._conn.sendall(hdr + payload)
            return True
        except OSError:
            try:
                self._conn.close()
            except OSError:
                pass
            self._conn = None
            return False

    def _push_pkg(self, pkg):
        self._push_pkg_locked(pkg)
        if self._on_candidate is not None:
            self._on_candidate(self._current_pkg)

    def _push_pkg_locked(self, pkg):
        with self._lock:
            if self._conn is None:
                self._current_pkg = pkg or None
                return
            if pkg == self._current_pkg:
                return
            if pkg:
                tid = self._next_task_id
                self._next_task_id += 1
                if self._next_task_id > 9999:
                    self._next_task_id = 100
                self._task_map[tid] = pkg
                if len(self._task_map) > 32:
                    oldest = sorted(self._task_map.keys())[:-16]
                    for k in oldest:
                        self._task_map.pop(k, None)
                payload = build_task_stack_broadcast(tid, pkg)
                if self._send_frame_locked(MSG_ONEWAY_TASK_CONTINUITY, payload):
                    self._current_pkg = pkg
                    print(f"[gb-continuity] broadcast remote task {tid}: {pkg}", flush=True)
            else:
                payload = build_task_stack_broadcast(None, None)
                if self._send_frame_locked(MSG_ONEWAY_TASK_CONTINUITY, payload):
                    self._current_pkg = None
                    print("[gb-continuity] cleared remote task stack", flush=True)

    def _resolve_gbos_activity(self, pkg):
        """Return 'pkg/Activity' if pkg has a launcher activity on GBOS User 10, else None."""
        try:
            r = self.run_container_shell(
                f"pm resolve-activity --brief --user 10 "
                f"-a android.intent.action.MAIN -c android.intent.category.LAUNCHER {shlex.quote(pkg)}"
            )
            if r.returncode != 0:
                return None
            out = r.stdout.decode("utf-8", "replace") if isinstance(r.stdout, (bytes, bytearray)) else str(r.stdout)
            lines = [ln.strip() for ln in out.splitlines() if ln.strip()]
            if lines and "/" in lines[-1] and not lines[-1].startswith("No activity"):
                return lines[-1]
        except Exception as e:
            print(f"[gb-continuity] resolve error for {pkg}: {e}", flush=True)
        return None

    def _handle_handoff(self, task_id):
        with self._lock:
            pkg = self._task_map.get(task_id) or self._current_pkg
        if not pkg:
            print(f"[gb-continuity] handoff request for unknown task {task_id}", flush=True)
            with self._lock:
                self._send_frame_locked(MSG_ONEWAY_TASK_CONTINUITY, build_handoff_result(task_id, None, status_code=1))
            return

        print(f"[gb-continuity] handoff task {task_id} ({pkg}) -> App Cast live session", flush=True)
        # Finish the native handoff cleanly without launching a blank local GBOS app,
        # clear the Continue pill so it doesn't sit next to the running App Cast icon,
        # and open the phone's live app state in App Cast.
        with self._lock:
            self._handed_off_pkg = pkg
            self._send_frame_locked(MSG_ONEWAY_TASK_CONTINUITY, build_handoff_result(task_id, None, status_code=1))
        self._push_pkg(None)
        try:
            self.open_app_cb(pkg)
        except Exception as e:
            print(f"[gb-continuity] App Cast handoff failed for {pkg}: {e}", flush=True)

    def _reader_loop(self, conn):
        try:
            while True:
                hdr = _recv_exact(conn, 12)
                if not hdr:
                    break
                mtype, _mseq, mlen = struct.unpack(">III", hdr)
                body = _recv_exact(conn, mlen) if mlen else b""
                if body is None:
                    break
                if mtype == MSG_ONEWAY_TASK_CONTINUITY:
                    tid = parse_handoff_request_task_id(body)
                    if tid is not None:
                        threading.Thread(
                            target=self._handle_handoff, args=(tid,), daemon=True
                        ).start()
        except OSError:
            pass
        finally:
            with self._lock:
                if self._conn is conn:
                    self._conn = None
                    self._current_pkg = None
            try:
                conn.close()
            except OSError:
                pass
            print("[gb-continuity] container transport disconnected", flush=True)
            if self._on_candidate is not None:
                self._on_candidate(None)

    def _close_cast_window(self):
        """Close the App Cast window in the container (each desktop window is a root task)."""
        try:
            self.run_container_shell(
                "id=$(dumpsys activity activities | grep -m1 -o '#[0-9]* type=standard A=[0-9]*:[.]appCastActivity'"
                " | cut -c2- | cut -d' ' -f1); [ -n \"$id\" ] && am stack remove $id")
        except Exception as e:
            print(f"[gb-continuity] closing the cast window failed: {e}", flush=True)

    def _playing_media_pkg(self):
        """Package currently playing media on the phone (written by gb-phone-bridge), or ''."""
        try:
            with open(self.gbos_env.run_path("gb-phone-media-playing")) as f:
                return f.read().strip()
        except OSError:
            return ""

    def _park_ambient_surface(self):
        time.sleep(1.5)
        if self._is_appcast_open():
            return
        try:
            self.run_container_shell(
                'if [ "$(getprop waydroid.active_apps)" = "com.google.ambient.streaming" ] '
                '&& [ "$(getprop waydroid.open_windows)" = "0" ] '
                '&& ! dumpsys activity activities | grep -q "ActivityRecord{.*AppCastActivity"; then '
                'setprop waydroid.active_apps none; fi'
            )
        except Exception:
            pass

    def _is_appcast_open(self):
        """True if an AppCastActivity window is currently open on GBOS. Read from the count the audio relay publishes
        (it tracks windows anyway); asking the container over adb every 2 s was a steady idle cost."""
        try:
            with open(self.gbos_env.run_path("gb-appcast-windows")) as f:
                return int(f.read().strip() or "0") > 0
        except (OSError, ValueError):
            pass
        try:
            r = self.run_container_shell("dumpsys window windows | grep -q AppCastActivity")
            return r.returncode == 0
        except Exception:
            return self._appcast_open

    def _is_native_offstage_open(self, pkg):
        """True if `pkg` already has a live standalone native Offstage viewer window open."""
        if not pkg:
            return False
        off_dir = self.gbos_env.run_path("offstage")
        candidates = [os.path.join(off_dir, f"{pkg}.pid")]
        if len(pkg) > 50:
            import hashlib
            digest = hashlib.sha1(pkg.encode("utf-8")).hexdigest()[:8]
            candidates.append(os.path.join(off_dir, f"{pkg[:40]}-{digest}.pid"))
        for path in candidates:
            try:
                pid = int(open(path).read().strip())
                if pid > 0:
                    os.kill(pid, 0)
                    return True
            except (OSError, ValueError):
                pass
        return False

    def _poll_loop(self):
        while True:
            time.sleep(0.8 if self._appcast_open else 2.0)
            with self._lock:
                attached = self._conn is not None
                ov_pkg = self._override_pkg if time.monotonic() < self._override_until else None
                if ov_pkg is None:
                    self._override_pkg = None
            if not attached and self._on_candidate is None:
                continue

            # Detect App Cast window close (open -> closed): if the phone isn't already on its
            # home screen, close the cast app on the phone and clear handed-off suppression.
            now_open = self._is_appcast_open() if attached else False
            if self._appcast_open and not now_open:
                with self._lock:
                    self._handed_off_pkg = None
                # Close the app the window was showing - remembered while it was open. Asking the phone now would get
                # its own foreground app (the window is gone), and stop whatever the user has open on the phone.
                if self._open_pkg is not None and not self._no_close:
                    if self._open_pkg == self._playing_media_pkg():
                        print(f"[gb-continuity] App Cast closed -> keeping {self._open_pkg} alive (playing media)", flush=True)
                    else:
                        self._fg_client.close_app(self._open_pkg)
                        self._push_pkg(None)
                self._open_pkg = None
                self._no_close = False
                self._empty_polls = 0
                self._appcast_open = False
                threading.Thread(target=self._park_ambient_surface, daemon=True).start()
                continue
            self._appcast_open = now_open

            if ov_pkg is not None:
                self._push_pkg(ov_pkg)
                continue
            pkg = self._fg_client.poll()
            if pkg == OFFSTAGE_EMPTY:
                # Only close once an app was actually seen in this window (self._open_pkg is not None):
                # a freshly opened window can take 5-6 s to wake Offstage and cold-start its first app,
                # during which the virtual display is legitimately empty.
                if now_open and self._open_pkg is not None:
                    self._empty_polls += 1
                    if self._empty_polls >= 3:
                        print("[gb-continuity] Offstage window has no app left -> closing it", flush=True)
                        self._no_close = True
                        self._close_cast_window()
                continue
            self._empty_polls = 0
            if now_open:
                # With a window open, fg reports the Offstage screen's app: the one that window already shows. Offering
                # it as Continue On too only duplicates the window in the taskbar, so remember it (to close it on the
                # phone with the window) and clear the pill instead.
                if pkg is not None:
                    self._open_pkg = pkg
                self._push_pkg(None)
                continue
            with self._lock:
                if self._handed_off_pkg is not None:
                    if pkg == self._handed_off_pkg:
                        continue
                    self._handed_off_pkg = None
            if self._is_native_offstage_open(pkg):
                self._push_pkg(None)
                continue
            self._push_pkg(pkg)

    def _accept_loop(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.gbos_env.bind_when_ready(srv, (self.host, self.port), "gb-continuity")
        srv.listen(4)
        print(f"[gb-continuity] listening on {self.host}:{self.port} for container RawTransport", flush=True)

        bridge_prefix = self.host.rsplit(".", 1)[0]
        while True:
            try:
                conn, addr = srv.accept()
                if addr[0].rsplit(".", 1)[0] != bridge_prefix:
                    conn.close()
                    continue
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                print(f"[gb-continuity] container transport connected from {addr[0]}:{addr[1]}", flush=True)
                with self._lock:
                    old = self._conn
                    self._conn = conn
                    self._current_pkg = None
                if self._on_candidate is not None:
                    self._on_candidate(None)
                if old is not None:
                    try:
                        old.close()
                    except OSError:
                        pass
                threading.Thread(target=self._reader_loop, args=(conn,), daemon=True).start()
            except OSError:
                time.sleep(0.5)

    def start(self):
        threading.Thread(target=self._accept_loop, daemon=True, name="gb-continuity-accept").start()
        threading.Thread(target=self._poll_loop, daemon=True, name="gb-continuity-poll").start()
