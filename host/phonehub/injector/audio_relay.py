#!/usr/bin/env python3
"""Plays the phone's cast audio on this laptop.

The GBOS Cast app (AudioStreamer.java) captures the phone's own playback audio and connects here:
    "GBAUD1 <token> <rate> <channels>\n"  then raw signed 16-bit little-endian interleaved PCM.
Each connection is piped into `pw-cat --playback --raw` (PipeWire). One client at a time: a new connection
replaces the old one, so a restarted cast never has to wait for a stale socket to time out.

Runs on its own (see gb-audio.service in the repo), independent of the cast session, so a session restart
never touches audio and audio never touches the session.

Audio follows the GBOS cast window: the phone keeps streaming whether or not a window is open, so this relay
watches AppCastActivity come and go in the container (activity events from logcat, event-driven and cheap)
and only plays while one is open. A connection that arrives with no window is closed without an "OK";
an open window answers "OK\n" after the header, which is the phone's cue to mute its own speaker. When the
last window closes, the connection is dropped, which un-mutes the phone.

Env: GB_AUDIO_PORT (8101) · GB_AUDIO_LATENCY_MS (60: PipeWire node latency; raise if it crackles)
     GB_AUDIO_DELAY_MS (0: silence prepended on each connection, to line the sound up with the video)
"""
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "..", "lib"))
import gbos_env  # noqa: E402  shared runtime config: private run dir, container/LAN discovery
import gbos_files_tls  # noqa: E402  TLS for what the phone sends us
import os
import re
import socket
import subprocess
import sys
import threading
import time

PORT = int(os.environ.get("GB_AUDIO_PORT", "8101"))
LATENCY_MS = int(os.environ.get("GB_AUDIO_LATENCY_MS", "60"))
DELAY_MS = int(os.environ.get("GB_AUDIO_DELAY_MS", "0"))
TOKEN = "gbos-cast-v1"          # same value as CaptureService.INPUT_TOKEN
ACT = "com.google.ambient.streaming/.multidevicesync.appcast.receiver.AppCastActivity"
OFFSTAGE_PID_FILE = gbos_env.run_path("gb-offstage-viewer.pid")
OFFSTAGE_DIR = gbos_env.run_path("offstage")

lock = threading.Lock()
current = {"conn": None, "proc": None, "mode": None}
changed = threading.Condition()  # notified when a cast or phone window opens or closes
offstage = {"open": False}      # kept by watch_offstage
LIFE_S, LIFE_SLOW_S = 2, 15     # between the "." that tell a waiting phone we are here; slow: the phone agreed to it
SLOW_OK = b"wwww"               # its agreement (one stereo sample long, should one ever end up in the sound)
ASK_FAILURES = 5                # recounts in a row that GBOS did not answer before its windows count as closed
windows = {"n": 0}              # live AppCastActivity instances (a re-skin briefly has two)


def offstage_open():
    """True while any standalone libadwaita Offstage viewer process is alive."""
    candidates = [OFFSTAGE_PID_FILE]
    try:
        for name in os.listdir(OFFSTAGE_DIR):
            if name.endswith(".pid"):
                candidates.append(os.path.join(OFFSTAGE_DIR, name))
    except OSError:
        pass
    for path in candidates:
        try:
            pid = int(open(path).read().strip())
            if pid > 0:
                os.kill(pid, 0)
                return True
        except (OSError, ValueError):
            pass
    return False


def desired_mode():
    """Return 'OK' for Waydroid App Cast, 'OA' for standalone Offstage audio, or None if idle."""
    if windows["n"] > 0:
        return "OK"
    if offstage["open"]:
        return "OA"
    return None


def adb(*args, timeout=15):
    return subprocess.run(["adb", "-s", gbos_env.container(), *args], capture_output=True, text=True, timeout=timeout).stdout


def drop_current(why):
    with lock:
        conn, proc = current["conn"], current["proc"]
    if conn is not None:
        log(f"dropping the audio link: {why}")
        try:
            conn.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass


def set_windows(n, why):
    was = windows["n"]
    windows["n"] = max(0, n)
    publish_windows()
    with changed:
        changed.notify_all()
    if (was > 0) != (windows["n"] > 0):
        log(f"cast window {'OPEN' if windows['n'] else 'CLOSED'} ({why})")
        with lock:
            cur_mode = current["mode"]
        if not windows["n"] or (windows["n"] > 0 and cur_mode == "OA"):
            drop_current("cast window mode changed")


def count_windows():
    """AppCastActivity count straight from the container; 0 while GBOS is off or asleep, None if it can't be asked.
    grep -c always prints a number, so no output means adb failed. That used to read as 0: one adb hiccup closed the
    audio link, and Continue On then closed the app on the phone."""
    if not gbos_env.container_running() or gbos_env.container_frozen():
        return 0
    try:
        out = adb("shell", "dumpsys activity activities | grep -c 'ActivityRecord{.*AppCastActivity'", timeout=8).strip()
        return int(out) if out else None
    except Exception:
        return None


def reconcile_windows():
    """Recount the windows every few seconds and correct the event-driven count when it drifts. MEASURED 2026-11-28:
    after a run of App Cast session restarts the logcat event stream went silent without ending; the count stayed
    at 'open' for half an hour, the phone kept its panel dark after the cast window closed, and its audio link up."""
    failures = 0
    while True:
        # Every 4 s while a window is believed open (a missed close keeps the phone's panel dark), every 20 s otherwise
        # (a missed open only delays audio): each recount is an adb + dumpsys round trip.
        time.sleep(4 if windows["n"] > 0 else 20)
        n = count_windows()
        failures = failures + 1 if n is None else 0
        if failures >= ASK_FAILURES:            # still not answering: do not hold the phone's panel dark for it
            n = 0
        if n is not None and (n > 0) != (windows["n"] > 0):
            set_windows(n, "recount")


def watch_windows():
    """Follow activity lifecycle events in the container; reconnects if adb or the container goes away."""
    ev = re.compile(r"(wm_create_activity|wm_destroy_activity|am_proc_died)\b.*")
    while True:
        try:
            n = count_windows()
            if n is not None:
                set_windows(n, "initial state")
            p = subprocess.Popen(
                ["adb", "-s", gbos_env.container(), "logcat", "-b", "events", "-T", "1", "-v", "brief",
                 "wm_create_activity:I", "wm_destroy_activity:I", "am_proc_died:I", "*:S"],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, bufsize=1)
            for line in p.stdout:
                m = ev.search(line)
                if not m:
                    continue
                if "com.google.ambient.streaming" not in line:
                    continue
                if m.group(1) == "wm_create_activity" and "AppCastActivity" in line:
                    set_windows(windows["n"] + 1, "activity created")
                elif m.group(1) == "wm_destroy_activity" and "AppCastActivity" in line:
                    set_windows(windows["n"] - 1, "activity destroyed")
                elif m.group(1) == "am_proc_died" and "com.google.ambient.streaming," in line:
                    set_windows(0, "ambient process died")
            p.wait()
        except Exception as e:
            log(f"window watcher: {type(e).__name__}: {e}")
        time.sleep(5)


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}][audio] {msg}", flush=True)


def private_peer(ip):
    if ip.startswith(("10.", "192.168.", "127.")):
        return True
    return ip.startswith("172.") and 16 <= int(ip.split(".")[1]) <= 31


def read_header(conn):
    buf = b""
    conn.settimeout(5)
    while b"\n" not in buf and len(buf) < 256:
        chunk = conn.recv(1)
        if not chunk:
            return None
        buf += chunk
    return buf.decode("ascii", "replace").strip()


def watch_offstage():
    """Poll standalone Offstage viewer PID so audio attaches/drops cleanly without Waydroid AppCastActivity. While none is
    open, the pid files are only read after one came or went (and for 5 s after: it is created first, written next)."""
    was = False
    stamp, read_until = None, 0.0
    while True:
        now_stamp = (mtime_ns(OFFSTAGE_DIR), mtime_ns(OFFSTAGE_PID_FILE))
        if now_stamp != stamp:
            stamp, read_until = now_stamp, time.monotonic() + 5
        is_open = offstage_open() if was or time.monotonic() < read_until else False
        if is_open != was:
            was = offstage["open"] = is_open
            with changed:
                changed.notify_all()
            log(f"offstage viewer {'OPEN' if is_open else 'CLOSED'}")
            if not is_open and windows["n"] <= 0:
                drop_current("offstage viewer closed")
        time.sleep(0.25)


def mtime_ns(path):
    try:
        return os.stat(path).st_mtime_ns
    except OSError:
        return None


def wait_for_window(conn):
    """No cast window yet: hold this connection and answer 'OK' or 'OA' the moment one opens, sending '.' meanwhile so
    the phone knows the laptop is alive: every 15 s once the phone has answered our 'w' (helper v65), else every 2 s,
    because an older helper gives up after 6. The phone used to reconnect every 500 ms to ask again (~120 connections a
    minute, around the clock, while idle). An older phone helper reads the dots as a refusal and reconnects as before."""
    last, every = 0.0, LIFE_S
    try:
        conn.sendall(b"w")
        conn.setblocking(False)
    except OSError:
        return None
    while True:
        if every == LIFE_S:
            try:
                said = conn.recv(len(SLOW_OK))
                if not said:
                    return None
                if said == SLOW_OK:
                    every = LIFE_SLOW_S
            except BlockingIOError:
                pass
            except OSError:
                return None
        mode = desired_mode()
        if mode is not None:
            return mode
        now = time.time()
        if now - last >= every:
            last = now
            try:
                conn.sendall(b".")
            except OSError:
                return None
        with changed:
            if desired_mode() is None:
                changed.wait(max(0.01, last + every - time.time()))


def heartbeat(conn):
    while True:
        time.sleep(1.0)
        try:
            conn.sendall(b"\x00")
        except OSError:
            return


def publish_windows():
    """Write the cast-window count to a run file: gb_continuity reads it instead of asking the container over adb
    every 2 s."""
    try:
        path = gbos_env.run_path("gb-appcast-windows")
        tmp = path + ".tmp"
        with open(tmp, "w") as f:
            f.write(f"{windows['n']}\n")
        os.replace(tmp, path)
    except OSError:
        pass


def serve(conn, addr):
    ip = addr[0]
    proc = None
    try:
        if not private_peer(ip):
            log(f"refused {ip}: not a LAN address")
            return
        if not gbos_env.trusted_phone(ip):
            # The header's password is shared and public; the sender must be our proven phone.
            log(f"refused {ip}: not our phone")
            return
        conn = gbos_files_tls.accept_link(conn)
        hdr = read_header(conn)
        parts = (hdr or "").split()
        if len(parts) != 4 or parts[0] != "GBAUD1" or parts[1] != TOKEN:
            log(f"refused {ip}: bad header {hdr!r}")
            return
        rate, channels = int(parts[2]), int(parts[3])
        if not (8000 <= rate <= 192000 and 1 <= channels <= 8):
            log(f"refused {ip}: odd format {rate} Hz x{channels}")
            return
        mode = desired_mode() or wait_for_window(conn)
        if mode is None:
            return                      # the phone hung up while there was no cast window
        conn.settimeout(5)              # wait_for_window leaves it non-blocking
        with lock:
            old_conn, old_proc = current["conn"], current["proc"]
            current.update(conn=conn, proc=None, mode=mode)
        # a new cast replaces the old one at once
        for obj, how in ((old_conn, "close"), (old_proc, "kill")):
            if obj is not None:
                try:
                    getattr(obj, how)()
                except Exception:
                    pass
        conn.sendall((mode + "\n").encode("ascii"))  # the phone mutes its own speaker only after this
        # Heartbeat: one byte a second for as long as this window's link lives. If the laptop sleeps or drops off the
        # network the phone stops hearing it and, within ~3 s, treats the window as closed (panel back on, re-lock,
        # video paused) instead of waiting minutes for TCP to give up.
        threading.Thread(target=heartbeat, args=(conn,), daemon=True).start()
        log(f"{ip} connected ({mode}): {rate} Hz x{channels} -> pw-cat (latency {LATENCY_MS} ms, delay {DELAY_MS} ms)")
        conn.settimeout(None)
        total = 0
        first = True
        while True:
            data = conn.recv(8192)
            if not data:
                break
            if first:
                first = False
                if data.startswith(SLOW_OK):    # its answer to the "w", when a window opened just then
                    data = data[len(SLOW_OK):]
                    if not data:
                        continue
            if proc is None:
                proc = subprocess.Popen(
                    ["pw-cat", "--playback", "--raw", "--format", "s16", "--rate", str(rate),
                     "--channels", str(channels), "--latency", f"{LATENCY_MS}ms",
                     "--media-role", "Movie", "-"],
                    stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                with lock:
                    if current["conn"] is conn:
                        current["proc"] = proc
                if DELAY_MS:
                    proc.stdin.write(b"\0" * (rate * channels * 2 * DELAY_MS // 1000))
            total += len(data)
            proc.stdin.write(data)
            proc.stdin.flush()
        log(f"{ip} closed after {total // 1024} KiB")
    except (BrokenPipeError, ConnectionError, OSError) as e:
        log(f"{ip} ended: {type(e).__name__}: {e}")
    finally:
        try:
            conn.close()
        except Exception:
            pass
        with lock:
            if current["conn"] is conn:
                current.update(conn=None, proc=None, mode=None)
        if proc is not None:
            try:
                proc.stdin.close()
                proc.wait(timeout=2)
            except Exception:
                proc.kill()


def main():
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    srv.listen(4)
    threading.Thread(target=watch_windows, daemon=True).start()
    threading.Thread(target=reconcile_windows, daemon=True).start()
    threading.Thread(target=watch_offstage, daemon=True).start()
    publish_windows()               # the count from before a restart may be stale; the recount follows
    log(f"listening on :{PORT} (pw-cat latency {LATENCY_MS} ms, delay {DELAY_MS} ms)")
    while True:
        conn, addr = srv.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        threading.Thread(target=serve, args=(conn, addr), daemon=True).start()


if __name__ == "__main__":
    sys.exit(main())
