"""TLS for the phone link, both directions, with pinned certificates and no plaintext fallback.

Laptop to phone (control channel and files, the helper's :8140): the laptop makes the phone's key pair, pushes the
PKCS12 over adb with the helper, and keeps the certificate to pin. The token goes only inside that TLS.

Phone to laptop (video, sound, notifications, app list, re-arm): the laptop has a key pair of its own whose
fingerprint the phone gets over adb, and the phone pins it. Inside TLS it first sends a "link secret" derived from the
token, so the laptop knows it is the phone; accept_link() checks that and hands the caller an ordinary socket.

Keys are made once and kept in the private state dir.
"""
import hashlib
import hmac
import os
import select
import socket
import ssl
import subprocess
import threading
import time

import gbos_env

PHONE_KEYSTORE = "/data/local/tmp/gb-files.p12"
KEYSTORE_PASS = "gbos-files"     # must match PhoneFiles.KEYSTORE_PASS; the file's real protection is its mode


def tls_dir():
    return os.path.join(gbos_env.STATE, "files-tls")


def cert_path():
    return os.path.join(tls_dir(), "cert.pem")


def keystore_path():
    return os.path.join(tls_dir(), "gb-files.p12")


def ensure():
    """Path of the PKCS12 for the phone, creating the key pair on first use. None if openssl is missing or fails."""
    d = tls_dir()
    if os.path.exists(keystore_path()) and os.path.exists(cert_path()):
        return keystore_path()
    os.makedirs(d, mode=0o700, exist_ok=True)
    key = os.path.join(d, "key.pem")
    old = os.umask(0o077)
    try:
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                        "-nodes", "-days", "36500", "-subj", "/CN=gbos-phone-files",
                        "-keyout", key, "-out", cert_path()], check=True, capture_output=True, timeout=30)
        subprocess.run(["openssl", "pkcs12", "-export", "-inkey", key, "-in", cert_path(),
                        "-name", "gbos-phone-files", "-out", keystore_path(), "-passout", "pass:" + KEYSTORE_PASS],
                       check=True, capture_output=True, timeout=30)
    except (OSError, subprocess.SubprocessError):
        for f in (keystore_path(), cert_path()):
            try:
                os.unlink(f)
            except OSError:
                pass
        return None
    finally:
        os.umask(old)
    return keystore_path()


def client_context():
    """An SSL context that trusts exactly our certificate (no CA, no hostname: the phone's address changes)."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.load_verify_locations(cert_path())
    return ctx


PHONE_TLS_PORT = 8140

PHONE_LAPTOP_PIN = "/data/local/tmp/gb-laptop.pin"      # the paired PCs' fingerprints, one per line (LinkTls)
# The link token, kept on the phone so that a second PC can join the pairing (it reads it over adb, like the helper's
# key pair) instead of replacing it. Readable only by adb's shell user, as the key pair is.
PHONE_LINK_TOKEN = "/data/local/tmp/gb-link.token"


def adopt_keystore(data):
    """Take the helper's key pair from the phone (a second PC joining the pairing): store it as ours and derive the
    certificate we pin. True on success."""
    d = tls_dir()
    os.makedirs(d, mode=0o700, exist_ok=True)
    old = os.umask(0o077)
    try:
        tmp = keystore_path() + ".new"
        with open(tmp, "wb") as f:
            f.write(data)
        cert_tmp = cert_path() + ".new"
        subprocess.run(["openssl", "pkcs12", "-in", tmp, "-nokeys", "-clcerts", "-passin", "pass:" + KEYSTORE_PASS,
                        "-out", cert_tmp], check=True, capture_output=True, timeout=30)
        with open(cert_tmp) as f:
            text = f.read()
        try:
            text = _pem_block(text)
        except ValueError:
            raise OSError("no certificate in the phone's key store")
        with open(cert_tmp, "w") as f:
            f.write(text)
        os.replace(tmp, keystore_path())
        os.replace(cert_tmp, cert_path())
        return True
    except (OSError, subprocess.SubprocessError):
        for f in (keystore_path() + ".new", cert_path() + ".new"):
            try:
                os.unlink(f)
            except OSError:
                pass
        return False
    finally:
        os.umask(old)


def link_dir():
    return os.path.join(gbos_env.STATE, "link-tls")


def ensure_link():
    """(cert path, key path) of the laptop's own identity, creating it on first use; None if openssl fails."""
    d = link_dir()
    cert, key = os.path.join(d, "cert.pem"), os.path.join(d, "key.pem")
    if os.path.exists(cert) and os.path.exists(key):
        return cert, key
    os.makedirs(d, mode=0o700, exist_ok=True)
    old = os.umask(0o077)
    try:
        tmp = f".{os.getpid()}.tmp"                      # several listeners may start at once: first writer wins
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
                        "-nodes", "-days", "36500", "-subj", "/CN=gbos-laptop",
                        "-keyout", key + tmp, "-out", cert + tmp], check=True, capture_output=True, timeout=30)
        import fcntl
        with open(os.path.join(d, ".lock"), "w") as lk:
            fcntl.flock(lk, fcntl.LOCK_EX)
            if not (os.path.exists(cert) and os.path.exists(key)):
                os.replace(key + tmp, key)
                os.replace(cert + tmp, cert)
    except (OSError, subprocess.SubprocessError):
        return None
    finally:
        os.umask(old)
        for f in (key + f".{os.getpid()}.tmp", cert + f".{os.getpid()}.tmp"):
            try:
                os.unlink(f)
            except OSError:
                pass
    return cert, key


def link_pin():
    """SHA-256 of the laptop certificate, as the phone pins it; None without an identity."""
    ident = ensure_link()
    if not ident:
        return None
    with open(ident[0]) as f:
        return hashlib.sha256(ssl.PEM_cert_to_DER_cert(_pem_block(f.read()))).hexdigest()


def link_secret(token):
    """What the phone sends to prove it is the phone. Derived from the token, so the app that holds it cannot drive
    the helper with it."""
    return hmac.new(token.encode(), b"gbos-link-v1", hashlib.sha256).hexdigest()


def _server_context():
    ident = ensure_link()
    if not ident:
        raise OSError("no laptop TLS identity (is openssl installed?)")
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.num_tickets = 0          # a send-only phone never reads them, and unread data turns its close into a reset
    ctx.load_cert_chain(*ident)
    return ctx


def accept_link(conn, token=None, timeout=5.0):
    """Turn a connection just accepted from the network into the phone's, or raise OSError and close it.

    Does the TLS handshake as the laptop and requires "GBLINK1 <link secret>" inside it, all within `timeout`. Returns
    an ordinary local socket carrying the decrypted stream, so callers keep using select, makefile and friends; set
    TCP options (keepalive, nodelay) on `conn` before calling. Nothing unencrypted is ever accepted."""
    tls = None
    try:
        if token is None:
            with open(os.path.join(gbos_env.STATE, "agent-token")) as f:
                token = f.read().strip()
        if not token:
            raise OSError("no token yet")
        deadline = time.monotonic() + timeout
        conn.settimeout(timeout)
        tls = _server_context().wrap_socket(conn, server_side=True)
        line = b""
        while not line.endswith(b"\n"):
            left = deadline - time.monotonic()
            if left <= 0 or len(line) > 128:
                raise OSError("no link greeting")
            tls.settimeout(left)
            c = tls.recv(1)
            if not c:
                raise OSError("closed before the link greeting")
            line += c
        if not hmac.compare_digest(line, f"GBLINK1 {link_secret(token)}\n".encode()):
            raise OSError("wrong link secret")
        mine, theirs = socket.socketpair()
        threading.Thread(target=_pump, args=(tls, theirs), daemon=True, name="gb-link-tls").start()
        return mine
    except (OSError, ValueError) as e:
        for s in (tls, conn):
            if s is not None:
                try:
                    s.close()
                except OSError:
                    pass
        raise OSError(f"phone link refused: {e}") from e


def _pump(tls, plain):
    """Copy between the TLS socket and the local one until either side ends. One thread for both directions: an SSL
    object must not be used from two at once. Reads from a side only while nothing is waiting to go to the other."""
    to_plain = to_tls = b""
    quickack = getattr(socket, "TCP_QUICKACK", 0)
    try:
        tls.setblocking(False)
        plain.setblocking(False)
        while True:
            if not to_plain and tls.pending():
                to_plain = tls.recv(131072)
            reads = ([] if to_plain else [tls]) + ([] if to_tls else [plain])
            writes = ([plain] if to_plain else []) + ([tls] if to_tls else [])
            ready_r, ready_w, _ = select.select(reads, writes, [], 30.0)
            if to_tls and not ready_r and not ready_w:
                return          # the phone has taken nothing for 30 s: gone, and nothing else would tell us
            if tls in ready_r:
                try:
                    to_plain = tls.recv(131072)
                    if not to_plain:
                        return
                    if quickack:
                        try:
                            tls.setsockopt(socket.IPPROTO_TCP, quickack, 1)
                        except OSError:
                            pass
                except (ssl.SSLWantReadError, ssl.SSLWantWriteError):
                    pass
            if plain in ready_r:
                to_tls = plain.recv(131072)
                if not to_tls:
                    return
            if to_plain:
                try:
                    to_plain = to_plain[plain.send(to_plain):]
                except BlockingIOError:
                    pass
            if to_tls:
                try:
                    to_tls = to_tls[tls.send(to_tls):]
                except (ssl.SSLWantReadError, ssl.SSLWantWriteError):
                    pass
    except (OSError, ValueError):
        pass
    finally:
        # what the phone sent just before closing still reaches the reader
        try:
            if to_plain:
                plain.settimeout(2.0)
                plain.sendall(to_plain)
        except OSError:
            pass
        for s in (tls, plain):
            try:
                s.close()
            except OSError:
                pass


def phone_call(ip, token, line, timeout=2.0):
    """One request to the phone helper over its TLS port; its one-line reply, or None. The phone must present the
    pinned certificate before the token (or anything else) is sent."""
    if not ip or not token or not os.path.exists(cert_path()):
        return None
    import socket
    try:
        raw = socket.create_connection((ip, PHONE_TLS_PORT), timeout=min(timeout, 3.0))
    except OSError:
        return None
    try:
        s = client_context().wrap_socket(raw)
        s.settimeout(timeout)
        if hashlib.sha256(s.getpeercert(binary_form=True)).hexdigest() != pinned_fingerprint():
            return None
        s.sendall(f"{token} {line}\n".encode())
        data = b""
        while b"\n" not in data and len(data) < 4096:
            chunk = s.recv(4096)
            if not chunk:
                break
            data += chunk
        return data.split(b"\n", 1)[0].decode("utf-8", "replace") if data else None
    except (OSError, ssl.SSLError, ValueError):
        return None
    finally:
        try:
            raw.close()
        except OSError:
            pass


def files_connect(ip, timeout=5.0):
    """A pinned TLS connection to the helper's :8140 protocol (files, appslist, appicons). Raises OSError if unreachable
    or the certificate does not match our pinned cert."""
    import socket
    if not ip or not os.path.exists(cert_path()):
        raise OSError("no phone address or pinned certificate")
    raw = socket.create_connection((ip, PHONE_TLS_PORT), timeout=min(timeout, 3.0))
    try:
        raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s = client_context().wrap_socket(raw)
    except (OSError, ValueError) as e:
        raw.close()
        raise OSError(f"TLS with {ip}: {e}") from e
    try:
        s.settimeout(timeout)
        if hashlib.sha256(s.getpeercert(binary_form=True)).hexdigest() != pinned_fingerprint():
            raise OSError(f"{ip} presents a different certificate")
        return s
    except BaseException:
        s.close()
        raise


def control_connect(ip, token, timeout=2.0):
    """A connection to the helper's control protocol (touch, keys, cast commands) over TLS, ready for
    "<token> <verb>" lines. Raises OSError (ssl errors are OSError) if the phone can't be reached, doesn't present the
    pinned certificate (checked before the token is sent), or runs a helper too old to offer it. There is no
    plaintext fallback."""
    import socket
    if not ip or not token or not os.path.exists(cert_path()):
        raise OSError("no phone address, token or pinned certificate")
    raw = socket.create_connection((ip, PHONE_TLS_PORT), timeout=timeout)
    try:
        raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s = client_context().wrap_socket(raw)
    except (OSError, ValueError) as e:
        raw.close()
        raise OSError(f"TLS with {ip}: {e}") from e
    try:
        s.settimeout(timeout)
        if hashlib.sha256(s.getpeercert(binary_form=True)).hexdigest() != pinned_fingerprint():
            raise OSError(f"{ip} presents a different certificate")
        s.sendall(f"{token} control\n".encode())
        data = b""
        while b"\n" not in data and len(data) < 256:
            chunk = s.recv(64)
            if not chunk:
                break
            data += chunk
        if data.strip() != b"OK control":
            raise OSError(f"{ip} refused the control channel: {data[:60]!r}")
        return s
    except BaseException:
        s.close()
        raise


def drain(sock):
    """Throw away whatever replies are waiting on an idle control connection without blocking; False once the phone
    has closed it. (select + MSG_PEEK doesn't work on TLS: a readable socket may hold only handshake records.)"""
    old = sock.gettimeout()
    try:
        sock.setblocking(False)
        while True:
            try:
                if not sock.recv(4096):
                    return False
            except (ssl.SSLWantReadError, ssl.SSLWantWriteError, BlockingIOError):
                return True
    except (OSError, ValueError):
        return False
    finally:
        try:
            sock.settimeout(old)
        except OSError:
            pass


class ControlLine:
    """One control connection to the phone helper, kept open and shared by everything in this process that asks it
    small questions. A new connection for each question costs the phone a TLS handshake and a radio wake-up: about 12
    a minute with nothing open (MEASURED 2026-12-23). Only for commands that are harmless to repeat: a question on a
    connection the phone dropped meanwhile is asked again on a new one."""

    def __init__(self):
        self._lock = threading.Lock()
        self._sock = None
        self._key = None

    def _close(self):
        s, self._sock = self._sock, None
        if s is not None:
            try:
                s.close()
            except OSError:
                pass

    def ask(self, ip, token, cmds, timeout=2.0, answers=None):
        """The one-line answer to each command, in order, all sent together. Shorter than cmds when the phone cannot
        be reached or did not answer one in time (a helper too old for it). answers: how many of the commands have
        one, if not all."""
        want = len(cmds) if answers is None else answers
        with self._lock:
            if self._sock is not None and (self._key != (ip, token) or not drain(self._sock)):
                self._close()
            while True:
                kept = self._sock is not None
                data = b""
                try:
                    if not kept:
                        self._sock = control_connect(ip, token, timeout=timeout)
                        self._key = (ip, token)
                    self._sock.settimeout(timeout)
                    self._sock.sendall("".join(f"{token} {c}\n" for c in cmds).encode())
                    while data.count(b"\n") < want:
                        chunk = self._sock.recv(4096)
                        if not chunk:
                            raise OSError("closed by the phone")
                        data += chunk
                except OSError:
                    self._close()               # a late answer must never be read as the next question's
                    if kept and not data:
                        continue
                return [ln.decode("utf-8", "replace").strip() for ln in data.split(b"\n")[:-1]][:want]

    def close(self):
        with self._lock:
            self._close()


control_line = ControlLine()        # this process's


def phone_proves_identity(ip, token, timeout=2.0):
    """True only if ip is our phone helper: it must present the pinned certificate, and only then is the token sent,
    inside TLS. The way to vet an address before trusting it: the older check sent the token in clear to whatever
    address it was checking, so an impostor that got itself checked received the token."""
    r = phone_call(ip, token, "hello", timeout)
    return bool(r and r.startswith("OK gbfiles"))


def _pem_block(text):
    """Just the certificate: openssl's pkcs12 export puts "Bag Attributes" lines in front of it, and
    ssl.PEM_cert_to_DER_cert refuses anything before the BEGIN line."""
    i = text.find("-----BEGIN CERTIFICATE-----")
    j = text.find("-----END CERTIFICATE-----", i)
    if i < 0 or j < 0:
        raise ValueError("no certificate")
    return text[i:j + len("-----END CERTIFICATE-----")] + "\n"


def pinned_fingerprint():
    with open(cert_path()) as f:
        der = ssl.PEM_cert_to_DER_cert(_pem_block(f.read()))
    return hashlib.sha256(der).hexdigest()
