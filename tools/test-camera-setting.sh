#!/bin/bash
# Host-side test of install-host.sh's camera_setting: which PCs get WirePlumber's libcamera part switched off, and that it
# goes away again. Works in a temporary folder with a made-up /sys, home folder and systemctl; touches nothing real.
# Exit status 0 = all cases pass.
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
T=$(mktemp -d) || exit 1
trap 'rm -rf "$T"' EXIT
export HOME="$T/home" GB_TEST_ROOT="$T/root" PATH="$T/bin:$PATH"
unset XDG_CONFIG_HOME XDG_DATA_HOME XDG_CACHE_HOME GB_STATE
CONF="$T/stage/wireplumber/wireplumber.conf.d/60-gbos-no-libcamera.conf"
OUT="" passed=0 failed=0

pc() {      # pc DRIVER...   a new PC with these cameras ("virtual" = no hardware behind it)
    rm -rf "$T/root" "$T/home" "$T/stage"; mkdir -p "$T/bin" "$HOME" "$T/root/sys/class/video4linux" "$T/root/usr/share/wireplumber"
    printf '#!/bin/sh\necho "systemctl $*" >> "%s/systemctl.log"\n' "$T" > "$T/bin/systemctl"; : > "$T/systemctl.log"
    printf '#!/bin/sh\necho 1000\n' > "$T/bin/id"; chmod +x "$T/bin/"*       # GitHub runs this as root; the user part refuses root
    echo '    provides = monitor.libcamera' > "$T/root/usr/share/wireplumber/wireplumber.conf"
    cameras "$@"
}
cameras() {
    local d i=0; rm -rf "$T/root/sys/class/video4linux"; mkdir -p "$T/root/sys/class/video4linux"
    for d in "$@"; do
        mkdir -p "$T/root/sys/class/video4linux/video$i"
        if [ "$d" != virtual ]; then
            mkdir -p "$T/root/sys/drivers/$d" "$T/root/sys/class/video4linux/video$i/device"
            ln -s "$T/root/sys/drivers/$d" "$T/root/sys/class/video4linux/video$i/device/driver"
        fi
        i=$((i + 1))
    done
}
run() { OUT=$("$ROOT/host/install-host.sh" "$@" --stage "$T/stage" 2>&1) || OUT="FAILED: $OUT"; }
check() {   # check NAME yes|no RESTARTS   is the setting there, and how often was the audio service restarted by the last run
    local have=no n; [ -f "$CONF" ] && have=yes
    n=$(grep -c "try-restart wireplumber" <<< "$OUT")
    if [ "$have" = "$2" ] && [ "$n" = "$3" ] && [[ "$OUT" != FAILED* ]]; then echo "ok    $1"; passed=$((passed + 1))
    else echo "FAIL  $1   (setting there: $have, wanted $2; restarts: $n, wanted $3)"; failed=$((failed + 1)); [[ "$OUT" = FAILED* ]] && tail -3 <<< "$OUT"; fi
}

pc uvcvideo uvcvideo;           run phonehub;             check "USB webcam: switched off, audio service restarted" yes 1
                                run phonehub;             check "second run: nothing changes, sound is left alone" yes 0
cameras uvcvideo intel-ipu6-isys; run phonehub;           check "a camera that needs libcamera turns up: back on" no 1
pc intel-ipu6-isys;             run phonehub;             check "only a camera that needs libcamera: left on" no 0
pc uvcvideo intel-ipu6-isys;    run phonehub;             check "a USB webcam next to one that needs libcamera: left on" no 0
pc virtual uvcvideo;            run phonehub;             check "virtual camera and USB webcam: switched off" yes 1
pc virtual;                     run phonehub;             check "only a virtual camera: left on" no 0
pc;                             run phonehub;             check "no camera: left on" no 0
pc uvcvideo; echo "x" > "$T/root/usr/share/wireplumber/wireplumber.conf"
                                run phonehub;             check "WirePlumber without this setting (0.4): nothing written" no 0
pc uvcvideo; rm -r "$T/root/usr/share/wireplumber"
                                run phonehub;             check "no WirePlumber: nothing written" no 0
pc uvcvideo; mkdir -p "${CONF%/*}"; echo 'wireplumber.profiles = { main = { monitor.libcamera = required } }' > "${CONF%/*}/50-mine.conf"
                                run phonehub;             check "the user's own setting wins" no 0
pc uvcvideo;                    run phonehub --no-start;  check "--no-start: written, audio service not restarted" yes 0
pc uvcvideo;                    run integration;          check "GNOME Integration (no GBOS): nothing written" no 0
pc uvcvideo; run phonehub;      run integration;          check "from full GBOS to GNOME Integration: back on" no 1
pc uvcvideo; run phonehub;      run phonehub --remove;    check "uninstall: back on" no 1
[ ! -e "$T/stage/wireplumber" ] && echo "ok    uninstall leaves no empty folders" && passed=$((passed + 1)) || { echo "FAIL  uninstall left $T/stage/wireplumber"; failed=$((failed + 1)); }
                                run phonehub --remove;    check "uninstall a second time: nothing to do" no 0
pc uvcvideo; run phonehub; echo "# mine" > "${CONF%/*}/50-mine.conf"
                                run phonehub --remove;    check "uninstall next to the user's own file" no 1
[ "$(cat "${CONF%/*}/50-mine.conf" 2>/dev/null)" = "# mine" ] && echo "ok    the user's own file is still there" && passed=$((passed + 1)) || { echo "FAIL  the user's own file is gone"; failed=$((failed + 1)); }

# the uninstaller's own call: no --stage, the real folder layout under the (made-up) home folder
pc uvcvideo; CONF="$HOME/.config/wireplumber/wireplumber.conf.d/60-gbos-no-libcamera.conf"; mkdir -p "${CONF%/*}"; echo old > "$CONF"
OUT=$("$ROOT/host/install-host.sh" phonehub --remove 2>&1; cat "$T/systemctl.log");  check "uninstall in the home folder" no 1

echo "$passed ok, $failed FAILED"
[ "$failed" = 0 ]
