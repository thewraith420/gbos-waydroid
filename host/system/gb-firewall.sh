#!/bin/bash
# gb-firewall.sh: keep GBOS's phone-link ports closed on networks you haven't marked trusted.
#
# The phone link listens on the laptop's LAN address (re-arm 8091, notifications 8093, app list 8094, video
# 8098/8099, input 8100, audio 8101, discovery UDP 8096). On a café or hotel network, anyone there could reach them.
# This keeps them open only while the laptop is on a trusted network (home, work, the phone's own hotspot), by NetworkManager
# connection name, one per line in TRUSTED. Elsewhere the phone features pause, and nothing from that network reaches
# those ports. Loopback and the container's own bridges are never filtered.
#
#   gb-firewall.sh apply    set the rules for the networks connected now
#   gb-firewall.sh watch    apply, then re-apply on every NetworkManager change (the service runs this)
#   gb-firewall.sh off      remove the rules (ports open everywhere, as without this component)
#   gb-firewall.sh status   what it would do now, and why
#
# First run without TRUSTED: the networks connected at that moment are written to it as trusted.
set -u

TRUSTED=${GB_FIREWALL_TRUSTED:-/etc/gbos/trusted-networks}
CHAIN=GBOS-GUARD
TCP_PORTS=8091,8093,8094,8098,8099,8100,8101
UDP_PORTS=8096
IPT="iptables -w"

log() { echo "[gb-firewall] $*"; }

# Active connection names, without loopback and bridges (the container's own links: waydroid0, lxcbr0).
active_networks() {
    nmcli -t -f NAME,TYPE con show --active 2>/dev/null | while IFS=: read -r name type; do
        case "$type" in loopback|bridge) continue ;; esac
        [ -n "$name" ] && printf '%s\n' "$name"
    done
}

is_trusted() {
    local n
    [ -f "$TRUSTED" ] || return 1
    while IFS= read -r n; do
        if grep -Fxq -- "$n" <(grep -v '^[[:space:]]*#' "$TRUSTED" | sed 's/[[:space:]]*$//'); then
            return 0
        fi
    done < <(active_networks)
    return 1
}

seed_trusted() {
    [ -f "$TRUSTED" ] && return
    mkdir -p "$(dirname "$TRUSTED")"
    {
        echo "# GBOS phone-link ports are open only on these NetworkManager connections (one name per line)."
        echo "# List names with: nmcli -t -f NAME con show"
        active_networks
    } > "$TRUSTED"
    chmod 644 "$TRUSTED"
    log "first run: trusted the networks connected now: $(active_networks | paste -sd, -)"
}

ensure_chain() {
    $IPT -N "$CHAIN" 2>/dev/null || true
    $IPT -C INPUT -j "$CHAIN" 2>/dev/null || $IPT -I INPUT 1 -j "$CHAIN"
}

apply() {
    seed_trusted
    ensure_chain
    $IPT -F "$CHAIN"
    $IPT -A "$CHAIN" -i lo -j RETURN
    $IPT -A "$CHAIN" -i waydroid0 -j RETURN
    $IPT -A "$CHAIN" -i lxcbr0 -j RETURN
    if is_trusted; then
        log "trusted network ($(active_networks | paste -sd, -)): phone-link ports open"
        return
    fi
    $IPT -A "$CHAIN" -p tcp -m multiport --dports "$TCP_PORTS" -j DROP
    $IPT -A "$CHAIN" -p udp -m multiport --dports "$UDP_PORTS" -j DROP
    log "untrusted network ($(active_networks | paste -sd, - | sed 's/^$/none/')): phone-link ports closed"
}

off() {
    $IPT -D INPUT -j "$CHAIN" 2>/dev/null || true
    $IPT -F "$CHAIN" 2>/dev/null || true
    $IPT -X "$CHAIN" 2>/dev/null || true
    log "rules removed"
}

case "${1:-}" in
    apply) apply ;;
    off) off ;;
    status)
        echo "connected: $(active_networks | paste -sd, - | sed 's/^$/none/')"
        echo "trusted list ($TRUSTED): $( [ -f "$TRUSTED" ] && grep -v '^[[:space:]]*#' "$TRUSTED" | paste -sd, - || echo 'not created yet')"
        if is_trusted; then echo "-> ports open"; else echo "-> ports closed"; fi
        $IPT -S "$CHAIN" 2>/dev/null | sed 's/^/   /'
        ;;
    watch)
        apply
        # Every connection change prints a line; re-apply after a short quiet spell (a switch prints several).
        nmcli monitor 2>/dev/null | while IFS= read -r _; do
            while IFS= read -r -t 2 _; do :; done
            apply
        done
        ;;
    *) echo "usage: $0 apply|watch|off|status" >&2; exit 2 ;;
esac
