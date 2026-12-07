package com.gbos.touch;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Every connection the helper opens to the laptop (screen video, sound): TLS to a laptop presenting one of the
 * certificates whose fingerprints the paired PCs pushed over adb (PIN_FILE, one per line: a phone can be paired with
 * several PCs, which share the link secret), then "GBLINK1 <link secret>" so the laptop knows it is us.
 * No fingerprint file, a different certificate: no connection, and nothing is ever sent in clear. The laptop's half is
 * gbos_files_tls.accept_link.
 */
final class LinkTls {
    private LinkTls() {}

    static final String PIN_FILE = "/data/local/tmp/gb-laptop.pin";

    static Socket connect(String host, int port, int timeoutMs) throws IOException {
        final java.util.Set<String> pins = readPins();
        Socket raw = new Socket();
        try {
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            raw.setTcpNoDelay(true);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException {
                    throw new CertificateException("not a server");
                }
                public void checkServerTrusted(X509Certificate[] chain, String a) throws CertificateException {
                    try {
                        String got = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
                        boolean known = false;
                        for (String pin : pins)       // every one compared, so the time taken says nothing
                            known |= MessageDigest.isEqual(got.getBytes("US-ASCII"), pin.getBytes("US-ASCII"));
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
            s.setSoTimeout(timeoutMs);
            s.startHandshake();
            s.getOutputStream().write(("GBLINK1 " + secret() + "\n").getBytes("US-ASCII"));
            s.getOutputStream().flush();
            s.setSoTimeout(0);
            return s;
        } catch (Exception e) {
            try { raw.close(); } catch (IOException ignored) {}
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("TLS to " + host + ":" + port + ": " + e);
        }
    }

    private static java.util.Set<String> readPins() throws IOException {
        java.util.Set<String> pins = new java.util.LinkedHashSet<>();
        try (BufferedReader r = new BufferedReader(new FileReader(PIN_FILE))) {
            String l;
            while ((l = r.readLine()) != null)
                if (l.trim().matches("[0-9a-f]{64}")) pins.add(l.trim());
        }
        if (pins.isEmpty()) throw new IOException("no laptop fingerprint in " + PIN_FILE + " (re-arm pushes it)");
        return pins;
    }

    static String secret() throws Exception {
        return hmacHex(Main.TOKEN, "gbos-link-v1");
    }

    static String hmacHex(String key, String message) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key.getBytes("UTF-8"), "HmacSHA256"));
        return hex(m.doFinal(message.getBytes("US-ASCII")));
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }
}
