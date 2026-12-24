package com.gbos.cast;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/**
 * Finds the laptop on the current network: `discover_host.py` answers a "GBOSCAST?" probe on UDP 8096, and the reply's
 * source address is the laptop. Used by the app's Find button and by the notification link (PhoneBridge) when the saved
 * address stops answering, e.g. after moving from home to work Wi-Fi.
 */
final class Discovery {
    static final int DISCOVER_PORT = 8096;

    private Discovery() {
    }

    static final int HELPER_PORT = 8110;

    /**
     * Ask the phone helper (gb-touch.jar, over this phone's own loopback) where the laptop is. Its answer is an address
     * it can vouch for: one the laptop reached it from with the shared token, or a discovery reply signed with that
     * token. Null if the helper is not running or does not know. Blocks for at most ~5.5 s.
     */
    static String fromHelper() {
        return fromHelper("laptop\n");
    }

    /**
     * False when no network but mobile data (or a VPN over it) is up, so no PC can be reached. Hotspot and USB
     * tethering count as a network here.
     */
    static boolean onLan() {
        try {
            for (java.net.NetworkInterface nif : java.util.Collections.list(
                    java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()
                        || nif.getName().matches("(v4-)?(rmnet|ccmni|tun|ipsec|dummy|clat).*")) continue;
                for (InetAddress a : java.util.Collections.list(nif.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address) return true;
            }
            return false;
        } catch (Exception e) {
            return true;                // can't tell
        }
    }

    private static String fromHelper(String ask) {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), HELPER_PORT), 500);
            s.setSoTimeout(5000);      // it searches the network before answering
            s.getOutputStream().write(ask.getBytes(StandardCharsets.US_ASCII));
            String line = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();
            if (line == null) return null;
            String[] f = line.trim().split("\\s+");
            if (f.length != 2 || !f[0].equals("laptop") || f[1].equals("none")) return null;
            // A literal IPv4/IPv6 address only, never a name to resolve.
            if (!f[1].matches("[0-9a-fA-F:.]{2,45}")) return null;
            return f[1];
        } catch (IOException e) {
            return null;
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    /**
     * All paired PCs the phone helper has heard from recently ("laptops" over loopback), falling back to a single
     * trusted address when the helper only answers "laptop".
     */
    static java.util.List<String> allFromHelper() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), HELPER_PORT), 500);
            s.setSoTimeout(3000);
            s.getOutputStream().write("laptops\n".getBytes(StandardCharsets.US_ASCII));
            String line = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();
            if (line != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length >= 2 && f[0].equals("laptops") && !f[1].equals("none")) {
                    for (int i = 1; i < f.length; i++) {
                        if (f[i].matches("[0-9a-fA-F:.]{2,45}")) out.add(f[i]);
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (out.isEmpty()) {
            String one = fromHelper();
            if (one != null && !one.isEmpty()) out.add(one);
        }
        return new java.util.ArrayList<>(out);
    }

    /**
     * The laptop's address: the helper's vouched-for answer when it is running, else (helper down, e.g. right after a
     * phone reboot) the open network probe. Returns {ip, port} or null.
     */
    static String[] find(Context ctx) {
        // "now": the person pressed Find, so search however long ago the last search was. A helper before v65 does not
        // know that line and answers the second one.
        String ip = fromHelper("laptop now\nlaptop\n");
        if (ip != null) {
            android.util.Log.i("GBOSCast", "discover: helper says the laptop is at " + ip);
            return new String[]{ip, String.valueOf(CaptureService.port(ctx))};
        }
        return probe(ctx);
    }

    /**
     * Broadcast/sweep probe; returns {ip, port} or null. Blocks for at most ~2.5 s. Unauthenticated: anything on the
     * network can answer, so only a person pressing Find uses it, never an automatic move.
     */
    static String[] probe(Context ctx) {
        DatagramSocket s = null;
        android.net.wifi.WifiManager.MulticastLock mlock = null;
        try {
            try {
                android.net.wifi.WifiManager wm =
                        (android.net.wifi.WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    mlock = wm.createMulticastLock("gbcast_discover");
                    mlock.setReferenceCounted(false);
                    mlock.acquire();
                    android.util.Log.i("GBOSCast", "discover: multicast lock acquired");
                }
            } catch (Throwable t) {
                android.util.Log.w("GBOSCast", "discover: multicast lock: " + t);
            }

            s = new DatagramSocket();
            s.setBroadcast(true);
            s.setSoTimeout(500);

            ConnectivityManager cm =
                    (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network wifiNet = null;
            try {
                for (Network n : cm.getAllNetworks()) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        wifiNet = n;
                        n.bindSocket(s);
                        android.util.Log.i("GBOSCast", "discover: probe bound to wifi net " + n);
                        break;
                    }
                }
            } catch (Exception e) {
                android.util.Log.i("GBOSCast", "discover: bindSocket failed: " + e);
            }

            byte[] probe = "GBOSCAST?\n".getBytes(StandardCharsets.UTF_8);
            java.util.List<InetAddress> targets = new java.util.ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));

            // Compute directed subnet broadcast and default gateway from LinkProperties.
            if (cm != null && wifiNet != null) {
                try {
                    android.net.LinkProperties lp = cm.getLinkProperties(wifiNet);
                    if (lp != null) {
                        for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof java.net.Inet4Address) {
                                byte[] ip = a.getAddress();
                                int prefix = la.getPrefixLength();
                                if (prefix >= 8 && prefix <= 30) {
                                    int mask = (int) (0xffffffffL << (32 - prefix));
                                    byte[] bcast = new byte[4];
                                    for (int i = 0; i < 4; i++) {
                                        int bmask = (mask >> (24 - 8 * i)) & 0xff;
                                        bcast[i] = (byte) ((ip[i] & bmask) | (~bmask & 0xff));
                                    }
                                    try { targets.add(InetAddress.getByAddress(bcast)); } catch (Exception ignored) { }
                                }
                                // For standard /24 LAN subnets, add a fast unicast sweep so discovery
                                // succeeds even if the Wi-Fi AP drops or isolates broadcast packets.
                                if (prefix == 24) {
                                    for (int h = 1; h < 255; h++) {
                                        if (h == (ip[3] & 0xff)) continue;
                                        try {
                                            targets.add(InetAddress.getByAddress(new byte[]{ip[0], ip[1], ip[2], (byte) h}));
                                        } catch (Exception ignored) { }
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    android.util.Log.i("GBOSCast", "discover: link properties: " + e);
                }
            }

            try {
                for (java.net.NetworkInterface nif : java.util.Collections.list(
                        java.net.NetworkInterface.getNetworkInterfaces())) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    for (java.net.InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        InetAddress b = ia.getBroadcast();
                        if (b != null && !targets.contains(b)) targets.add(b);
                    }
                }
            } catch (Exception ignored) { }

            android.util.Log.i("GBOSCast", "discover: sending probe to " + targets.size() + " targets");
            for (InetAddress t : targets) {
                try {
                    s.send(new DatagramPacket(probe, probe.length, t, DISCOVER_PORT));
                } catch (IOException ignored) { }
            }

            long deadline = System.currentTimeMillis() + 2500;
            byte[] buf = new byte[256];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (java.net.SocketTimeoutException te) {
                    continue;
                }
                String reply = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                android.util.Log.i("GBOSCast", "discover: received reply: " + reply + " from " + p.getAddress());
                if (!reply.toUpperCase().startsWith("GBOSCAST")) continue;
                String[] parts = reply.split("\\s+");
                String port = parts.length > 1 ? parts[1] : String.valueOf(CaptureService.port(ctx));
                return new String[]{p.getAddress().getHostAddress(), port};
            }
        } catch (Exception e) {
            android.util.Log.e("GBOSCast", "discover: exception", e);
        } finally {
            if (s != null) s.close();
            if (mlock != null && mlock.isHeld()) {
                try { mlock.release(); } catch (Exception ignored) { }
            }
        }
        return null;
    }


    private static long lastRelocate;

    /**
     * The saved laptop address did not answer: ask this network where the laptop is now, save it, and return it (null if
     * nothing answered, it is unchanged, or another caller looked less than a minute ago). One shared rate limit for the
     * whole app, so the status line, the Quick Settings tile, the app-list sync and the notification link don't each
     * probe the network. MEASURED 2026-11-30: at work every one of them kept using the home address, while App Cast (its
     * phone helper looks again by itself) streamed fine, so the app showed "Idle" and notifications stopped.
     */
    static String relocate(Context ctx, String failedHost) {
        synchronized (Discovery.class) {
            long now = System.currentTimeMillis();
            if (now - lastRelocate < 60_000) return null;
            lastRelocate = now;
        }
        // Only the helper's vouched-for answer: an automatic move to whatever answered an open probe would send
        // notifications and the app list to any machine on the network that claims to be the laptop.
        String ip = fromHelper();
        if (ip == null || ip.equals(failedHost)) return null;
        save(ctx, ip, CaptureService.port(ctx));
        android.util.Log.i("GBOSCast", "laptop moved: " + failedHost + " -> " + ip + " (helper)");
        return ip;
    }

    /** Save a found laptop as the app's target (the same preference the Find button writes). */
    static void save(Context ctx, String host, int port) {
        ctx.getSharedPreferences("gbos", Context.MODE_PRIVATE).edit()
                .putString("host", host).putInt("port", port).apply();
    }
}
