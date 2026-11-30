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

    /** Broadcast/sweep probe; returns {ip, port} or null. Blocks for at most ~2.5 s. */
    static String[] find(Context ctx) {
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
        String[] hp = find(ctx);
        if (hp == null || hp[0].equals(failedHost)) return null;
        int port;
        try {
            port = Integer.parseInt(hp[1]);
        } catch (NumberFormatException e) {
            port = CaptureService.port(ctx);
        }
        save(ctx, hp[0], port);
        android.util.Log.i("GBOSCast", "laptop moved: " + failedHost + " -> " + hp[0] + " (discovery)");
        return hp[0];
    }

    /** Save a found laptop as the app's target (the same preference the Find button writes). */
    static void save(Context ctx, String host, int port) {
        ctx.getSharedPreferences("gbos", Context.MODE_PRIVATE).edit()
                .putString("host", host).putInt("port", port).apply();
    }
}
