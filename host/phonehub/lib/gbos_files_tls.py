"""TLS identity for the phone's file server (gb-touch.jar PhoneFiles, :8140) and the laptop's pin of it.

The laptop makes the key pair, pushes the PKCS12 to the phone over adb with the helper, and keeps the certificate to
pin: the phone side serves files only with this keystore, the laptop only talks to a server presenting this exact
certificate. Made once, kept in the private state dir.
"""
import hashlib
import os
import ssl
import subprocess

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


def phone_proves_identity(ip, token, timeout=2.0):
    """True only if ip is our phone helper: it must present the pinned certificate, and only then is the token sent,
    inside TLS. The way to vet an address before trusting it: the older check sent the token in clear to whatever
    address it was checking, so an impostor that got itself checked received the token."""
    r = phone_call(ip, token, "hello", timeout)
    return bool(r and r.startswith("OK gbfiles"))


def pinned_fingerprint():
    with open(cert_path()) as f:
        der = ssl.PEM_cert_to_DER_cert(f.read())
    return hashlib.sha256(der).hexdigest()
