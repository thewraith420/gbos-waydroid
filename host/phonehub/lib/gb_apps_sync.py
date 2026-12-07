#!/usr/bin/env python3
"""Incremental launcher app + icon pull from the phone helper (:8140 TLS).

Replaces waiting on AppSync.java (:8094 push, GBOS-only): works identically in Full GBOS, Direct Mode, GNOME
Integration mode, and across multiple paired PCs, transferring only missing or updated PNG icons.
"""
import os as _os
import sys as _sys

_HERE = _os.path.dirname(_os.path.abspath(__file__))
if _HERE not in _sys.path:
    _sys.path.insert(0, _HERE)

import json
import os
import re
import threading
import time

import gbos_env
import gbos_files_tls

APPS_DIR = os.environ.get("GB_APPS_DIR", os.path.join(gbos_env.STATE, "apps"))
_PKG_OK = re.compile(r"^[A-Za-z0-9_.]{1,200}$")
_META_NAME = "icons-meta.json"
_MAX_ICON_BYTES = 2 * 1024 * 1024
_sync_lock = threading.Lock()


def phone_ip():
    """Current phone IP from the live run file or saved pairing state."""
    for path in (gbos_env.run_path("gb-appcast-phone-ip"), os.path.join(gbos_env.STATE, "phone-ip")):
        try:
            ip = open(path).read().strip()
        except OSError:
            continue
        if ip and ip != "none":
            return ip
    return ""


def _phone_token():
    try:
        return open(os.path.join(gbos_env.STATE, "agent-token")).read().strip()
    except OSError:
        return ""


def _read_exact(reader, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = reader.read(n - len(buf))
        if not chunk:
            raise EOFError("short read")
        buf += chunk
    return bytes(buf)


def _atomic_write(path, data):
    tmp = f"{path}.{os.getpid()}.tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def _atomic_json(path, obj):
    _atomic_write(path, json.dumps(obj, ensure_ascii=False).encode("utf-8"))


def _load_meta(meta_path):
    try:
        with open(meta_path, encoding="utf-8") as f:
            raw = json.load(f)
        if isinstance(raw, dict):
            return {k: int(v) for k, v in raw.items() if isinstance(k, str) and isinstance(v, (int, float))}
    except (OSError, ValueError, TypeError):
        pass
    return {}


def sync(ip=None, token=None, force=False, timeout=25.0):
    """Pull apps.json and missing/changed PNG icons over the helper's pinned TLS port. Returns a status dict."""
    t0 = time.monotonic()
    with _sync_lock:
        ip = (ip or phone_ip()).strip()
        token = (token or _phone_token()).strip()
        if not ip or not token or not os.path.exists(gbos_files_tls.cert_path()):
            return {"error": "phone_unreachable"}

        try:
            sock = gbos_files_tls.files_connect(ip, timeout=timeout)
        except OSError:
            return {"error": "phone_unreachable"}

        try:
            with sock:
                reader = sock.makefile("rb", buffering=65536)
                sock.sendall(f"{token} appslist\n".encode("utf-8"))
                hdr = reader.readline().decode("utf-8", "replace").strip()
                if not hdr:
                    return {"error": "phone_unreachable"}
                if hdr == "ERR unknown":
                    return {"error": "unsupported"}
                if hdr == "ERR auth":
                    return {"error": "auth_failed"}
                if not hdr.startswith("OK "):
                    return {"error": hdr}

                try:
                    count = int(hdr.split()[1])
                except (IndexError, ValueError):
                    return {"error": "bad_response"}

                apps = []
                update_times = {}
                for _ in range(count):
                    line = reader.readline().decode("utf-8", "replace").rstrip("\r\n")
                    parts = line.split("\t", 2)
                    if len(parts) < 3:
                        continue
                    pkg, ut_raw, label = parts[0], parts[1], parts[2].strip()
                    if not _PKG_OK.match(pkg):
                        continue
                    try:
                        ut = int(ut_raw)
                    except ValueError:
                        ut = 0
                    apps.append({"pkg": pkg, "label": label or pkg})
                    update_times[pkg] = ut

                icons_dir = os.path.join(APPS_DIR, "icons")
                os.makedirs(icons_dir, mode=0o755, exist_ok=True)
                apps_json = os.path.join(APPS_DIR, "apps.json")
                _atomic_json(apps_json, apps)

                meta_path = os.path.join(APPS_DIR, _META_NAME)
                had_meta = os.path.exists(meta_path)
                meta = _load_meta(meta_path)

                need = []
                for pkg, ut in update_times.items():
                    icon_file = os.path.join(icons_dir, f"{pkg}.png")
                    has_icon = os.path.isfile(icon_file) and os.path.getsize(icon_file) > 0
                    if force or not has_icon:
                        need.append(pkg)
                    elif pkg in meta:
                        if meta[pkg] != ut:
                            need.append(pkg)
                    elif not had_meta:
                        # Adopt existing PNGs pushed earlier by AppSync without re-downloading all icons once.
                        meta[pkg] = ut
                    else:
                        need.append(pkg)

                fetched = 0
                if need:
                    req = (f"{token} appicons {len(need)}\n" + "".join(f"{p}\n" for p in need)).encode("utf-8")
                    sock.sendall(req)
                    ihdr = reader.readline().decode("utf-8", "replace").strip()
                    if ihdr == "ERR unknown":
                        return {"error": "unsupported"}
                    if not ihdr.startswith("OK "):
                        return {"error": ihdr or "icons_failed"}
                    try:
                        icount = int(ihdr.split()[1])
                    except (IndexError, ValueError):
                        return {"error": "bad_icons_header"}

                    for _ in range(icount):
                        line = reader.readline().decode("utf-8", "replace").rstrip("\r\n")
                        parts = line.split("\t", 1)
                        if len(parts) != 2:
                            return {"error": "bad_icon_entry"}
                        pkg = parts[0]
                        try:
                            ilen = int(parts[1])
                        except ValueError:
                            return {"error": "bad_icon_len"}
                        if ilen < 0 or ilen > _MAX_ICON_BYTES:
                            return {"error": "icon_too_large"}
                        png = _read_exact(reader, ilen) if ilen > 0 else b""
                        if png and _PKG_OK.match(pkg):
                            _atomic_write(os.path.join(icons_dir, f"{pkg}.png"), png)
                            meta[pkg] = update_times.get(pkg, 0)
                            fetched += 1

                # Drop stale icons and metadata for uninstalled packages.
                pruned = 0
                for name in os.listdir(icons_dir):
                    if not name.endswith(".png"):
                        continue
                    stem = name[:-4]
                    if stem not in update_times:
                        try:
                            os.unlink(os.path.join(icons_dir, name))
                            pruned += 1
                        except OSError:
                            pass
                for stale in [k for k in meta if k not in update_times]:
                    del meta[stale]
                _atomic_json(meta_path, meta)

                if fetched > 0 or pruned > 0:
                    try:
                        os.utime(apps_json, None)
                    except OSError:
                        pass

                return {
                    "status": "ok",
                    "apps": len(apps),
                    "icons_fetched": fetched,
                    "icons_cached": len(apps) - fetched,
                    "ms": int((time.monotonic() - t0) * 1000),
                }
        except (OSError, EOFError, ValueError) as e:
            return {"error": f"sync_failed: {e}"}


if __name__ == "__main__":
    force = "--force" in _sys.argv[1:]
    print(json.dumps(sync(force=force)))
