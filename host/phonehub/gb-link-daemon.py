#!/usr/bin/env python3
"""gb-link-daemon.py — local control daemon for GBOS Waydroid widget and shortcuts.
Listens strictly on the Waydroid bridge address (default 192.168.240.1) port 8092.
NOTE: unauthenticated by design; any app in the container can ask it to reconnect or open a cast window. The container
gets only the verbs the widget uses (BRIDGE_VERBS); everything else is for this PC (127.0.0.1).
Allows the Waydroid home screen widget to trigger gb-reconnect.sh and query status.
"""
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "lib"))
import gbos_env  # noqa: E402  shared runtime config: private run dir, container/LAN discovery
import gbos_files_tls  # noqa: E402  the phone helper's TLS port (control channel, PIN unlock)
import gb_apps_sync  # noqa: E402  incremental launcher apps + icons pull over TLS
import gb_continuity  # noqa: E402  Android 17 Task Continuity ("Continue on") bridge
import gb_continue_dock  # noqa: E402  Continue On as a launcher in the Linux taskbar
import base64
import hashlib
import json
import os
import re
import shlex
import socket
import subprocess
import threading
import time
from pathlib import Path

HOST = gbos_env.BRIDGE_IP
PORT = 8092
# What the Phone Hub widget in GBOS sends. Every verb was accepted from there until 2026-12-23, so any Android app could
# try PINs on the phone (UNLOCK), ring it, or shut GBOS down.
BRIDGE_VERBS = frozenset(("STATUS", "RECONNECT", "LAUNCH_APPCAST", "OPEN_PHONE_HOME"))
CONTINUITY_PORT = int(os.environ.get("GB_CONTINUITY_PORT", "8095"))
RECONNECT_SCRIPT = Path(__file__).resolve().parent / "gb-reconnect.sh"
_continuity = None


def _cached_cds_state(max_age=20):
    """'connected'/'disconnected' from the keeper's gb-cds-state file if it is fresh, else None."""
    try:
        st, ts = open(gbos_env.run_path("gb-cds-state")).read().split()
        if time.time() - int(ts) <= max_age and st in ("connected", "disconnected"):
            return st
    except (OSError, ValueError):
        pass
    return None


def _phone_battery():
    """'82 charging' / '15 discharging' from gb-phone-bridge's last poll, or None if older than 3 minutes."""
    f = gbos_env.run_path("gb-phone-battery")
    try:
        if time.time() - os.path.getmtime(f) > 180:
            return None
        return open(f).read().strip() or None
    except OSError:
        return None


def _phone_devices():
    """The Bluetooth devices connected to the phone that report a battery (gb-phone-bridge's last poll, see
    gb_phone_extras), or None if that is older than 3 minutes (phone gone, or a helper older than v59)."""
    f = gbos_env.run_path("gb-phone-devices")
    try:
        if time.time() - os.path.getmtime(f) > 180:
            return None
        with open(f) as fh:
            devices = json.load(fh)
        return devices if isinstance(devices, list) else None
    except (OSError, ValueError):
        return None


_wd_cache = {"t": 0.0, "v": False}


def _waydroid_running(max_age=5.0):
    """True when the Waydroid session is RUNNING (cached briefly to keep 5 s status polling cheap)."""
    if gbos_env.integration_only():
        return False                   # GNOME Integration install: no Waydroid to ask
    now = time.monotonic()
    if now - _wd_cache["t"] < max_age:
        return _wd_cache["v"]
    # the container's process, not `waydroid status`: see gbos_env.container_running (and a session reading RUNNING
    # with its container gone is not GBOS running either)
    up = gbos_env.container_running()
    _wd_cache["v"] = up
    _wd_cache["t"] = now
    return up


def _live_offstage_count():
    """Number of currently alive standalone native Offstage viewer processes."""
    pids = set()
    off_dir = gbos_env.run_path("offstage")
    candidates = [gbos_env.run_path("gb-offstage-viewer.pid")]
    try:
        for name in os.listdir(off_dir):
            if name.endswith(".pid"):
                candidates.append(os.path.join(off_dir, name))
    except OSError:
        pass
    for path in candidates:
        try:
            pid = int(open(path).read().strip())
            if pid > 0:
                os.kill(pid, 0)
                pids.add(pid)
        except (OSError, ValueError):
            pass
    return len(pids)


def get_status():
    absent = gbos_env.integration_only()
    wd_up = False if absent else _waydroid_running()
    wd_frozen = wd_up and gbos_env.container_frozen()
    if not absent:
        gbos_env.sleep_lock_active()            # clear stale gb-sleep.lock after an external unfreeze
    off_n = _live_offstage_count()
    status = {
        "cds": "sleeping" if wd_frozen else ("disconnected" if wd_up else "stopped"),
        "phone": "none",
        "appcast": "inactive",
        "cast": "off",
        # "absent": a GNOME Integration install, where there is no GBOS to start (the extension hides its items)
        "waydroid": "absent" if absent else ("frozen" if wd_frozen else ("running" if wd_up else "stopped")),
        "sleep_mode": False if absent else gbos_env.sleep_mode_enabled(),
        "offstage": off_n,
    }
    if wd_up:
        mem_mb = gbos_env.container_mem_mb()
        if mem_mb is not None:
            status["gbos_mem_mb"] = mem_mb
    batt = _phone_battery()
    if batt:
        status["battery"] = batt
        devices = _phone_devices()
        if devices is not None:
            status["devices"] = devices

    if wd_up and not wd_frozen:
        # Check CDS: the keeper publishes the state it checks every 15 s (gb-cds-state); ask the container only when that
        # is stale. This ran a full `dumpsys notification` every 5 s for the GNOME extension.
        cached = _cached_cds_state()
        if cached is not None:
            status["cds"] = cached
        try:
            r = None if cached is not None else subprocess.run(
                ["adb", "-s", gbos_env.container(), "shell", "dumpsys notification --noredact"],
                capture_output=True, text=True, timeout=3
            )
            lines = r.stdout.splitlines() if r is not None else []
            for i, line in enumerate(lines):
                if "pkg=com.google.ambient.streaming" in line and "id=1 tag=null" in line:
                    for sub in lines[i + 1 : i + 45]:
                        if "NotificationRecord(" in sub:
                            break
                        if "android.title=String (Connected)" in sub:
                            status["cds"] = "connected"
                            break
                    break
        except Exception:
            pass

    # Check Phone (fall back to persisted phone-ip when Waydroid hasn't booted this session)
    for pf in (Path(gbos_env.run_path("gb-appcast-phone-ip")), Path(gbos_env.STATE) / "phone-ip"):
        try:
            if pf.exists():
                v = pf.read_text().strip()
                if v:
                    status["phone"] = v
                    break
        except Exception:
            pass

    # Check live phone cast stream marker
    cast_active = False
    try:
        cast_file = Path(gbos_env.run_path("gb-appcast-cast-active"))
        if cast_file.exists():
            cast_active = True
            status["cast"] = "on"
            if status["phone"] == "none":
                cast_ip = cast_file.read_text().strip()
                if cast_ip:
                    status["phone"] = cast_ip
    except Exception:
        pass

    # No live stream doesn't mean casting is off: the phone pauses its video while no cast window is open. Ask its
    # cast helper whether casting is enabled (it answers "cast enabled=true video=off ..." while idling).
    if not cast_active and _phone_cast_enabled(status["phone"]):
        cast_active = True
        status["cast"] = "on"
    status["helper"] = "running" if cast_active or _cast_cache["up"] else _helper_missing()

    if not cast_active:
        status["appcast"] = "off"
    elif off_n > 0:
        status["appcast"] = "live"
    elif not wd_up or wd_frozen:
        status["appcast"] = "ready"
    else:
        status["appcast"] = "idle"
        try:
            sess_log = Path(gbos_env.run_path("gb-appcast-session.log"))
            if sess_log.exists():
                lines = sess_log.read_text(errors="ignore").splitlines()[-20:]
                for line in reversed(lines):
                    if "frame#" in line:
                        status["appcast"] = "live"
                        break
                    if "stream ended" in line:
                        status["appcast"] = "idle"
                        break
        except Exception:
            pass

    return status


_cast_cache = {"t": 0.0, "v": False, "ip": "", "keep": 0, "up": False, "refused": False}
HELPER_START_S = 150         # a start takes about 15 s; phone_rearm gives up within this


def _helper_noted():
    """(what phone_rearm.py last did about the phone helper, when), ("", 0.0) if nothing."""
    path = gbos_env.run_path(gbos_env.HELPER_STATE)
    try:
        return gbos_env._read_trimmed(path), os.stat(path).st_mtime
    except OSError:
        return "", 0.0


def _helper_missing():
    """The phone helper does not answer: "starting" (this PC is starting one now), "stopped" (the phone is there and
    nothing listens where its helper does), or "unknown" (the phone may be away, or slow to answer)."""
    state, when = _helper_noted()
    if state == "starting" and time.time() - when < HELPER_START_S:
        return "starting"
    return "stopped" if _cast_cache["refused"] else "unknown"


def _phone_linked():
    """Whether GBOS Cast on the phone is linked to this PC now (kept by gb-phone-bridge)."""
    try:
        with open(os.path.join(gbos_env.STATE, "desk-widgets", "state.json")) as f:
            return json.load(f)["link"]["up"] is True
    except (OSError, ValueError, KeyError, TypeError):
        return False


def _helper_refused(phone_ip):
    """True if the phone answers and has nothing listening on the helper's port."""
    try:
        socket.create_connection((phone_ip, gbos_files_tls.PHONE_TLS_PORT), timeout=1.0).close()
    except ConnectionRefusedError:
        return True
    except OSError:
        pass
    return False


def _helper_cast(cmd):
    """Send 'cast <cmd>' to the phone helper; returns its status line, or None if the phone can't be reached."""
    if cmd != "status":
        _cast_cache["t"] = 0.0          # it may switch casting on or off
    return _helper("cast " + cmd)


def _helper(cmd, timeout=2.0):
    """Send one command to the phone helper; returns its one-line answer, or None if the phone can't be reached."""
    ip = ""
    for f in (gbos_env.run_path("gb-appcast-phone-ip"), os.path.join(gbos_env.STATE, "phone-ip")):
        try:
            ip = open(f).read().strip()
        except OSError:
            continue
        if ip:
            break
    try:
        token = open(os.path.join(gbos_env.STATE, "agent-token")).read().strip()
    except OSError:
        return None
    if not ip or not token:
        return None
    try:
        with gbos_files_tls.control_connect(ip, token, timeout=2.0) as s:
            s.settimeout(timeout)
            s.sendall(f"{token} {cmd}\n".encode())
            data = b""
            while b"\n" not in data:
                chunk = s.recv(512)
                if not chunk:
                    break
                data += chunk
        return data.decode("utf-8", "replace").strip()
    except OSError:
        return None


def _phone_cast_enabled(phone_ip):
    """True if the phone's cast helper reports casting enabled. Kept 30 s (15 s if it did not answer): the GNOME
    extension asks every 5 s, and with the phone away each ask waited out a 1 s connect timeout. Not kept once this PC
    has started a helper since."""
    now = time.time()
    if (_cast_cache["ip"] == phone_ip and now - _cast_cache["t"] < _cast_cache["keep"]
            and _helper_noted()[1] <= _cast_cache["t"]):
        return _cast_cache["v"]
    line = _phone_cast_status(phone_ip)
    _cast_cache.update(v="enabled=true" in line, ip=phone_ip, t=now, keep=30 if line else 15, up=bool(line),
                       refused=not line and _phone_linked() and _helper_refused(phone_ip))
    return _cast_cache["v"]


def _phone_cast_status(phone_ip):
    try:
        ip = phone_ip if phone_ip and phone_ip != "none" else \
            open(os.path.join(gbos_env.STATE, "phone-ip")).read().strip()
        token = open(os.path.join(gbos_env.STATE, "agent-token")).read().strip()
    except OSError:
        return ""
    if not ip or not token:
        return ""
    return (gbos_files_tls.control_line.ask(ip, token, ["cast status"], timeout=1.0) or [""])[0]


def _menu_opened():
    """The Phone Hub menu asks for the pocket mode status each time it opens: have the phone bridge bring what the menu
    shows (batteries, devices) up to date."""
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(1)
            s.connect(gbos_env.run_path("gb-phone-bridge.sock"))
            s.sendall(b'{"t":"refresh"}\n')
            s.recv(64)
    except OSError:
        pass


_shutdown_lock = threading.Lock()
_sleep_lock = threading.Lock()


def _freeze_container():
    try:
        r = subprocess.run(
            ["gdbus", "call", "--system", "--dest", "id.waydro.Container",
             "--object-path", "/ContainerManager", "--method", "id.waydro.ContainerManager.Freeze"],
            capture_output=True, text=True, timeout=10,
        )
        return r.returncode == 0
    except subprocess.TimeoutExpired:
        # Slow is not failed: the container service carries on (2026-12-22: reported as failed, and GBOS froze after all).
        for _ in range(40):
            if gbos_env.container_frozen():
                return True
            time.sleep(0.5)
        return False
    except (subprocess.SubprocessError, OSError):
        return False


def _unfreeze_container():
    try:
        r = subprocess.run(
            ["gdbus", "call", "--system", "--dest", "id.waydro.Container",
             "--object-path", "/ContainerManager", "--method", "id.waydro.ContainerManager.Unfreeze"],
            capture_output=True, text=True, timeout=10,
        )
        return r.returncode == 0
    except (subprocess.SubprocessError, OSError):
        return False


def _set_sleep_mode(on):
    flag = gbos_env.AUTO_SLEEP_FLAG
    if on:
        try:
            os.makedirs(os.path.dirname(flag), exist_ok=True)
            with open(flag, "w") as f:
                f.write("1\n")
        except OSError:
            pass
    else:
        try:
            os.unlink(flag)
        except OSError:
            pass


def _write_sleep_lock(state):
    try:
        with open(gbos_env.run_path("gb-sleep.lock"), "w") as f:
            f.write(state + "\n")
    except OSError:
        pass


def _clear_sleep_lock():
    try:
        os.unlink(gbos_env.run_path("gb-sleep.lock"))
    except OSError:
        pass


def _gbos_has_open_window():
    """True when any GBOS window/app or App Cast window is open (or when uncertain, fail-safe)."""
    try:
        with open(gbos_env.run_path("gb-appcast-windows")) as f:
            val = f.read().strip()
        if val and val != "0":
            return True
    except OSError:
        pass
    try:
        c = gbos_env.container()
        r = subprocess.run(
            ["adb", "-s", c, "shell",
             'echo "A=$(getprop waydroid.active_apps) W=$(getprop waydroid.open_windows) U=$(am get-current-user 2>/dev/null)"'],
            capture_output=True, text=True, timeout=3,
        )
        if r.returncode != 0 or not r.stdout:
            return True
    except (subprocess.SubprocessError, OSError):
        return True
    kv = {}
    for tok in r.stdout.strip().split():
        if "=" in tok:
            k, v = tok.split("=", 1)
            kv[k] = v.strip()
    if kv.get("U") != "10":
        return True
    a = kv.get("A", "")
    w = kv.get("W", "")
    return (a not in ("", "none")) or (w not in ("", "0"))


def _sleep_gbos_worker(auto=False):
    try:
        _write_sleep_lock("entering")
        # Stop appcast_session.py cleanly before freezing so Frida detaches and ambient does not SIGSEGV on thaw.
        if subprocess.run(["pgrep", "-f", "[a]ppcast_session.py"], capture_output=True).returncode == 0:
            subprocess.run(["pkill", "-INT", "-f", "appcast_session.py"], capture_output=True)
            for _ in range(16):
                r = subprocess.run(["pgrep", "-f", "[a]ppcast_session.py"], capture_output=True)
                if r.returncode != 0:
                    break
                time.sleep(0.5)
        if auto and _gbos_has_open_window():
            print("[gb-link-daemon] auto-sleep cancelled: a GBOS window opened", flush=True)
            _clear_sleep_lock()
            return
        if not auto:
            try:
                _run_container_shell("setprop waydroid.active_apps none; service call SurfaceFlinger 1006 >/dev/null 2>&1")
            except (subprocess.SubprocessError, OSError):
                pass
        if not _freeze_container():
            print("[gb-link-daemon] GBOS sleep: Freeze() failed", flush=True)
            _clear_sleep_lock()
        else:
            _write_sleep_lock("frozen")
            print("[gb-link-daemon] GBOS sleeping (frozen)", flush=True)
        _wd_cache["t"] = 0.0
    except (subprocess.SubprocessError, OSError) as e:
        print(f"[gb-link-daemon] GBOS sleep error: {e}", flush=True)
        _clear_sleep_lock()
    finally:
        _sleep_lock.release()


def _wake_gbos_worker(open_ui=False, disable_sleep_mode=False):
    try:
        if disable_sleep_mode:
            _set_sleep_mode(False)
        _unfreeze_container()
        _clear_sleep_lock()
        for _ in range(15):
            if not gbos_env.container_frozen():
                break
            time.sleep(0.2)
        _wd_cache["t"] = 0.0
        print("[gb-link-daemon] GBOS awake", flush=True)
        if open_ui:
            _spawn_window(["/usr/bin/waydroid", "show-full-ui"])
    except (subprocess.SubprocessError, OSError) as e:
        print(f"[gb-link-daemon] GBOS wake error: {e}", flush=True)
    finally:
        _sleep_lock.release()


def _shutdown_gbos_worker():
    try:
        if gbos_env.container_frozen() or os.path.exists(gbos_env.run_path("gb-sleep.lock")):
            _unfreeze_container()
            _clear_sleep_lock()
            for _ in range(15):
                if not gbos_env.container_frozen():
                    break
                time.sleep(0.2)
        try:
            _run_container_shell("svc power shutdown || setprop sys.powerctl shutdown")
        except (subprocess.SubprocessError, OSError):
            pass
        # Wait up to 20 s for Android's ShutdownThread + init to exit the container cleanly.
        for _ in range(40):
            r = subprocess.run(
                ["pgrep", "-f", "[l]xc-start -P /var/lib/waydroid/lxc"],
                capture_output=True,
            )
            if r.returncode != 0:
                break
            time.sleep(0.5)
        subprocess.run(["/usr/bin/waydroid", "session", "stop"], capture_output=True, timeout=20)
    except (subprocess.SubprocessError, OSError):
        pass
    finally:
        _shutdown_lock.release()


def _run_container_shell(shell_cmd):
    c = gbos_env.container()
    r = subprocess.run(["adb", "-s", c, "shell", shell_cmd], capture_output=True, timeout=8)
    if r.returncode != 0:
        subprocess.run(["adb", "connect", c], capture_output=True, timeout=5)
        r = subprocess.run(["adb", "-s", c, "shell", shell_cmd], capture_output=True, timeout=8)
    return r


def _wake_and_start_ambient(am_args, force_standalone=False):
    # When the full GBOS window is closed (waydroid.active_apps=none), hwcomposer stays in
    # closed_mode and hides all host Wayland windows even if an activity starts. Setting
    # waydroid.active_apps wakes the display/multi-window host surface without disturbing an
    # already-open full Waydroid desktop. When force_standalone=True (e.g. the user clicked
    # an app in the GNOME extension while Full UI was open on another workspace), reset
    # waydroid.active_apps to none first so hwcomposer tears down the old surface and spawns
    # a fresh App Cast window on the user's current workspace.
    if force_standalone:
        cmd = (
            'setprop waydroid.active_apps none; '
            'sleep 0.3; '
            'setprop waydroid.active_apps com.google.ambient.streaming; '
            + am_args
        )
    else:
        cmd = (
            'cur=$(getprop waydroid.active_apps); '
            'if [ -z "$cur" ] || [ "$cur" = "none" ]; then '
            'setprop waydroid.active_apps com.google.ambient.streaming; '
            'fi; '
            + am_args
        )
    return _run_container_shell(cmd)


def _native_offstage_status(pkg):
    """Return ('ok', ''), ('locked', 'phone_locked'), or ('unavailable', reason) for native Offstage launch."""
    if not re.fullmatch(r"[A-Za-z0-9._]{1,256}", pkg):
        return "unavailable", "invalid_package"
    viewer = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "gb-offstage-viewer.py")
    if not _os.path.isfile(viewer):
        return "unavailable", "viewer_missing"
    st = _helper_cast("status")
    if not st:
        return "unavailable", "phone_unreachable"
    if " locked=no" not in st:
        return "locked", "phone_locked"
    pong = _helper("ping")
    if not pong or "offstage2" not in pong.split():
        return "unavailable", "helper_outdated"
    return "ok", ""


# = OffstageStream.MAX_SESSIONS in the phone helper. The limit is the phone's: every PC's phone windows count toward it.
OFFSTAGE_MAX = 4


def _offstage_full(pkg):
    """None if a phone window for `pkg` can open; otherwise the reply that says why not.

    The phone helper keeps at most OFFSTAGE_MAX sessions and silently ignores one more, so a fifth window used to open
    and stay blank (FOUND 2026-12-11). A window that is already open (same session) is only raised, so it always fits.
    """
    sid = _offstage_sid(pkg)
    st = _helper_cast("offstage2 status")       # an unknown offstage2 action answers with the session list
    parts = st.split() if st else []
    if len(parts) < 2 or parts[0] != "offstage" or not parts[1].startswith("count="):
        return None                             # can't tell: let it try (the window reports a refusal itself)
    try:
        count = int(parts[1].split("=", 1)[1])
        limit = next((int(x.split("=", 1)[1]) for x in parts if x.startswith("max=")), OFFSTAGE_MAX)
    except ValueError:
        return None
    sids = [x.split(":", 1)[0] for x in parts[2:] if ":" in x]
    if count < limit or sid in sids:
        return None
    try:
        here = {f[:-5] for f in os.listdir(gbos_env.run_path("offstage")) if f.endswith(".sock")}
    except OSError:
        here = set()
    return {"error": "offstage_full", "open": count, "max": limit,
            "elsewhere": sum(1 for x in sids if x not in here)}


def _can_use_native_offstage(pkg):
    """True if `pkg` can open directly in the native libadwaita Offstage viewer (unlocked phone + v31+ helper)."""
    return _native_offstage_status(pkg)[0] == "ok"


def _offstage_sid(raw):
    clean = re.sub(r"[^A-Za-z0-9._-]", "_", (raw or "").strip()) or "default"
    if len(clean) <= 50:
        return clean
    digest = hashlib.sha1(clean.encode("utf-8")).hexdigest()[:8]
    return f"{clean[:40]}-{digest}"


def _helper_supports(cap):
    """True when the paired phone's live touch helper reports `cap` in its ping line."""
    pong = _helper("ping")
    return bool(pong and cap in pong.split())


def _spawn_window(args):
    """Start a viewer window on its own, and reap it when it closes (otherwise it stays a zombie until the next
    window starts)."""
    p = subprocess.Popen(args, start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    threading.Thread(target=p.wait, daemon=True, name="gb-reap-window").start()


def _open_offstage_mode(mode, width, height):
    """Open (or raise if already open) a native libadwaita Mirror or Desktop window."""
    pkg = f"gbos.phone.{mode}"
    sid = _offstage_sid(pkg)
    ctrl_sock = os.path.join(gbos_env.run_path("offstage"), f"{sid}.sock")
    if os.path.exists(ctrl_sock):
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(1.5)
                s.connect(ctrl_sock)
                s.sendall(b"PRESENT\n")
                if s.recv(64).startswith(b"OK"):
                    return
        except OSError:
            pass
    viewer = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "gb-offstage-viewer.py")
    args = [
        _sys.executable, viewer,
        "--mode", mode,
        "--session", sid,
        "--pkg", pkg,
        "--width", str(width),
        "--height", str(height),
    ]
    _spawn_window(args)


def _open_offstage_popout(pkg, return_home=False, notif_key=None):
    """Open (or raise if already open) the native libadwaita Offstage window for `pkg`."""
    sid = _offstage_sid(pkg)
    key_hex = notif_key.encode("utf-8").hex() if notif_key else ""
    if not 2 <= len(key_hex) <= 2048:
        key_hex = ""
    ctrl_sock = os.path.join(gbos_env.run_path("offstage"), f"{sid}.sock")
    if os.path.exists(ctrl_sock):
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(1.5)
                s.connect(ctrl_sock)
                cmd = "PRESENT\n" + (f"NOTIF {key_hex}\n" if key_hex else "") + ("HOME\n" if return_home else "")
                s.sendall(cmd.encode())
                if s.recv(64).startswith(b"OK"):
                    return
        except OSError:
            pass
    viewer = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "gb-offstage-viewer.py")
    args = [_sys.executable, viewer, "--session", sid, "--pkg", pkg]
    if return_home:
        args.append("--return-home")
    if key_hex:
        args.extend(["--notif-key", key_hex])
    _spawn_window(args)


def _open_bt_pairing_page(sid):
    """Once the Settings window's session is up on the phone, ask the helper for its "Pair new device" page."""
    for _ in range(40):
        st = _helper_cast("offstage2 status") or ""
        if f" {sid}:" in st:
            _helper_cast(f"offstage2 page {sid} btpair")
            return
        time.sleep(0.25)


def _open_app_in_cast(pkg, force_standalone=False):
    return _wake_and_start_ambient(
        "am start --user 10 -f 0x10008000 -n com.google.ambient.streaming/"
        ".multidevicesync.appcast.receiver.AppCastActivity"
        " --es deviceId b1c2d3e4-0000-4a4a-b4b4-c5c5c5c5c5c5"
        f" --es packageName {shlex.quote(pkg)} --el sessionId 12345",
        force_standalone=force_standalone,
    )


def handle_client(conn, addr, verbs=None):
    """One request. verbs: the only ones accepted (None: all)."""
    try:
        conn.settimeout(15)
        raw = conn.recv(1024).decode("utf-8", "replace").strip()
        force_standalone = False
        if raw.upper().startswith("STANDALONE "):
            force_standalone = True
            raw = raw[len("STANDALONE "):].strip()
        parts = raw.split(None, 1)
        verb = parts[0].upper() if parts else ""
        arg = parts[1].strip() if len(parts) > 1 else ""

        if verbs is not None and verb not in verbs:
            conn.sendall(b'{"error":"not_allowed"}\n')
        elif verb == "STATUS":
            st = get_status()
            conn.sendall((json.dumps(st) + "\n").encode())
        elif verb.startswith("RECONNECT") or verb.startswith("FIX"):
            # Trigger reconnect in background thread so caller gets instant ack
            def run_rec():
                subprocess.run(["bash", str(RECONNECT_SCRIPT)], capture_output=True)
            threading.Thread(target=run_rec, daemon=True).start()
            conn.sendall(b'{"status":"reconnecting"}\n')
        elif verb.startswith("LAUNCH_APPCAST"):
            _wake_and_start_ambient(
                "am start --user 10 -n com.google.ambient.streaming/"
                ".multidevicesync.appcast.receiver.launcher.RemoteAppsLauncherActivity"
            )
            conn.sendall(b'{"status":"launched"}\n')
        elif verb.startswith("OPEN_PHONE_HOME"):
            full = _offstage_full("gbos.phone.mirror")
            if full:
                conn.sendall((json.dumps(full) + "\n").encode())
            elif _helper_supports("offstagemodes"):
                _open_offstage_mode("mirror", 384, 900)
                conn.sendall(b'{"status":"opened"}\n')
            else:
                st = _helper_cast("status")
                conn.sendall((json.dumps({"error": "helper_outdated" if st else "phone_unreachable"}) + "\n").encode())
        elif verb.startswith("OPEN_PHONE_TABLET"):
            if not _waydroid_running(max_age=2.0):
                conn.sendall(b'{"error":"gbos_stopped"}\n')
            else:
                # Tablet Mode: the phone's own screen switched to a landscape tablet layout (real home screen, icons, shade)
                # and mirrored with its panel dark; the phone helper puts the normal size back when the window closes.
                _wake_and_start_ambient(
                    "am start --user 10 -f 0x10008000 -n com.google.ambient.streaming/"
                    ".multidevicesync.appcast.receiver.AppCastActivity"
                    " --es deviceId b1c2d3e4-0000-4a4a-b4b4-c5c5c5c5c5c5"
                    " --es packageName gbos.phone.tablet --el sessionId 12345",
                    force_standalone=force_standalone,
                )
                conn.sendall(b'{"status":"opened"}\n')
        elif verb.startswith("OPEN_PHONE_DESKTOP"):
            mode, err = _native_offstage_status("gbos.phone.desktop")
            full = _offstage_full("gbos.phone.desktop") if mode == "ok" else None
            if full:
                conn.sendall((json.dumps(full) + "\n").encode())
            elif mode == "ok" and _helper_supports("offstagemodes"):
                _open_offstage_mode("desktop", 1440, 900)
                conn.sendall(b'{"status":"opened"}\n')
            elif mode == "locked":
                conn.sendall(b'{"error":"phone_locked"}\n')
            else:
                err = err or ("helper_outdated" if mode == "ok" else "phone_unreachable")
                conn.sendall((json.dumps({"error": err}) + "\n").encode())
        elif verb == "HIDE_GBOS_WINDOW":
            if not _waydroid_running(max_age=2.0):
                conn.sendall(b'{"status":"already_stopped"}\n')
            else:
                _run_container_shell("setprop waydroid.active_apps none; service call SurfaceFlinger 1006 >/dev/null 2>&1")
                conn.sendall(b'{"status":"hidden"}\n')
        elif verb == "SLEEP_GBOS":
            _set_sleep_mode(True)
            if not _waydroid_running(max_age=1.0):
                conn.sendall(b'{"status":"enabled","sleep_mode":true}\n')
            elif gbos_env.container_frozen():
                conn.sendall(b'{"status":"already_sleeping","sleep_mode":true}\n')
            else:
                if _sleep_lock.acquire(blocking=False):
                    threading.Thread(target=_sleep_gbos_worker, args=(False,), daemon=True, name="gb-sleep-gbos").start()
                conn.sendall(b'{"status":"sleeping","sleep_mode":true}\n')
        elif verb == "WAKE_GBOS":
            mode = arg.lower()
            if mode == "open":
                if not _waydroid_running(max_age=1.0):
                    conn.sendall((json.dumps({"status": "stopped", "sleep_mode": gbos_env.sleep_mode_enabled()}) + "\n").encode())
                else:
                    if _sleep_lock.acquire(blocking=False):
                        threading.Thread(target=_wake_gbos_worker, args=(True, False), daemon=True, name="gb-wake-gbos").start()
                    conn.sendall((json.dumps({"status": "waking", "sleep_mode": gbos_env.sleep_mode_enabled()}) + "\n").encode())
            else:
                _set_sleep_mode(False)
                if not _waydroid_running(max_age=1.0):
                    conn.sendall(b'{"status":"disabled","sleep_mode":false}\n')
                else:
                    if _sleep_lock.acquire(blocking=False):
                        threading.Thread(target=_wake_gbos_worker, args=(False, True), daemon=True, name="gb-wake-gbos").start()
                    conn.sendall(b'{"status":"waking","sleep_mode":false}\n')
        elif verb == "SHUTDOWN_GBOS":
            if not _waydroid_running(max_age=2.0):
                conn.sendall(b'{"status":"already_stopped"}\n')
            else:
                if _shutdown_lock.acquire(blocking=False):
                    threading.Thread(target=_shutdown_gbos_worker, daemon=True).start()
                conn.sendall(b'{"status":"shutting_down"}\n')
        elif verb == "OPEN_APP":
            if not re.fullmatch(r"[A-Za-z0-9._-]{1,256}", arg):
                conn.sendall(b'{"error":"invalid_package"}\n')
            else:
                mode, err = _native_offstage_status(arg)
                full = _offstage_full(arg) if mode == "ok" else None
                # Always its own window on this PC, never GBOS's cast window, whether GBOS runs or not. A locked phone
                # answers phone_locked, and the extension asks for the PIN.
                if full:
                    conn.sendall((json.dumps(full) + "\n").encode())
                elif mode == "ok":
                    _open_offstage_popout(arg, return_home=False)
                    conn.sendall((json.dumps({"status": "opened", "pkg": arg}) + "\n").encode())
                else:
                    conn.sendall((json.dumps({"error": err or "phone_unreachable"}) + "\n").encode())
        elif verb == "OPEN_BT_PAIRING":
            # The dialer's Pair phone: the phone's Settings in a window here, on "Pair new device". A helper from before
            # v63 cannot open a page, and the window then shows Settings' first screen ("page": false).
            pkg = "com.android.settings"
            mode, err = _native_offstage_status(pkg)
            full = _offstage_full(pkg) if mode == "ok" else None
            if full:
                conn.sendall((json.dumps(full) + "\n").encode())
            elif mode == "ok":
                page = _helper_supports("offstagepage")
                _open_offstage_popout(pkg, return_home=False)
                if page:
                    threading.Thread(target=_open_bt_pairing_page, args=(_offstage_sid(pkg),), daemon=True,
                                     name="gb-bt-pairing-page").start()
                conn.sendall((json.dumps({"status": "opened", "pkg": pkg, "page": page}) + "\n").encode())
            else:
                conn.sendall((json.dumps({"error": err or "phone_unreachable"}) + "\n").encode())
        elif verb == "OPEN_POPOUT":
            if not re.fullmatch(r"[A-Za-z0-9._]{1,256}", arg):
                conn.sendall(b'{"error":"invalid_package"}\n')
            elif full := _offstage_full(arg):
                conn.sendall((json.dumps(full) + "\n").encode())
            else:
                _open_offstage_popout(arg, return_home=False)
                conn.sendall((json.dumps({"status": "opened", "pkg": arg}) + "\n").encode())
        elif verb == "OPEN_NOTIF":
            # A phone notification clicked in GNOME (gb-phone-bridge): open it in a cast window - Offstage on the phone -
            # through the notification's own tap action, like a tapped GBOS mirror (feed_live -> agent opennotif).
            # arg = "<pkg> <base64 of the phone's notification key>" (keys hold '|' and other shell-hostile characters).
            try:
                pkg, key_b64 = arg.split(None, 1)
                key = base64.b64decode(key_b64, validate=True).decode("utf-8")
            except (ValueError, UnicodeDecodeError):
                pkg, key = "", ""
            if not re.fullmatch(r"[A-Za-z0-9._-]{1,256}", pkg) or not key or len(key) > 1024:
                conn.sendall(b'{"error":"invalid_notification"}\n')
            else:
                # its own window on this PC, never GBOS's cast window (that is only for what is opened inside GBOS)
                mode, err = _native_offstage_status(pkg)
                full = _offstage_full(pkg) if mode == "ok" else None
                if full:
                    conn.sendall((json.dumps(full) + "\n").encode())
                elif mode == "ok":
                    _open_offstage_popout(pkg, return_home=False, notif_key=key)
                    conn.sendall((json.dumps({"status": "opened", "pkg": pkg}) + "\n").encode())
                else:
                    conn.sendall((json.dumps({"error": err or "phone_unreachable"}) + "\n").encode())
        elif verb == "RING":
            # "Ring my phone": the helper plays the alarm sound at full volume (even on silent) for up to 30 s.
            how = arg.lower() or "on"
            if how not in ("on", "off"):
                conn.sendall(b'{"error":"usage: RING on|off"}\n')
            else:
                line = _helper(f"ring {how}")
                st = "unreachable" if line is None else line.split()[1] if line.startswith("ring ") else "unsupported"
                conn.sendall((json.dumps({"ring": st}) + "\n").encode())
        elif verb == "POCKET":
            # Pocket mode (GNOME extension toggle): phone panel dark and touchscreen ignored, phone kept awake. The
            # extension renews it with "keep" while its switch is on; the helper ends it on the power button or when
            # renewals stop (see ShellCast.setPocket).
            how = arg.lower() or "status"
            if how not in ("on", "off", "keep", "status"):
                conn.sendall(b'{"error":"usage: POCKET on|off|keep|status"}\n')
            else:
                if how == "status":
                    _menu_opened()
                line = _helper_cast("status" if how == "status" else f"pocket {how}")
                if line is None:
                    st = "unreachable"
                elif " pocket=" not in line:
                    st = "unsupported"          # phone helper older than v16: Re-arm in GBOS Cast updates it
                else:
                    st = "on" if " pocket=on" in line else "off"
                # locked: the extension asks for the PIN when pocket mode goes on with the phone locked (helper v18)
                conn.sendall((json.dumps({"pocket": st, "locked": line is not None and " locked=yes" in line})
                              + "\n").encode())
        elif verb == "AUDIO_ROUTE":
            # Cast audio route (GNOME extension toggle): laptop (REMOTE_SUBMIX to host) or phone (leave audio on phone).
            how = arg.lower() or "status"
            if how in ("on", "laptop"):
                cmd = "audio laptop"
            elif how in ("off", "phone"):
                cmd = "audio phone"
            elif how == "status":
                cmd = "status"
            else:
                conn.sendall(b'{"error":"usage: AUDIO_ROUTE laptop|phone|status"}\n')
                cmd = None
            if cmd is not None:
                line = _helper_cast(cmd)
                if line is None:
                    st = "unreachable"
                elif " audioroute=" not in line:
                    st = "unsupported"          # phone helper older than v29: Re-arm in GBOS Cast updates it
                else:
                    st = "phone" if " audioroute=phone" in line else "laptop"
                conn.sendall((json.dumps({"audio": st}) + "\n").encode())
        elif verb == "UNLOCK":
            # Pocket mode's PIN (from the extension's prompt): the helper types it into the phone's PIN pad. Never
            # logged here or on the phone; the reply is only ok / wrong / failed.
            pin = arg
            if not pin.isalnum() or not 4 <= len(pin) <= 32:
                conn.sendall(b'{"unlock":"failed"}\n')
            else:
                # Only over the helper's TLS port, to the phone proven by its pinned certificate: the plaintext port
                # carried the PIN in clear and v39+ refuses it there ("unlock failed use-tls").
                ip = (gbos_env._read_trimmed(gbos_env.run_path("gb-appcast-phone-ip"))
                      or gbos_env._read_trimmed(os.path.join(gbos_env.STATE, "phone-ip")))
                token = gbos_env._read_trimmed(os.path.join(gbos_env.STATE, "agent-token"))
                line = gbos_files_tls.phone_call(ip, token, f"unlock {pin}", timeout=10.0)
                pin = None
                if line is None:
                    st = "unreachable"
                elif line.startswith("OK unlock "):
                    st = line.split()[2]
                else:
                    st = "unsupported"          # helper older than v39: Re-arm in GBOS Cast updates it
                conn.sendall((json.dumps({"unlock": st}) + "\n").encode())
        elif verb == "SYNC_APPS":
            conn.settimeout(35)
            force = arg.lower() == "force"
            res = gb_apps_sync.sync(force=force)
            conn.sendall((json.dumps(res) + "\n").encode())
        elif verb == "CONTINUITY_STATUS":
            st = _continuity.status() if _continuity else {"transport": "disabled"}
            conn.sendall((json.dumps(st) + "\n").encode())
        elif verb == "CONTINUITY_TEST":
            if _continuity is None:
                conn.sendall(b'{"error":"continuity_disabled"}\n')
            elif arg == "none" or re.fullmatch(r"[A-Za-z0-9._-]{1,256}", arg):
                _continuity.inject_test_pkg(arg)
                conn.sendall((json.dumps({"status": "injected", "pkg": arg}) + "\n").encode())
            else:
                conn.sendall(b'{"error":"invalid_package"}\n')
        else:
            conn.sendall(b'{"error":"unknown_command"}\n')
    except Exception as e:
        try:
            conn.sendall(json.dumps({"error": str(e)}).encode() + b"\n")
        except Exception:
            pass
    finally:
        conn.close()


# App tasks with something in them. Android 17's desktop windowing keeps its "Desk", the container the app windows sit
# in, as a type=standard task too, and an empty one can outlive its last window (FOUND 2026-12-24: counted as an app
# window, it kept a closed game's last frame on the PC).
_COUNT_APP_TASKS = ('dumpsys activity activities 2>/dev/null | grep "Task{[^}]* type=standard [^}]*sz=[1-9]" '
                    '| grep -vc " name=Desk "')

_HEADS_UP_SCRIPT = (
    'if [ "$(getprop waydroid.active_apps 2>/dev/null)" = "com.google.ambient.streaming" ] '
    '&& [ "$(getprop waydroid.open_windows 2>/dev/null)" = "0" ] '
    '&& [ "$(dumpsys activity activities 2>/dev/null | grep -c "ActivityRecord{.*AppCastActivity")" = 0 ]; then '
    'setprop waydroid.active_apps none; echo "parked stale ambient surface"; fi; '
    'last=""; seen=""; '
    'while true; do '
    'a=$(getprop waydroid.active_apps 2>/dev/null); '
    'd=$(date +"%m-%d %H:%M:%S.%N"); since="${d%??????}"; '
    # Android 17's Googlebook framework does not clear waydroid.active_apps when an app's last window closes (stock
    # Waydroid's framework does). The compositor then keeps the closed window's last frame on the PC for good. So:
    # once the named app has had a window and no app windows are left, reset it. "seen" avoids resetting it in the
    # moment between "waydroid app launch" setting the name and the window existing.
    'if [ -n "$a" ] && [ "$a" != none ] && [ "$a" != multi ] && [ "$a" != Waydroid ]; then '
    # The whole dump is read (grep -c, not -q): a dump cut off by an early exit logs an error with a stack trace.
    'n=$(' + _COUNT_APP_TASKS + '); '
    'if [ "${n:-0}" != 0 ]; then seen="$a"; '
    'elif [ "$seen" = "$a" ]; then setprop waydroid.active_apps none; echo "cleared the leftover window of $a"; seen=""; fi; '
    'else seen=""; fi; '
    'if [ "$a" = "Waydroid" ]; then want=1; else want=0; fi; '
    'if [ "$want" != "$last" ]; then '
    'cur=$(settings get global heads_up_notifications_enabled 2>/dev/null); '
    'if [ "$cur" != "$want" ]; then '
    'settings put global heads_up_notifications_enabled "$want" '
    '&& echo "heads_up=$want active_apps=${a:-none}"; '
    'fi; '
    'last="$want"; '
    'fi; '
    # Wait 2 s, or less: Android logging a task's removal wakes the loop at once, so a closed window leaves the PC about
    # half a second after its X (it lingered up to 2 s plus the check). An error from logcat falls back to a plain sleep.
    'timeout 2 logcat -b events -T "$since" -m 1 -s wm_task_removed >/dev/null 2>&1; r=$?; '
    '[ "$r" = 0 ] || [ "$r" = 124 ] || sleep 2; '
    'done'
)


def _watch_heads_up_loop():
    """Keep GBOS heads-up notifications off whenever Full UI isn't active, preventing Debian click-stealing overlays."""
    while True:
        if not _waydroid_running():
            time.sleep(10)
            continue
        if gbos_env.sleep_lock_active():
            time.sleep(3)
            continue
        c = gbos_env.container()
        try:
            subprocess.run(["adb", "connect", c], capture_output=True, timeout=5)
            p = subprocess.Popen(
                ["adb", "-s", c, "shell", _HEADS_UP_SCRIPT],
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, bufsize=1,
            )
            for line in p.stdout:
                line = line.strip()
                if line:
                    print(f"[gb-link-daemon] {line}", flush=True)
            p.wait()
        except Exception:
            pass
        time.sleep(5)


def _serve_bridge():
    """Accept link-daemon requests from Waydroid's in-container widgets once the bridge IP is up."""
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    gbos_env.bind_when_ready(srv, (HOST, PORT), "gb-link-daemon-bridge")
    srv.listen(5)
    print(f"[gb-link-daemon] listening on {HOST}:{PORT} for GBOS widget requests", flush=True)
    bridge_prefix = HOST.rsplit(".", 1)[0]
    while True:
        try:
            conn, addr = srv.accept()
            if addr[0].rsplit(".", 1)[0] != bridge_prefix:
                conn.close()
                continue
            # from the bridge address itself = this PC (a container app cannot complete a connection from it)
            verbs = None if addr[0] == HOST else BRIDGE_VERBS
            threading.Thread(target=handle_client, args=(conn, addr, verbs), daemon=True).start()
        except Exception:
            time.sleep(0.5)


REARM_PORT = 8091


def _port_listening(port):
    """True if some process on this machine is listening on TCP port (read from /proc, so nothing connects to it)."""
    want = ":%04X" % port
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            with open(table) as f:
                next(f, None)
                for line in f:
                    parts = line.split()
                    if len(parts) > 3 and parts[1].endswith(want) and parts[3] == "0A":
                        return True
        except OSError:
            pass
    return False


def _rearm_server_loop():
    """Keep the phone app's status/re-arm server (phone_rearm.py, :8091) up while GBOS is off.

    The GBOS cast session starts its own copy once GBOS is up, and before this only that copy existed, so with GBOS
    off the phone's GBOS Cast app got no answer to CAST_STATUS and showed "Idle" and the wrong audio setting while a
    native window was live (MEASURED 2026-12-03). Started only while nothing listens on :8091, so the session's copy is
    left alone (the session's pkill also stops this one when it starts its own). Same token as the session uses.
    """
    script = _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "injector", "phone_rearm.py")
    child = None
    while True:
        try:
            if child is not None and child.poll() is not None:
                child = None
            if child is None and _os.path.exists(script) and not _port_listening(REARM_PORT):
                phone = (gbos_env._read_trimmed(gbos_env.run_path("gb-appcast-phone-ip"))
                         or gbos_env._read_trimmed(_os.path.join(gbos_env.STATE, "phone-ip")))
                token = gbos_env._read_trimmed(_os.path.join(gbos_env.STATE, "agent-token"))
                if phone and token:
                    with open(gbos_env.run_path("appcast_rearm.log"), "a") as logf:
                        child = subprocess.Popen(
                            [_sys.executable, script, "--phone", phone],   # it reads the token file (not in `ps`)
                            stdout=logf, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
                    print(f"[gb-link-daemon] started the phone app's status server on :{REARM_PORT} "
                          f"(phone {phone})", flush=True)
        except Exception as e:
            print(f"[gb-link-daemon] status server watch: {e}", flush=True)
        time.sleep(5)


def _apps_sync_loop():
    """Keep phone apps + icons synced over TLS whenever the list is missing, stale, or the phone appears/moves."""
    time.sleep(5)
    last_ok_ip = None
    last_err = None
    apps_json = _os.path.join(gb_apps_sync.APPS_DIR, "apps.json")
    while True:
        try:
            ip = gb_apps_sync.phone_ip()
            if ip:
                need = False
                try:
                    st = _os.stat(apps_json)
                    if st.st_size < 5 or (time.time() - st.st_mtime) > 21600:
                        need = True
                except OSError:
                    need = True
                if ip != last_ok_ip:
                    need = True
                if need:
                    res = gb_apps_sync.sync(ip=ip, force=False)
                    if res.get("status") == "ok":
                        last_ok_ip = ip
                        last_err = None
                        print(
                            f"[gb-link-daemon] synced {res.get('apps', 0)} phone apps "
                            f"({res.get('icons_fetched', 0)} icons fetched, "
                            f"{res.get('icons_cached', 0)} cached, {res.get('ms', 0)} ms)",
                            flush=True,
                        )
                    else:
                        err = res.get("error")
                        if err and err != last_err:
                            last_err = err
                            print(f"[gb-link-daemon] app sync skipped: {err}", flush=True)
        except Exception as e:
            print(f"[gb-link-daemon] app sync watch: {e}", flush=True)
        time.sleep(60)


def _auto_sleep_loop():
    """While Auto sleep is on, put GBOS back to sleep after 15 s with no open GBOS windows."""
    idle_since = None
    while True:
        time.sleep(5)
        try:
            if (not gbos_env.sleep_mode_enabled()
                    or not _waydroid_running()
                    or gbos_env.container_frozen()
                    or gbos_env.sleep_lock_active()):
                idle_since = None
                continue
            if _gbos_has_open_window():
                idle_since = None
                continue
            now = time.monotonic()
            if idle_since is None:
                idle_since = now
            elif now - idle_since >= 15.0:
                if _sleep_lock.acquire(blocking=False):
                    print("[gb-link-daemon] auto-sleep: no open GBOS windows for 15s; putting GBOS back to sleep", flush=True)
                    threading.Thread(target=_sleep_gbos_worker, args=(True,), daemon=True, name="gb-auto-sleep").start()
                    idle_since = None
        except Exception as e:
            print(f"[gb-link-daemon] auto-sleep watch: {e}", flush=True)


def main():
    global _continuity
    dock = gb_continue_dock.ContinueDock(
        gbos_env, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), "gb-continue-open"))
    dock.start()
    _continuity = gb_continuity.ContinuityBridge(
        gbos_env, _run_container_shell, _open_app_in_cast, port=CONTINUITY_PORT,
        on_candidate=dock.update,
    )
    _continuity.start()
    threading.Thread(target=_watch_heads_up_loop, daemon=True, name="gb-heads-up-watch").start()
    threading.Thread(target=_auto_sleep_loop, daemon=True, name="gb-auto-sleep-watch").start()
    threading.Thread(target=_serve_bridge, daemon=True, name="gb-link-daemon-bridge").start()
    threading.Thread(target=_rearm_server_loop, daemon=True, name="gb-rearm-watch").start()
    threading.Thread(target=_apps_sync_loop, daemon=True, name="gb-apps-sync-watch").start()

    local_srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    local_srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    local_srv.bind(("127.0.0.1", PORT))
    local_srv.listen(5)
    print(f"[gb-link-daemon] listening on 127.0.0.1:{PORT} for Direct Mode requests", flush=True)

    while True:
        try:
            conn, addr = local_srv.accept()
            if addr[0] != "127.0.0.1":
                conn.close()
                continue
            threading.Thread(target=handle_client, args=(conn, addr), daemon=True).start()
        except Exception:
            time.sleep(0.5)


if __name__ == "__main__":
    main()

