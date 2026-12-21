# Shared runtime configuration for the GBOS Phone Hub host scripts. Source it:  . "$W/lib/gbos-env.sh"
# Everything here can be overridden from the environment or ~/.config/gbos/gbos.env (KEY=VALUE lines).
#
#   GB_RUN        private runtime dir for locks, pid files, logs, the phone-agent token (default $XDG_RUNTIME_DIR/gbos)
#   GB_STATE      persistent cache (default ~/.cache/gbos): last phone address, downloaded frida-server
#   GB_CONTAINER  adb address of the Waydroid container (default: asked from `waydroid status`)
#   GB_LAN_IFACE  host network interface the phone is reached through (default: the default-route interface)
#   GB_BRIDGE_IP  Waydroid's host-side bridge address (default 192.168.240.1)
#
# Nothing in /tmp is used for state: it is world-writable, and one of the files held the phone-agent token.

[ -f "${GB_CONFIG:-$HOME/.config/gbos/gbos.env}" ] && {
    set -a; . "${GB_CONFIG:-$HOME/.config/gbos/gbos.env}"; set +a; }

if [ -z "${GB_RUN:-}" ]; then
    if [ -n "${XDG_RUNTIME_DIR:-}" ]; then GB_RUN="$XDG_RUNTIME_DIR/gbos"; else GB_RUN="/tmp/gbos-$(id -u)"; fi
fi
mkdir -p -m 700 "$GB_RUN" 2>/dev/null
# A directory that someone else created (possible when we fall back to /tmp) is not ours to trust.
if [ "$(stat -c %u "$GB_RUN" 2>/dev/null)" != "$(id -u)" ]; then
    echo "gbos: $GB_RUN is not owned by you; refusing to use it" >&2
    return 1 2>/dev/null || exit 1
fi
GB_STATE="${GB_STATE:-${XDG_CACHE_HOME:-$HOME/.cache}/gbos}"
GB_BRIDGE_IP="${GB_BRIDGE_IP:-192.168.240.1}"
export GB_RUN GB_STATE GB_BRIDGE_IP

# adb address of the container. Read from the DHCP lease Waydroid's dnsmasq hands the container (world-readable, newest
# expiry wins), NOT from `waydroid status`: every `waydroid status` costs Waydroid's root container service file
# descriptors it never gives back, and the keeper's wait loop asked every 5 s while Android was not fully up. MEASURED
# 2026-12-07: about 500 leaked calls in an hour of setup and sign-in exhausted its 1024 fds, and a GBOS reboot then
# failed with "Too many open files". `waydroid status` remains only for a machine without the lease file, at most
# once per 2 minutes (cached in $GB_RUN). 192.168.240.112 (the address Waydroid's documentation uses) is the last resort.
gb_container() {
    local ip="" lease cache
    if [ -n "${GB_CONTAINER:-}" ]; then echo "$GB_CONTAINER"; return; fi
    for lease in /var/lib/misc/dnsmasq.waydroid0.leases /var/lib/dnsmasq/dnsmasq.waydroid0.leases; do
        [ -r "$lease" ] || continue
        ip=$(sort -rn "$lease" 2>/dev/null | awk '$3 ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$/ {print $3; exit}')
        [ -n "$ip" ] && break
    done
    if [ -z "$ip" ] && pgrep -f "[l]xc-start -P /var/lib/waydroid/lxc" >/dev/null; then
        cache="$GB_RUN/container-ip"
        if [ -n "$(find "$cache" -mmin -2 2>/dev/null)" ]; then
            ip=$(cat "$cache")
        else
            ip=$(waydroid status 2>/dev/null | awk '/^IP address/ {print $NF; exit}')
            echo "$ip" > "$cache" 2>/dev/null
        fi
    fi
    case "$ip" in
        [0-9]*.[0-9]*.[0-9]*.[0-9]*) echo "$ip:5555" ;;
        *) echo "192.168.240.112:5555" ;;
    esac
}

# Interface the default route leaves through, e.g. wlp3s0 / enp5s0.
# True if $1 is our phone: it presents the pinned TLS certificate and accepts the token. Used to search neighbours.
gb_is_phone() {
    python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import gbos_env; sys.exit(0 if gbos_env.verify_phone_helper(sys.argv[2], 0.7) else 1)' \
        "$(dirname "${BASH_SOURCE[0]}")" "$1" 2>/dev/null
}

gb_lan_iface() {
    if [ -n "${GB_LAN_IFACE:-}" ]; then echo "$GB_LAN_IFACE"; return; fi
    ip -4 route get 8.8.8.8 2>/dev/null | awk '{for (i = 1; i < NF; i++) if ($i == "dev") {print $(i + 1); exit}}'
}

# This host's LAN address (the one the phone can reach).
gb_lan_ip() {
    ip -4 route get 8.8.8.8 2>/dev/null | awk '{for (i = 1; i < NF; i++) if ($i == "src") {print $(i + 1); exit}}'
}

# True when GBOS's container is frozen via cgroup v2 freeze.
gb_container_frozen() {
    [ "$(cat /sys/fs/cgroup/lxc.payload.waydroid/cgroup.freeze 2>/dev/null)" = "1" ]
}

# True when GBOS is frozen or entering sleep; clears gb-sleep.lock immediately after external thaw or if older than 15 s.
gb_sleep_active() {
    gb_container_frozen && return 0
    local lock="$GB_RUN/gb-sleep.lock"
    [ -e "$lock" ] || return 1
    local state mtime now
    state=$(head -n1 "$lock" 2>/dev/null || true)
    if [ "$state" = "frozen" ]; then
        rm -f "$lock"
        return 1
    fi
    mtime=$(stat -c %Y "$lock" 2>/dev/null) || return 1
    now=$(date +%s)
    if [ $((now - mtime)) -gt 15 ]; then
        rm -f "$lock"
        return 1
    fi
    return 0
}
