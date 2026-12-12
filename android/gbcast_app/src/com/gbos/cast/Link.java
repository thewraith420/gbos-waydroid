package com.gbos.cast;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Every connection this app opens to a PC: TLS to a PC presenting one of the certificates it was paired with, then
 * "GBLINK1 <link secret>" so the PC knows it is this phone. The pairings arrive over adb (ProvisionReceiver); a phone
 * can be paired with several PCs, which share the link secret. Not paired, or an unknown certificate: no connection,
 * and nothing is ever sent in clear.
 */
final class Link {
    private Link() {}

    static final String PREFS = "link";

    static boolean paired(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return !pins(p).isEmpty() && !p.getString("secret", "").isEmpty();
    }

    /** The paired PCs' certificate fingerprints ("pins", comma-separated; "pin" is the single one of app 1.15 and older). */
    static java.util.Set<String> pins(SharedPreferences p) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String s : (p.getString("pins", "") + "," + p.getString("pin", "")).split(","))
            if (s.matches("[0-9a-f]{64}")) out.add(s);
        return out;
    }

    /** The fingerprint of the PC at the other end of a link from connect(): which paired PC it is ("" if unknown). */
    static String peerPin(Socket s) {
        try {
            java.security.cert.Certificate cert = ((SSLSocket) s).getSession().getPeerCertificates()[0];
            StringBuilder got = new StringBuilder(64);
            for (byte b : MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()))
                got.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return got.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static Socket connect(Context c, String host, int port, int timeoutMs) throws IOException {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        final java.util.Set<String> pins = pins(p);
        String secret = p.getString("secret", "");
        if (pins.isEmpty() || secret.isEmpty()) throw new IOException("not paired with a PC: run phone setup on the PC");
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            raw.setTcpNoDelay(true);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String a) throws CertificateException {
                    throw new CertificateException("not a server");
                }
                public void checkServerTrusted(X509Certificate[] chain, String a) throws CertificateException {
                    try {
                        StringBuilder got = new StringBuilder(64);
                        for (byte b : MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()))
                            got.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
                        boolean known = false;
                        for (String pin : pins)       // every one compared, so the time taken says nothing
                            known |= MessageDigest.isEqual(got.toString().getBytes("US-ASCII"), pin.getBytes("US-ASCII"));
                        if (!known) throw new CertificateException("not a PC this phone is paired with");
                    } catch (CertificateException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new CertificateException(e.toString());
                    }
                }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, null);
            SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket(raw, host, port, true);
            s.setEnabledProtocols(new String[]{"TLSv1.3"});
            s.setSoTimeout(Math.max(timeoutMs, 3000));
            s.startHandshake();
            s.getOutputStream().write(("GBLINK1 " + secret + "\n").getBytes("US-ASCII"));
            s.getOutputStream().flush();
            s.setSoTimeout(0);
            return s;
        } catch (Exception e) {
            try { raw.close(); } catch (IOException ignored) {}
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("TLS to " + host + ":" + port + ": " + e);
        }
    }
}
