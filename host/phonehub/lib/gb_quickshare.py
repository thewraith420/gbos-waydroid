"""Quick Share (Android's Nearby Share) over Wi-Fi LAN: the wire format, the key exchange and the encrypted channel.

Written from the public-domain protocol notes of NearDrop (https://github.com/grishka/NearDrop, PROTOCOL.md, Unlicense),
with field numbers taken from Google's published Nearby protocol buffer definitions. No protobuf library or generated
code: the few messages used here are encoded and decoded by hand below, so this works with whatever Python a distribution
ships. Needs the `cryptography` package (Debian/Ubuntu: python3-cryptography) for P-256 and AES.

Roles: the receiving side is the server (listens on TCP, advertises over mDNS), the sending side is the client.
Every message on the socket is a protocol buffer with a 4-byte big-endian length in front.

    client                                   server
    connection request, UKEY2 client init  ->
                                           <- UKEY2 server init
    UKEY2 client finish                    ->
    connection response                    <> connection response
    -- everything after this is a SecureMessage (AES-256-CBC + HMAC-SHA256), offline frames inside --
    paired key encryption / result         <> (both ways, placeholder contents)
    introduction (what is being sent)      ->
                                           <- response (accept / reject), after the user sees the 4-digit code
    file chunks                            ->
    disconnection                          ->
"""
import base64
import hashlib
import hmac
import os
import secrets
import socket
import struct
import threading

# ---------------------------------------------------------------------------------------------------- protobuf, by hand

_U64 = (1 << 64) - 1


def _varint(n):
    n &= _U64                   # negative int32/int64 go out as ten bytes, as protobuf does
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def pb(*fields):
    """Encode (number, value) pairs. int/bool -> varint, bytes/str -> length-delimited (an already encoded
    message is bytes), list -> repeated, None -> left out."""
    out = bytearray()
    for num, val in fields:
        for v in (val if isinstance(val, list) else [val]):
            if v is None:
                continue
            if isinstance(v, bool) or isinstance(v, int):
                out += _varint(num << 3) + _varint(int(v))
            else:
                b = v.encode() if isinstance(v, str) else bytes(v)
                out += _varint(num << 3 | 2) + _varint(len(b)) + b
    return bytes(out)


class Msg(dict):
    """A decoded message: field number -> list of raw values (int for varints and fixed, bytes otherwise)."""

    def get1(self, num, default=None):
        v = self.get(num)
        return v[0] if v else default

    def int(self, num, default=0):
        v = self.get1(num)
        return default if v is None or not isinstance(v, int) else v

    def sint(self, num, default=0):
        """An int64/int32 field, two's complement (protobuf sends negatives as 64-bit)."""
        v = self.int(num, default)
        return v - (1 << 64) if v >= 1 << 63 else v

    def bytes(self, num, default=b""):
        v = self.get1(num)
        return v if isinstance(v, (bytes, bytearray)) else default

    def str(self, num, default=""):
        return self.bytes(num).decode("utf-8", "replace") or default

    def msg(self, num):
        return parse(self.bytes(num))

    def msgs(self, num):
        return [parse(v) for v in self.get(num, []) if isinstance(v, (bytes, bytearray))]


class ProtoError(ValueError):
    pass


def _read_varint(data, i):
    n = shift = 0
    while True:
        if i >= len(data) or shift > 63:
            raise ProtoError("truncated varint")
        b = data[i]
        i += 1
        n |= (b & 0x7F) << shift
        if not b & 0x80:
            return n, i
        shift += 7


def parse(data):
    m = Msg()
    i = 0
    data = bytes(data)
    while i < len(data):
        key, i = _read_varint(data, i)
        num, wt = key >> 3, key & 7
        if wt == 0:
            v, i = _read_varint(data, i)
        elif wt == 2:
            ln, i = _read_varint(data, i)
            if i + ln > len(data):
                raise ProtoError("truncated field")
            v, i = data[i:i + ln], i + ln
        elif wt == 1:
            if i + 8 > len(data):
                raise ProtoError("truncated fixed64")
            v, i = struct.unpack_from("<Q", data, i)[0], i + 8
        elif wt == 5:
            if i + 4 > len(data):
                raise ProtoError("truncated fixed32")
            v, i = struct.unpack_from("<I", data, i)[0], i + 4
        else:
            raise ProtoError("wire type %d" % wt)
        m.setdefault(num, []).append(v)
    return m


# message and enum numbers (Google's Nearby .proto files)
# OfflineFrame: version=1 v1=2. Its V1Frame: type=1 connection_request=2 connection_response=3 payload_transfer=4
# keep_alive=6 disconnection=7
OFF_CONNECTION_REQUEST, OFF_CONNECTION_RESPONSE, OFF_PAYLOAD_TRANSFER, OFF_BANDWIDTH_UPGRADE, OFF_KEEP_ALIVE, \
    OFF_DISCONNECTION = 1, 2, 3, 4, 5, 6
MEDIUM_WIFI_LAN = 5
OS_LINUX = 100
PT_DATA, PT_CONTROL = 1, 2                      # PayloadTransferFrame.packet_type
PAYLOAD_BYTES, PAYLOAD_FILE = 1, 2              # PayloadHeader.type
LAST_CHUNK = 1
# Ukey2Message.message_type
UKEY_ALERT, UKEY_CLIENT_INIT, UKEY_SERVER_INIT, UKEY_CLIENT_FINISH = 1, 2, 3, 4
P256_SHA512 = 100
NEXT_PROTOCOL = "AES_256_CBC-HMAC_SHA256"
# sharing V1Frame.type
SH_INTRODUCTION, SH_RESPONSE, SH_PAIRED_KEY_ENCRYPTION, SH_PAIRED_KEY_RESULT, SH_CERTIFICATE_INFO, SH_CANCEL = \
    1, 2, 3, 4, 5, 6
# sharing ConnectionResponseFrame.status
ACCEPT, REJECT, NOT_ENOUGH_SPACE, UNSUPPORTED_ATTACHMENT, TIMED_OUT = 1, 2, 3, 4, 5
PAIRED_KEY_UNABLE = 3
# FileMetadata.type
FILE_TYPES = {"image": 1, "video": 2, "audio": 4}
TEXT_URL = 2


def offline_frame(ftype, field=None, body=None):
    """An OfflineFrame (version V1) of `ftype`, with its body message in V1Frame field `field`."""
    return pb((1, 1), (2, pb((1, ftype), (field, body) if field else (0, None))))


def sharing_frame(ftype, field=None, body=None):
    """A Nearby Share Frame (version V1); it travels as a BYTES payload."""
    return pb((1, 1), (2, pb((1, ftype), (field, body) if field else (0, None))))


def parse_offline(data):
    """(frame type, V1Frame message) of an OfflineFrame."""
    v1 = parse(data).msg(2)
    return v1.int(1), v1


def parse_sharing(data):
    v1 = parse(data).msg(2)
    return v1.int(1), v1


# ---------------------------------------------------------------------------------------------------- discovery

SERVICE_TYPE = "_FC9F5ED42C8A._tcp"
DEVICE_PHONE, DEVICE_TABLET, DEVICE_LAPTOP = 1, 2, 3


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64u(s):
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def device_name():
    """The name other devices show for this PC: GB_QS_NAME, else the pretty hostname, else the hostname."""
    import subprocess
    name = os.environ.get("GB_QS_NAME", "").strip()
    if not name:
        try:
            name = subprocess.run(["hostnamectl", "--pretty"], capture_output=True, text=True, timeout=5).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            name = ""
    return name or socket.gethostname() or "Linux PC"


def new_endpoint_id():
    alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    return "".join(secrets.choice(alphabet) for _ in range(4))


def mdns_name(endpoint_id):
    """The mDNS instance name: 0x23, the endpoint id, the Nearby Share service id (SHA256("NearbySharing")[:3]), 0 0."""
    return b64u(b"\x23" + endpoint_id.encode() + b"\xfc\x9f\x5e\x00\x00")


def endpoint_info(name, device_type=DEVICE_LAPTOP):
    """Device type and visible name, as the TXT record `n` and in a connection request: one byte of flags
    (version 0, visible, the type), 16 random bytes (only meaningful with Google's servers), then the name."""
    raw = name.encode()[:120]
    while raw:                          # never cut a UTF-8 character in half
        try:
            raw.decode()
            break
        except UnicodeDecodeError:
            raw = raw[:-1]
    return bytes([(device_type & 7) << 1]) + secrets.token_bytes(16) + bytes([len(raw)]) + raw


def parse_endpoint_info_full(info):
    """A peer's endpoint info: {"type", "hidden", "name" (None when hidden), "tlv": {record type: bytes}}.
    Record type 1 is the QR code data (see QrKey)."""
    out = {"type": 0, "hidden": True, "name": None, "tlv": {}}
    if not info or len(info) < 17:
        return out
    out["type"] = (info[0] >> 1) & 7
    out["hidden"] = bool((info[0] >> 4) & 1)
    i = 17
    if not out["hidden"] and i < len(info):
        n = info[i]
        out["name"] = info[i + 1:i + 1 + n].decode("utf-8", "replace") or None
        i += 1 + n
    while i + 2 <= len(info):
        t, n = info[i], info[i + 1]
        out["tlv"][t] = info[i + 2:i + 2 + n]
        i += 2 + n
    return out


def parse_endpoint_info(info):
    """(device type, name or None) of a peer's endpoint info."""
    ep = parse_endpoint_info_full(info)
    return ep["type"], ep["name"]


def pin_code(auth_string):
    """The 4-digit code both screens show, from the UKEY2 authentication string (Chromium's ToFourDigitString:
    Java-style signed bytes and C++ remainders, which keep the sign)."""
    def cmod(a, n):
        r = abs(a) % n
        return -r if a < 0 else r
    h, mult = 0, 1
    for b in auth_string:
        h = cmod(h + (b - 256 if b > 127 else b) * mult, 9973)
        mult = cmod(mult * 31, 9973)
    return "%04d" % abs(h)


# ---------------------------------------------------------------------------------------------------- crypto

def hkdf(ikm, salt, info, length=32):
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    out, t, i = b"", b"", 1
    while len(out) < length:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest()
        out += t
        i += 1
    return out[:length]


def _crypto():
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    from cryptography.hazmat.primitives import padding
    return ec, Cipher, algorithms, modes, padding


def crypto_available():
    try:
        _crypto()
        return True
    except ImportError:
        return False


def _int_bytes(n):
    """Java BigInteger.toByteArray of a positive number: big-endian, with a 0 byte in front if the top bit is set."""
    b = n.to_bytes(32, "big")
    return b"\x00" + b if b[0] & 0x80 else b


def _public_key_message(pub):
    nums = pub.public_numbers()
    return pb((1, 1), (2, pb((1, _int_bytes(nums.x)), (2, _int_bytes(nums.y)))))      # GenericPublicKey, EC_P256


def _load_public_key(data):
    ec = _crypto()[0]
    gpk = parse(data)
    if gpk.int(1) != 1:
        raise ProtoError("public key is not EC P-256")
    k = gpk.msg(2)
    x = int.from_bytes(k.bytes(1), "big", signed=True)
    y = int.from_bytes(k.bytes(2), "big", signed=True)
    if x <= 0 or y <= 0:
        raise ProtoError("bad public key coordinates")
    return ec.EllipticCurvePublicNumbers(x, y, ec.SECP256R1()).public_key()


class Keys:
    """The four keys of a finished UKEY2 exchange, from this side's point of view, and the 4-digit code."""

    def __init__(self, shared_secret, m1, m2, server):
        dhs = hashlib.sha256(shared_secret).digest()
        auth = hkdf(dhs, b"UKEY2 v1 auth", m1 + m2)
        nxt = hkdf(dhs, b"UKEY2 v1 next", m1 + m2)
        d2d_salt = hashlib.sha256(b"D2D").digest()
        client = hkdf(nxt, d2d_salt, b"client")
        server_k = hkdf(nxt, d2d_salt, b"server")
        sm_salt = hashlib.sha256(b"SecureMessage").digest()
        mine, theirs = (server_k, client) if server else (client, server_k)
        self.encrypt = hkdf(mine, sm_salt, b"ENC:2")
        self.send_hmac = hkdf(mine, sm_salt, b"SIG:1")
        self.decrypt = hkdf(theirs, sm_salt, b"ENC:2")
        self.recv_hmac = hkdf(theirs, sm_salt, b"SIG:1")
        self.auth = auth
        self.pin = pin_code(auth)


# ---------------------------------------------------------------------------------------------------- the connection

MAX_FRAME = 8 << 20             # Android's file chunks are well under this; anything bigger is refused
CHUNK = 512 << 10               # what this side sends a file in


class Closed(Exception):
    pass


class Channel:
    """One TCP connection: plain frames until the key exchange is done, then SecureMessages. send() is safe from
    several threads (the keep-alive timer writes too)."""

    def __init__(self, sock):
        self.sock = sock
        self.keys = None
        self._send_seq = 0
        self._recv_seq = 0
        self._wlock = threading.Lock()
        self._payload_id = secrets.randbelow(1 << 62) + 1

    # -- raw frames
    def _recv_exact(self, n):
        buf = bytearray()
        while len(buf) < n:
            try:
                part = self.sock.recv(n - len(buf))
            except OSError as e:
                raise Closed(str(e))
            if not part:
                raise Closed("connection closed")
            buf += part
        return bytes(buf)

    def recv_raw(self):
        (n,) = struct.unpack(">I", self._recv_exact(4))
        if n > MAX_FRAME:
            raise ProtoError("frame of %d bytes" % n)
        return self._recv_exact(n)

    def send_raw(self, data):
        with self._wlock:
            self._send_locked(data)

    def _send_locked(self, data):
        try:
            self.sock.sendall(struct.pack(">I", len(data)) + data)
        except OSError as e:
            raise Closed(str(e))

    # -- the encrypted layer
    def send(self, offline):
        """Send an OfflineFrame: encrypted once the keys are known."""
        if self.keys is None:
            self.send_raw(offline)
            return
        _ec, Cipher, algorithms, modes, padding = _crypto()
        with self._wlock:
            self._send_seq += 1
            d2d = pb((1, offline), (2, self._send_seq))
            iv = os.urandom(16)
            pad = padding.PKCS7(128).padder()
            enc = Cipher(algorithms.AES(self.keys.encrypt), modes.CBC(iv)).encryptor()
            body = enc.update(pad.update(d2d) + pad.finalize()) + enc.finalize()
            header = pb((1, 1), (2, 2), (5, iv), (6, pb((1, 13), (2, 1))))     # HMAC_SHA256, AES_256_CBC, D2D msg
            hab = pb((1, header), (2, body))
            sig = hmac.new(self.keys.send_hmac, hab, hashlib.sha256).digest()
            self._send_locked(pb((1, hab), (2, sig)))

    def recv(self):
        """The next OfflineFrame (decrypted and checked once the keys are known)."""
        data = self.recv_raw()
        if self.keys is None:
            return data
        _ec, Cipher, algorithms, modes, padding = _crypto()
        sm = parse(data)
        hab, sig = sm.bytes(1), sm.bytes(2)
        if not hmac.compare_digest(hmac.new(self.keys.recv_hmac, hab, hashlib.sha256).digest(), sig):
            raise ProtoError("bad signature")
        hb = parse(hab)
        header = hb.msg(1)
        iv = header.bytes(5)
        if header.int(2) != 2 or len(iv) != 16:
            raise ProtoError("unexpected encryption scheme")
        dec = Cipher(algorithms.AES(self.keys.decrypt), modes.CBC(iv)).decryptor()
        unpad = padding.PKCS7(128).unpadder()
        d2d = parse(unpad.update(dec.update(hb.bytes(2)) + dec.finalize()) + unpad.finalize())
        self._recv_seq += 1
        if d2d.int(2) != self._recv_seq:
            raise ProtoError("out-of-order message %d (expected %d)" % (d2d.int(2), self._recv_seq))
        return d2d.bytes(1)

    # -- the payload layer
    def next_payload_id(self):
        self._payload_id += 1
        return self._payload_id

    def send_bytes_payload(self, data):
        """A negotiation message: the whole thing in one chunk, then an empty LAST_CHUNK (as Android does)."""
        pid = self.next_payload_id()
        hdr = pb((1, pid), (2, PAYLOAD_BYTES), (3, len(data)))
        for flags, offset, body in ((0, 0, data), (LAST_CHUNK, len(data), b"")):
            ptf = pb((1, PT_DATA), (2, hdr), (3, pb((1, flags), (2, offset), (3, body))))
            self.send(offline_frame(OFF_PAYLOAD_TRANSFER, 4, ptf))

    def send_sharing(self, ftype, field=None, body=None):
        self.send_bytes_payload(sharing_frame(ftype, field, body))

    def send_file_chunk(self, pid, total, offset, body, last, name=None):
        hdr = pb((1, pid), (2, PAYLOAD_FILE), (3, total), (5, name))
        ptf = pb((1, PT_DATA), (2, hdr), (3, pb((1, LAST_CHUNK if last else 0), (2, offset), (3, body))))
        self.send(offline_frame(OFF_PAYLOAD_TRANSFER, 4, ptf))

    def send_keep_alive(self):
        self.send(offline_frame(OFF_KEEP_ALIVE, 6, pb((1, False))))

    def send_disconnection(self):
        self.send(offline_frame(OFF_DISCONNECTION, 7, pb((1, False))))

    def close(self):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()


def server_handshake(ch):
    """Receiver side, from the first byte to an encrypted channel. Returns (peer endpoint id, peer endpoint info)."""
    ftype, v1 = parse_offline(ch.recv_raw())
    if ftype != OFF_CONNECTION_REQUEST:
        raise ProtoError("expected a connection request, got frame type %d" % ftype)
    req = v1.msg(2)
    peer_id, peer_info = req.str(1), req.bytes(6)

    m1 = ch.recv_raw()                              # Ukey2Message(CLIENT_INIT), kept as sent for the key derivation
    msg = parse(m1)
    if msg.int(1) != UKEY_CLIENT_INIT:
        raise ProtoError("expected UKEY2 client init")
    init = msg.msg(2)
    if init.int(1) != 1:
        raise ProtoError("UKEY2 version %d" % init.int(1))
    if len(init.bytes(2)) != 32:
        raise ProtoError("UKEY2 random")
    commitment = next((c.bytes(2) for c in init.msgs(3) if c.int(1) == P256_SHA512), None)
    if commitment is None:
        ch.send_raw(pb((1, UKEY_ALERT), (2, pb((1, 102)))))        # BAD_HANDSHAKE_CIPHER
        raise ProtoError("peer offers no P-256 handshake")
    if init.str(4) != NEXT_PROTOCOL:
        raise ProtoError("next protocol %r" % init.str(4))

    ec = _crypto()[0]
    priv = ec.generate_private_key(ec.SECP256R1())
    m2 = pb((1, UKEY_SERVER_INIT),
            (2, pb((1, 1), (2, os.urandom(32)), (3, P256_SHA512), (4, _public_key_message(priv.public_key())))))
    ch.send_raw(m2)

    fin_raw = ch.recv_raw()
    fin = parse(fin_raw)
    if fin.int(1) != UKEY_CLIENT_FINISH:
        raise ProtoError("expected UKEY2 client finish")
    if not hmac.compare_digest(hashlib.sha512(fin_raw).digest(), commitment):
        raise ProtoError("client finish does not match its commitment")
    peer_pub = _load_public_key(fin.msg(2).bytes(1))
    keys = Keys(priv.exchange(ec.ECDH(), peer_pub), m1, m2, server=True)

    # both sides send a plain connection response; the encrypted layer starts after them
    ftype, v1 = parse_offline(ch.recv_raw())
    if ftype != OFF_CONNECTION_RESPONSE:
        raise ProtoError("expected a connection response, got frame type %d" % ftype)
    ch.send_raw(connection_response())
    ch.keys = keys
    return peer_id, peer_info


def client_handshake(ch, endpoint_id, info):
    """Sender side: connection request and UKEY2 as the client. Returns the keys' 4-digit code."""
    ch.send_raw(offline_frame(OFF_CONNECTION_REQUEST, 2,
                              pb((1, endpoint_id), (2, ""), (5, [MEDIUM_WIFI_LAN]), (6, info))))
    ec = _crypto()[0]
    priv = ec.generate_private_key(ec.SECP256R1())
    fin = pb((1, UKEY_CLIENT_FINISH), (2, pb((1, _public_key_message(priv.public_key())))))
    m1 = pb((1, UKEY_CLIENT_INIT),
            (2, pb((1, 1), (2, os.urandom(32)), (3, pb((1, P256_SHA512), (2, hashlib.sha512(fin).digest()))),
                   (4, NEXT_PROTOCOL))))
    ch.send_raw(m1)
    m2 = ch.recv_raw()
    msg = parse(m2)
    if msg.int(1) == UKEY_ALERT:
        raise ProtoError("receiver refused the key exchange (alert %d)" % msg.msg(2).int(1))
    if msg.int(1) != UKEY_SERVER_INIT:
        raise ProtoError("expected UKEY2 server init")
    sinit = msg.msg(2)
    if sinit.int(1) != 1 or sinit.int(3) != P256_SHA512:
        raise ProtoError("unsupported UKEY2 server init")
    ch.send_raw(fin)
    keys = Keys(priv.exchange(ec.ECDH(), _load_public_key(sinit.bytes(4))), m1, m2, server=False)
    ch.send_raw(connection_response())
    ftype, v1 = parse_offline(ch.recv_raw())
    if ftype != OFF_CONNECTION_RESPONSE:
        raise ProtoError("expected a connection response, got frame type %d" % ftype)
    if v1.msg(3).int(3) != 1:
        raise ProtoError("receiver rejected the connection")
    ch.keys = keys
    return keys.pin


def connection_response():
    # status 0 (deprecated field, still read by older Android), response ACCEPT, os_info LINUX
    return offline_frame(OFF_CONNECTION_RESPONSE, 3, pb((1, 0), (3, 1), (4, pb((1, OS_LINUX)))))


def paired_key_encryption():
    # Placeholder contents: the real ones need Google's servers (contacts visibility). Android accepts random bytes.
    return pb((1, os.urandom(72)), (2, os.urandom(6)))


def paired_key_result():
    return pb((1, PAIRED_KEY_UNABLE))


class PayloadReader:
    """Reassembles BYTES payloads (the Nearby Share frames) from PAYLOAD_TRANSFER frames. FILE chunks are handed to
    on_file(payload_id, total_size, offset, body, last)."""

    MAX_BYTES = 4 << 20

    def __init__(self, on_file):
        self.on_file = on_file
        self._bufs = {}

    def feed(self, v1):
        """Feed a PAYLOAD_TRANSFER V1Frame; returns a finished BYTES payload, or None."""
        ptf = v1.msg(4)
        if ptf.int(1) == PT_CONTROL:
            event = ptf.msg(4).int(1)
            if event in (1, 2):         # PAYLOAD_ERROR, PAYLOAD_CANCELED; 3 is a (deprecated) received-ack
                raise Closed("the other side cancelled (control event %d)" % event)
            return None
        if ptf.int(1) != PT_DATA:       # PAYLOAD_ACK
            return None
        hdr, chunk = ptf.msg(2), ptf.msg(3)
        pid, ptype, total = hdr.sint(1), hdr.int(2), hdr.sint(3)
        flags, offset, body = chunk.int(1), chunk.sint(2), chunk.bytes(3)
        last = bool(flags & LAST_CHUNK)
        if ptype == PAYLOAD_FILE:
            self.on_file(pid, total, offset, body, last)
            return None
        buf = self._bufs.setdefault(pid, bytearray())
        if offset != len(buf):
            raise ProtoError("payload %d: chunk at %d, expected %d" % (pid, offset, len(buf)))
        buf += body
        if len(buf) > self.MAX_BYTES:
            raise ProtoError("payload %d is too large" % pid)
        if last:
            return bytes(self._bufs.pop(pid))
        return None


# ---------------------------------------------------------------------------------------------------- sending

QR_URL = "https://quickshare.google/qrcode#key="


class QrKey:
    """The key behind a Quick Share QR code. An Android phone that scans the code (or opens its link in any other way)
    starts receiving and advertises a token derived from the key, so this side can tell it apart from every other
    device; signing the connection with the key lets that phone skip its Accept prompt, because whoever scanned or
    opened the link already chose this PC."""

    def __init__(self):
        from cryptography.hazmat.primitives import serialization
        ec = _crypto()[0]
        self._priv = ec.generate_private_key(ec.SECP256R1())
        point = self._priv.public_key().public_bytes(serialization.Encoding.X962,
                                                     serialization.PublicFormat.CompressedPoint)
        self.key = b"\x00\x00" + point            # a 2-byte version 0, then the compressed point (02/03 + X)
        self.url = QR_URL + b64u(self.key)
        self.token = hkdf(self.key, b"", b"advertisingContext", 16)
        self._name_key = hkdf(self.key, b"", b"encryptionKey", 16)

    def match(self, info):
        """None unless a peer's endpoint info comes from the device that opened this key's link; then its name
        ("" if it hides it)."""
        ep = parse_endpoint_info_full(info)
        rec = ep["tlv"].get(1)
        if rec is None:
            return None
        if hmac.compare_digest(rec, self.token):
            return ep["name"] or ""
        if len(rec) < 12 + 16:
            return None
        try:                            # a hidden phone: its name, encrypted with the key
            from cryptography.hazmat.primitives.ciphers.aead import AESGCM
            return AESGCM(self._name_key).decrypt(rec[:12], rec[12:], self.token).decode("utf-8", "replace")
        except Exception:
            return None

    def sign(self, auth):
        """ECDSA-SHA256 of the connection's UKEY2 auth string, as R || S (64 bytes)."""
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
        ec = _crypto()[0]
        r, s = decode_dss_signature(self._priv.sign(auth, ec.ECDSA(hashes.SHA256())))
        return r.to_bytes(32, "big") + s.to_bytes(32, "big")


def file_type(mime):
    return FILE_TYPES.get((mime or "").split("/", 1)[0], 0)


class Sender:
    """Sends files to a receiver over a connected socket, as the client. Run send() on its own thread; abort() from
    any other. Callbacks run on the sending thread:
        on_code(pin)                    the 4-digit code, as soon as the keys are agreed
        on_waiting()                    the receiver has the list and is asking its user
        on_progress(sent, total)        bytes of file data sent so far
    send() returns ACCEPT once everything went out, or the receiver's answer (REJECT, NOT_ENOUGH_SPACE, ...); it
    raises Closed or ProtoError when the connection fails."""

    def __init__(self, sock, my_name, files, qr=None, on_code=None, on_waiting=None, on_progress=None):
        self.ch = Channel(sock)
        self.my_name = my_name
        self.files = files              # [(path, name, size, mime)]
        self.qr = qr
        self.on_code = on_code or (lambda pin: None)
        self.on_waiting = on_waiting or (lambda: None)
        self.on_progress = on_progress or (lambda sent, total: None)
        self.stop = threading.Event()
        self.peer_gone = threading.Event()
        self.peer_error = None

    def abort(self):
        self.stop.set()
        try:
            self.ch.send_sharing(SH_CANCEL)
        except Exception:
            pass
        self.ch.close()

    def _keep_alive(self):
        while not self.stop.wait(10):
            try:
                self.ch.send_keep_alive()
            except Exception:
                return

    def _negotiate(self):
        """Up to the receiver's answer."""
        reader = PayloadReader(self._no_files)
        ids = []
        intro_sent = False
        while True:
            ftype, v1 = parse_offline(self.ch.recv())
            if ftype == OFF_DISCONNECTION:
                raise Closed("the receiver closed the connection")
            if ftype != OFF_PAYLOAD_TRANSFER:
                continue                # keep-alives, and bandwidth upgrades (only Wi-Fi LAN was offered)
            data = reader.feed(v1)
            if data is None:
                continue
            stype, sv1 = parse_sharing(data)
            if stype == SH_PAIRED_KEY_ENCRYPTION:
                self.ch.send_sharing(SH_PAIRED_KEY_RESULT, 5, paired_key_result())
            elif stype == SH_PAIRED_KEY_RESULT and not intro_sent:
                metas = []
                for path, name, size, mime in self.files:
                    pid = self.ch.next_payload_id()
                    ids.append(pid)
                    metas.append(pb((1, name), (2, file_type(mime)), (3, pid), (4, size),
                                    (5, mime or "application/octet-stream"), (6, secrets.randbelow(1 << 62))))
                self.ch.send_sharing(SH_INTRODUCTION, 2, pb((1, metas)))
                intro_sent = True
                self.on_waiting()
            elif stype == SH_RESPONSE and intro_sent:
                return sv1.msg(3).int(1), ids
            elif stype == SH_CANCEL:
                raise Closed("the receiver cancelled")

    @staticmethod
    def _no_files(*_a):
        raise ProtoError("the receiver sent a file")

    def _watch(self):
        """After the answer: read what the receiver sends while the files go out (keep-alives, a cancel, the end)."""
        import select
        reader = PayloadReader(self._no_files)
        try:
            while not self.stop.is_set():
                if not select.select([self.ch.sock], [], [], 1)[0]:
                    continue
                ftype, v1 = parse_offline(self.ch.recv())
                if ftype == OFF_DISCONNECTION:
                    self.peer_gone.set()
                    return
                if ftype == OFF_PAYLOAD_TRANSFER:
                    data = reader.feed(v1)
                    if data is not None and parse_sharing(data)[0] == SH_CANCEL:
                        raise Closed("the receiver cancelled")
        except Exception as e:          # noqa: BLE001 - handed to the sending thread
            if not self.stop.is_set():
                self.peer_error = e
            self.peer_gone.set()

    def send(self):
        try:
            pin = client_handshake(self.ch, new_endpoint_id(), endpoint_info(self.my_name))
            self.on_code(pin)
            threading.Thread(target=self._keep_alive, daemon=True).start()
            pke = pb((1, os.urandom(72)), (2, os.urandom(6)),
                     (4, self.qr.sign(self.ch.keys.auth) if self.qr else None))
            self.ch.send_sharing(SH_PAIRED_KEY_ENCRYPTION, 4, pke)
            status, ids = self._negotiate()
            if status != ACCEPT:
                self._finish(wait=0)
                return status
            threading.Thread(target=self._watch, daemon=True).start()
            total = sum(f[2] for f in self.files)
            sent = 0
            self.on_progress(0, total)
            for (path, name, size, _mime), pid in zip(self.files, ids):
                with open(path, "rb") as fh:
                    offset = 0
                    while offset < size:
                        if self.peer_gone.is_set() or self.stop.is_set():
                            raise self.peer_error or Closed("the receiver stopped the transfer")
                        body = fh.read(min(CHUNK, size - offset))
                        if not body:
                            raise ProtoError("a file got shorter while it was being sent")
                        self.ch.send_file_chunk(pid, size, offset, body, False, name)
                        offset += len(body)
                        sent += len(body)
                        self.on_progress(sent, total)
                self.ch.send_file_chunk(pid, size, size, b"", True, name)
            self._finish(wait=15)
            return ACCEPT
        finally:
            self.stop.set()

    def _finish(self, wait):
        """End politely: give the receiver a moment to close first, then say goodbye, and let our last frames reach
        it before the socket goes (closing with unread data would reset the connection)."""
        if wait:
            self.peer_gone.wait(wait)
        self.stop.set()
        try:
            self.ch.send_disconnection()
            self.ch.sock.shutdown(socket.SHUT_WR)
            self.ch.sock.settimeout(3)
            while self.ch.sock.recv(65536):
                pass
        except OSError:
            pass
        except Closed:
            pass
        self.ch.close()
