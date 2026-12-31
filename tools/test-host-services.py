#!/usr/bin/env python3
"""Host-side tests of the Phone Hub services' failure handling, with stand-ins for adb, Waydroid and lxc.
Needs no root, no GBOS and no phone. Exit status 0 = all cases pass."""
import importlib.util
import json
import os
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time

sys.dont_write_bytecode = True
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PH = os.path.join(ROOT, "host", "phonehub")
TMP = tempfile.TemporaryDirectory(prefix="gbos-test-")
for var in ("XDG_RUNTIME_DIR", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_STATE_HOME", "GB_RUN", "GB_STATE"):
    os.environ[var] = os.path.join(TMP.name, var)
    os.makedirs(os.environ[var], mode=0o700)
sys.path[:0] = [os.path.join(PH, "lib"), PH]
failed = 0


def check(name, ok, got=""):
    global failed
    failed += not ok
    print("%s  %s%s" % ("ok  " if ok else "FAIL", name, "" if ok else "   got %r" % (got,)))


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def script(name, text):
    path = os.path.join(TMP.name, name)
    with open(path, "w") as f:
        f.write(text)
    os.chmod(path, 0o755)
    return path


# ---- audio relay: a failed adb is "can't tell", not "no window"
audio = load("audio_relay", os.path.join(PH, "injector", "audio_relay.py"))
env = audio.gbos_env
env.container_running, env.container_frozen = lambda: True, lambda: False
for out, want in (("0\n", 0), ("2\n", 2), ("", None), ("error: closed\n", None)):
    audio.adb = lambda *a, out=out, **k: out
    got = audio.count_windows()
    check("windows when adb says %r -> %s" % (out, want), got == want, got)
env.container_frozen = lambda: True
audio.adb = lambda *a, **k: 1 / 0
check("asleep: 0 windows, adb not asked", audio.count_windows() == 0)

# ---- audio relay: a phone waiting for a window hears about it at once
a, b = socket.socketpair()
res = []
t = threading.Thread(target=lambda: res.append((audio.wait_for_window(a), time.monotonic())), daemon=True)
t.start()
time.sleep(0.3)
t0 = time.monotonic()
audio.set_windows(1, "test")
t.join(3)
check("a waiting phone link is answered within 100 ms", bool(res) and res[0][0] == "OK" and res[0][1] - t0 < 0.1, res)
check("and got its sign of life meanwhile", b.recv(8) == b"w.")
audio.set_windows(0, "test")

os.makedirs(audio.OFFSTAGE_DIR, exist_ok=True)
threading.Thread(target=audio.watch_offstage, daemon=True).start()
time.sleep(0.4)
viewer = subprocess.Popen(["sleep", "60"])
with open(os.path.join(audio.OFFSTAGE_DIR, "x.pid"), "w") as f:
    f.flush()
    time.sleep(0.6)                         # the file is there before its content is
    f.write(str(viewer.pid))
time.sleep(0.6)
check("a phone window is noticed", audio.desired_mode() == "OA", audio.desired_mode())
time.sleep(5)
check("and stays noticed", audio.desired_mode() == "OA", audio.desired_mode())
viewer.kill()
viewer.wait()
time.sleep(0.6)
check("a phone window that died is noticed", audio.desired_mode() is None, audio.desired_mode())

# ---- audio relay: the slower sign of life only for a phone that agreed to it
audio.LIFE_S, audio.LIFE_SLOW_S = 0.1, 5
for agrees in (True, False):
    a, b = socket.socketpair()
    threading.Thread(target=audio.wait_for_window, args=(a,), daemon=True).start()
    time.sleep(0.05)
    if agrees:
        b.sendall(audio.SLOW_OK)
    time.sleep(0.8)
    dots = b.recv(64).count(b".")
    check("phone %s: %s signs of life" % (("agreed", "few") if agrees else ("did not agree", "all the")),
          dots <= 2 if agrees else dots >= 6, dots)
    b.close()

# ---- one connection to the phone for all the small questions
tls = audio.gbos_files_tls
ends, asked = [], []


def fake_connect(ip, token, timeout=2.0):
    ours, phone = socket.socketpair()
    ours.settimeout(timeout)
    ends.append(phone)

    def answer():
        for raw in phone.makefile("rb"):
            cmd = raw.decode().split(" ", 1)[1].strip()
            asked.append(cmd)
            if cmd.startswith("K "):
                continue
            if cmd != "unknown":
                phone.sendall(("re:" + cmd + "\n").encode())
    threading.Thread(target=answer, daemon=True).start()
    return ours


tls.control_connect = fake_connect
tls.drain = lambda s: True              # the real one looks for TLS records; the next case covers a dead connection
line = tls.ControlLine()
got = [line.ask("ip", "t", ["battery"]), line.ask("ip", "t", ["dnd status", "fg"]),
       line.ask("ip", "t", ["K 0", "K 1", "ping"], answers=1)]
check("answers in order", got == [["re:battery"], ["re:dnd status", "re:fg"], ["re:ping"]], got)
check("all over one connection", len(ends) == 1, len(ends))
ends[0].shutdown(socket.SHUT_RDWR)
got = line.ask("ip", "t", ["battery"])
check("asked again on a new connection when the phone dropped it", got == ["re:battery"] and len(ends) == 2, (got, len(ends)))
got = line.ask("ip", "t", ["fg", "unknown"], timeout=0.3)
check("a command the phone does not know: the others are answered", got == ["re:fg"], got)
got = line.ask("ip", "t", ["battery"])
check("and no late answer gets mixed up", got == ["re:battery"] and len(ends) == 3, (got, len(ends)))
line.ask("ip2", "t", ["battery"])
check("another address: another connection", len(ends) == 4, len(ends))

# ---- link daemon: what GBOS may ask for
daemon = load("link_daemon", os.path.join(PH, "gb-link-daemon.py"))
daemon.get_status = lambda: {"cds": "test"}
called = []
daemon._set_sleep_mode = lambda on: called.append(on)
daemon._waydroid_running = lambda **k: False


def ask(line, verbs):
    c, s = socket.socketpair()
    c.sendall(line.encode())
    daemon.handle_client(s, ("test", 0), verbs)
    return json.loads(c.recv(4096))


check("GBOS side: STATUS", ask("STATUS\n", daemon.BRIDGE_VERBS) == {"cds": "test"})
for line in ("UNLOCK 0000\n", "SHUTDOWN_GBOS\n", "SLEEP_GBOS\n", "STANDALONE OPEN_APP a.b\n", "RECONNECTX\n", "\n"):
    got = ask(line, daemon.BRIDGE_VERBS)
    check("GBOS side: %r refused" % line.strip(), got == {"error": "not_allowed"}, got)
got = ask("SLEEP_GBOS\n", None)
check("this PC: SLEEP_GBOS still works", got.get("status") == "enabled" and called == [True], got)

# ---- link daemon: which Android tasks count as an app window left open
DESK = "  * Task{7b723e #1000002 name=Desk type=standard U=0 visible=%s mode=freeform translucent=true sz=%d}"
MINI = "  * Task{b52b89f #1000003 name=MinimizedDesk_1000002 type=undefined U=0 visible=false mode=freeform sz=0}"
HOME = "  * Task{1a2b3c #1 type=home U=0 visible=true mode=fullscreen translucent=false sz=1}"
APP = "    * Task{4d5e6f #12 type=standard A=10123:com.example.game U=0 visible=true mode=freeform translucent=false sz=1}"
os.makedirs(os.path.join(TMP.name, "abin"), exist_ok=True)
PARKED = [DESK.replace("type=standard", "type=undefined") % ("false", 0), MINI.replace("sz=0", "sz=1"),
          APP.replace("visible=true", "visible=false").replace("sz=1", "sz=2")]      # MEASURED 2026-12-29, own window
for name, dump, want in (("only an empty desk", [HOME, DESK % ("false", 0), MINI], 0),
                         ("a minimized app", [HOME] + PARKED, 1),
                         ("a desk with an app", [HOME, DESK % ("true", 1), APP], 1),
                         ("an app without a desk", [HOME, APP], 1), ("nothing", [HOME], 0)):
    script("abin/dumpsys", "#!/bin/sh\ncat <<'X'\n" + "\n".join(dump) + "\nX\n")
    got = subprocess.run(["sh", "-c", daemon._COUNT_APP_TASKS], capture_output=True, text=True, env=dict(
        os.environ, PATH=os.path.join(TMP.name, "abin") + ":" + os.environ["PATH"])).stdout.strip()
    check("app windows left: %s -> %d" % (name, want), got == str(want), got)

# ---- link daemon: a slow freeze is not a failed one
real_run = subprocess.run


def slow(*a, **k):
    raise subprocess.TimeoutExpired("gdbus", 10)


polls = []
daemon.subprocess.run = slow
daemon.gbos_env.container_frozen = lambda: (polls.append(1), len(polls) >= 3)[1]
check("a freeze that finishes late counts", daemon._freeze_container() is True)
daemon.subprocess.run = real_run

# ---- the Wi-Fi radio service keeps running when adding the radios fails
stub = script("wifi.sh", open(os.path.join(ROOT, "host/system/wifi-hwsim.sh")).read().split('case "${1:-status}" in')[0] + '''
tries=0
id() { echo 0; }
cpid() { echo $$; }
publish_ssid() { :; }
cphys() { [ -e "$TRIES.ok" ] && printf 'phy1\\nphy2\\n'; }
up() { echo x >> "$TRIES"; [ "$(wc -l < "$TRIES")" -ge 3 ] && { touch "$TRIES.ok"; echo done; return 0; }; echo "radios missing"; exit 1; }
sleep() { [ "$n" -lt 8 ] || exit 7; }
watch
''')
r = real_run(["bash", stub], capture_output=True, text=True, timeout=20, env=dict(os.environ, TRIES=TMP.name + "/tries"))
lines = r.stdout.splitlines()
check("radio service: survives failures, tries again, then stops trying",
      r.returncode == 7 and len(open(TMP.name + "/tries").readlines()) == 3, (r.returncode, r.stdout, r.stderr))
check("radio service: says why once, then that it worked",
      len(lines) == 2 and lines[0].endswith("radios missing") and lines[1].endswith("added"), lines)

# ---- autostop: acts once the container it has seen is gone, and only then
bindir = os.path.join(TMP.name, "bin")
os.makedirs(bindir)
script("bin/waydroid", '#!/bin/sh\n[ "$1" = status ] && echo "Session:	RUNNING"\n[ "$1" = session ] && echo stop >> "$STOPS"\nexit 0\n')
script("bin/pgrep", '#!/bin/sh\necho look >> "$LOOKS"\nkill -0 "$(cat "$PIDF" 2>/dev/null)" 2>/dev/null && cat "$PIDF"\n')
fake = os.path.join(TMP.name, "lxc-start")
os.symlink("/bin/sleep", fake)
box = subprocess.Popen([fake, "60"])
E = dict(os.environ, PATH=bindir + ":" + os.environ["PATH"], STOPS=TMP.name + "/stops", LOOKS=TMP.name + "/looks",
         PIDF=TMP.name + "/pid")
open(E["PIDF"], "w").write("%d\n" % box.pid)
auto = subprocess.Popen(["bash", os.path.join(PH, "gb-autostop.sh")], env=E, stdout=subprocess.DEVNULL)
time.sleep(5)
looks = len(open(E["LOOKS"]).readlines())
check("autostop: looks the container up once while it runs", looks == 1, looks)
check("autostop: leaves a running container alone", not os.path.exists(E["STOPS"]))
box.kill()
box.wait()
time.sleep(7)
check("autostop: stops the session after the container is gone", os.path.exists(E["STOPS"]))
auto.kill()
auto.wait()

# ---- phone link: the phone proves itself with the pairing's secret; its helper may be gone
bridge = load("phone_bridge", os.path.join(PH, "gb-phone-bridge.py"))
tls = bridge.gbos_files_tls
token = env.agent_token(create=True)
env.verify_phone_helper = lambda ip, timeout=2.0: False         # nothing answers where the helper does
tls.ensure_link()
said, links = [], []
bridge.log = said.append
box = object.__new__(bridge.Bridge)
box.lock, box.send_lock, box.beat_now = threading.Lock(), threading.Lock(), threading.Event()
box.conn, box.beat_s, box.media = None, 5, type("Media", (), {"clear": lambda self: None})()
box.set_link, box._tell_phone = links.append, lambda: None


def phone_says(secret, addr="192.168.77.5"):
    """What the PC's phone link answers a phone that sends this secret ('' = hung up)."""
    with socket.create_server(("127.0.0.1", 0)) as srv:
        c = socket.create_connection(srv.getsockname())
        server_end = srv.accept()[0]
    t = threading.Thread(target=box.serve, args=(server_end, (addr, 0)), daemon=True)
    t.start()
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname, ctx.verify_mode = False, ssl.CERT_NONE
    c.settimeout(10)
    answer = b""
    try:
        with ctx.wrap_socket(c) as s:
            s.sendall(f"GBLINK1 {secret}\nGBPHONE1 {bridge.TOKEN}\n".encode())
            answer = s.recv(16)
            time.sleep(0.3)
    except OSError:
        pass
    t.join(10)
    return answer


got = phone_says(tls.link_secret(token))
check("phone link: our phone gets in without its helper", got == b"OK\n" and links == [True, False], (got, links, said))
check("phone link: and the PC notes where it is now",
      env._read_trimmed(os.path.join(env.STATE, "phone-ip")) == "192.168.77.5")
check("phone link: and the log says the helper is missing", any("helper does not answer" in x for x in said), said)
del links[:]
got = phone_says("0" * 64, "192.168.77.6")
check("phone link: a wrong secret does not", got == b"" and links == [], (got, links))
check("phone link: nor is its address noted",
      env._read_trimmed(os.path.join(env.STATE, "phone-ip")) == "192.168.77.5")

# ---- what the menu is told about the phone helper
rearm = load("phone_rearm", os.path.join(PH, "injector", "phone_rearm.py"))
rearm.log = lambda m: None
rearm.check_alive_agent = lambda *a: None
args = type("Args", (), {"phone": "192.168.77.5", "token": "t", "agent_port": 8110, "scan_range": None,
                         "listen_port": 8091, "wait_tries": 1, "disable_after": True})()
answers, asked = [""], []


def cast_status(ip):
    asked.append(ip)
    return answers[0]


def helper_now(forget=True):
    if forget:
        daemon._cast_cache["t"] = 0.0
    on = daemon._phone_cast_enabled("192.168.77.5")
    return on, "running" if daemon._cast_cache["up"] else daemon._helper_missing()


daemon._phone_cast_status = cast_status
real_refused, daemon._helper_refused = daemon._helper_refused, lambda ip: True
box.state_lock = threading.Lock()
bridge.Bridge.set_link(box, False)
check("helper: phone away -> unknown", helper_now() == (False, "unknown"), helper_now())
bridge.Bridge.set_link(box, True)
check("helper: phone linked, its helper's port closed -> stopped", helper_now() == (False, "stopped"), helper_now())
daemon._helper_refused = lambda ip: False
check("helper: phone linked but slow to answer -> unknown", helper_now() == (False, "unknown"), helper_now())
real_adb, real_find, real_agent = rearm.adb, rearm.find_adbd, rearm.start_agent
rearm.find_adbd = lambda *a: ("phone:1", False)
for usb, want in (("0\n", "ERR usb-debugging-off"), ("1\n", "ERR agent-failed"), ("", "ERR agent-failed")):
    ran = []

    def phone_adb(*a, usb=usb, **k):
        ran.append(a[2:] if a[0] == "-s" else a)
        return subprocess.CompletedProcess(a, 0, usb if a[-1] == "adb_enabled" else "", "")
    rearm.adb, rearm.start_agent = phone_adb, lambda *a: ran.append("start") or (None, None)
    got = rearm.handle(args, "REARM\n")
    off = ("shell", "settings", "put", "global", "adb_wifi_enabled", "0") in ran
    check("re-arm with USB debugging %r -> %s" % (usb.strip(), want),
          got == want and ("start" in ran, off) == (usb != "0\n", usb == "0\n"), (got, ran))
rearm.adb, rearm.find_adbd, rearm.start_agent = real_adb, real_find, real_agent
during = []
for reply, after in (("ERR no-adbd", "unknown"), ("OK 8111", "running")):
    def start(a, ip):
        during.append(helper_now()[1])
        answers[0] = "cast enabled=true video=off" if reply.startswith("OK") else ""
        return reply
    rearm.start_helper = start
    got = rearm.handle(args, "REARM\n")
    now = helper_now(forget=False)          # what was known before the start must not be kept
    check("helper: %s -> starting, then %s" % (reply, after), got == reply and during[-1] == "starting" and now[1] == after,
          (got, during, now))
n = len(asked)
helper_now(forget=False)
check("helper: then not asked again at once", len(asked) == n, len(asked) - n)
rearm.start_helper = lambda a, ip: 1 / 0
try:
    rearm.handle(args, "REARM\n")
except ZeroDivisionError:
    pass
check("helper: a start that broke off is not 'starting'", daemon._helper_noted()[0] == "failed", daemon._helper_noted())
rearm.note_helper("starting")
os.utime(env.run_path(env.HELPER_STATE), (time.time() - 1000,) * 2)
answers[0] = ""
check("helper: nor one from long ago", helper_now()[1] == "unknown", helper_now())
with socket.create_server(("127.0.0.1", 0)) as srv:
    tls.PHONE_TLS_PORT = srv.getsockname()[1]
    check("helper: something listens -> not refused", real_refused("127.0.0.1") is False)
check("helper: nothing listens -> refused", real_refused("127.0.0.1") is True)

print("%s" % ("all passed" if not failed else "%d FAILED" % failed))
sys.exit(1 if failed else 0)
