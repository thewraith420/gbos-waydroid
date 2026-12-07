package com.gbos.touch;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.KeyStore;
import java.security.MessageDigest;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * The phone's shared storage for the laptop's file manager ("Pixel 7" in GNOME Files), over TLS.
 *
 * Why our own and not GBOS's: GBOS reaches the phone's files through Google's cross-device link, which exists only
 * inside GBOS and moved about 0.2 MB/s (MEASURED 2026-12-03: two 2.3-2.6 MB photos, ~13 s each). This runs in the
 * helper, so it works with GBOS off and at Wi-Fi speed.
 *
 * Encrypted or not at all: it starts only when KEYSTORE (a PKCS12 the laptop made and pushed over adb) is there, and the
 * laptop pins that certificate. The helper's other port is plaintext; file contents must not be.
 *
 * Wire format: one request line "<token> <op> [args]", args URL-encoded (UTF-8), paths relative to ROOT. Replies start
 * with "OK ..." or "ERR <reason>". Several requests per connection.
 *   hello                       OK gbfiles 1 <device name>
 *   stat <p>                    OK <d|f> <size> <mtimeMs>
 *   list <p>                    OK <n>, then n lines "<d|f>\t<size>\t<mtimeMs>\t<name>"
 *   read <p> <off> <len>        OK <n>, then n raw bytes
 *   put <p>                     then frames "<len>\n<bytes>", ending "0\n"; written to a temp file renamed at the end;
 *                               OK <size>. A frame "-1\n" aborts (the temp file is removed).
 *   mkdir <p> | delete <p>      OK   (delete is recursive, as WebDAV's DELETE of a folder is)
 *   move <src> <dst> <0|1> | copy <src> <dst> <0|1>     last arg: overwrite an existing destination
 *   space                       OK <freeBytes> <totalBytes>
 *   unlock <pin>                OK unlock ok|wrong|failed <why>   (pocket mode's PIN entry: PhoneUnlock)
 *   control                     OK control, and from then on the connection speaks Main's control protocol (touch,
 *                               keys, cast commands)
 *
 * The PIN travels only here: the helper's plaintext port refuses "unlock" (FOUND 2026-12-03: the PIN used to cross the
 * network in clear on it).
 */
final class PhoneFiles {
    private PhoneFiles() {}

    static final int PORT = 8140;   // outside 8110-8129: the laptop's helper probe sends plaintext pings there
    static final String KEYSTORE = "/data/local/tmp/gb-files.p12";
    private static final char[] KEYSTORE_PASS = "gbos-files".toCharArray();   // the file's protection is its mode (0600)
    private static final String DEFAULT_ROOT = "/storage/emulated/0";
    private static final int MAX_READ = 8 << 20;

    private static volatile boolean running;
    private static String root = DEFAULT_ROOT;

    /** Standalone test: app_process / com.gbos.touch.PhoneFiles <port> <token> [root] */
    public static void main(String[] args) throws Exception {
        if (args.length > 2) root = args[2];
        if (!start(Integer.parseInt(args[0]), args[1])) System.exit(2);
        while (true) Thread.sleep(60_000);
    }

    /** Starts the server on its own thread. False (and nothing listening) without a keystore or on any TLS error. */
    static synchronized boolean start(final int port, final String token) {
        if (running) return true;
        File ks = new File(KEYSTORE);
        if (!ks.exists()) {
            System.out.println("FILES off: no " + KEYSTORE + " (the laptop pushes it with the helper)");
            return false;
        }
        final SSLServerSocket srv;
        try {
            KeyStore k = KeyStore.getInstance("PKCS12");
            try (InputStream in = new FileInputStream(ks)) { k.load(in, KEYSTORE_PASS); }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(k, KEYSTORE_PASS);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            srv = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket(port);
            srv.setEnabledProtocols(new String[]{"TLSv1.3"});
        } catch (Throwable t) {
            System.out.println("FILES off: TLS setup failed: " + t);
            return false;
        }
        running = true;
        System.out.println("FILES_READY port=" + port + " root=" + root);
        Thread acc = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        final Socket s = srv.accept();
                        InetAddress a = s.getInetAddress();
                        if (!a.isLoopbackAddress() && !Main.onLocalSubnet(a)) {
                            System.out.println("FILES refused " + a.getHostAddress());
                            s.close();
                            continue;
                        }
                        Thread t = new Thread(new Runnable() { public void run() { serve(s, token); } }, "gb-files-client");
                        t.setDaemon(true);
                        t.start();
                    } catch (Throwable t) {
                        System.out.println("FILES accept: " + t);
                        try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                    }
                }
            }
        }, "gb-files");
        acc.setDaemon(true);
        acc.start();
        return true;
    }

    private static void serve(Socket s, String token) {
        try {
            s.setSoTimeout(120_000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);
            String line;
            while ((line = readLine(in)) != null) {
                String[] p = line.split(" ");
                if (p.length < 2 || !constantTimeEq(token, p[0])) {
                    // A wrong token ends the connection: no guessing several per handshake.
                    reply(out, "ERR auth");
                    return;
                }
                ShellCast.notePeer(s.getInetAddress().getHostAddress());
                if ("control".equals(p[1])) {
                    s.setSoTimeout(0);                          // a cast window may sit idle for hours
                    reply(out, "OK control");
                    Main.serve(s, in, token);                   // returns when the laptop goes away
                    return;
                }
                try {
                    handle(p, in, out);
                } catch (IOException e) {
                    throw e;                                    // the connection itself broke
                } catch (Throwable t) {
                    reply(out, "ERR " + t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).replace('\n', ' '));
                }
            }
        } catch (Throwable t) {
            // Client went away or idled out; nothing to clean up beyond the socket.
        } finally {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static void handle(String[] p, InputStream in, OutputStream out) throws Exception {
        String op = p[1];
        switch (op) {
            case "hello": {
                String name = android.os.Build.MODEL;
                reply(out, "OK gbfiles 1 " + enc(name));
                return;
            }
            case "stat": {
                File f = resolve(arg(p, 2));
                if (!f.exists()) { reply(out, "ERR notfound"); return; }
                reply(out, "OK " + (f.isDirectory() ? "d" : "f") + " " + (f.isDirectory() ? 0 : f.length()) + " " + f.lastModified());
                return;
            }
            case "list": {
                File d = resolve(arg(p, 2));
                File[] kids = d.listFiles();
                if (kids == null) { reply(out, d.exists() ? "ERR notdir" : "ERR notfound"); return; }
                StringBuilder sb = new StringBuilder();
                int n = 0;
                for (File k : kids) {
                    if (k.getName().startsWith(".gbfiles-") && k.getName().endsWith(".part")) continue;   // uploads in flight
                    boolean dir = k.isDirectory();
                    sb.append(dir ? 'd' : 'f').append('\t').append(dir ? 0 : k.length()).append('\t')
                            .append(k.lastModified()).append('\t').append(k.getName().replace('\n', ' ')).append('\n');
                    n++;
                }
                out.write(("OK " + n + "\n").getBytes("UTF-8"));
                out.write(sb.toString().getBytes("UTF-8"));
                out.flush();
                return;
            }
            case "read": {
                File f = resolve(arg(p, 2));
                long off = Long.parseLong(p[3]);
                int len = (int) Math.min(Long.parseLong(p[4]), MAX_READ);
                if (!f.isFile()) { reply(out, f.exists() ? "ERR isdir" : "ERR notfound"); return; }
                try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                    long avail = Math.max(0, r.length() - off);
                    int n = (int) Math.min(len, avail);
                    byte[] buf = new byte[n];
                    r.seek(off);
                    r.readFully(buf);
                    out.write(("OK " + n + "\n").getBytes("UTF-8"));
                    out.write(buf);
                    out.flush();
                }
                return;
            }
            case "put": {
                File f = resolve(arg(p, 2));
                File parent = f.getParentFile();
                if (parent == null || !parent.isDirectory()) { drainFrames(in); reply(out, "ERR noparent"); return; }
                if (f.isDirectory()) { drainFrames(in); reply(out, "ERR isdir"); return; }
                File tmp = new File(parent, ".gbfiles-" + Long.toHexString(System.nanoTime()) + ".part");
                long total = 0;
                boolean ok = false;
                try (OutputStream o = new BufferedOutputStream(new FileOutputStream(tmp), 1 << 20)) {
                    byte[] buf = new byte[1 << 20];
                    while (true) {
                        String h = readLine(in);
                        if (h == null) throw new IOException("connection closed mid-upload");
                        long n = Long.parseLong(h.trim());
                        if (n == 0) { ok = true; break; }
                        if (n < 0) break;
                        while (n > 0) {
                            int r = in.read(buf, 0, (int) Math.min(buf.length, n));
                            if (r < 0) throw new IOException("connection closed mid-upload");
                            o.write(buf, 0, r);
                            n -= r;
                            total += r;
                        }
                    }
                } finally {
                    if (!ok) tmp.delete();
                }
                if (!ok) { reply(out, "ERR aborted"); return; }
                if (!tmp.renameTo(f)) {
                    // renameTo does not replace on every filesystem: remove the old file, then retry.
                    if (!(f.delete() && tmp.renameTo(f))) { tmp.delete(); reply(out, "ERR rename"); return; }
                }
                reply(out, "OK " + total);
                return;
            }
            case "mkdir": {
                File d = resolve(arg(p, 2));
                if (d.exists()) { reply(out, "ERR exists"); return; }
                File parent = d.getParentFile();
                if (parent == null || !parent.isDirectory()) { reply(out, "ERR noparent"); return; }
                reply(out, d.mkdir() ? "OK" : "ERR mkdir");
                return;
            }
            case "delete": {
                File f = resolve(arg(p, 2));
                if (isRoot(f)) { reply(out, "ERR root"); return; }
                if (!f.exists()) { reply(out, "ERR notfound"); return; }
                reply(out, deleteTree(f) ? "OK" : "ERR delete");
                return;
            }
            case "move":
            case "copy": {
                File src = resolve(arg(p, 2)), dst = resolve(arg(p, 3));
                boolean overwrite = "1".equals(p.length > 4 ? p[4] : "0");
                if (isRoot(src) || isRoot(dst)) { reply(out, "ERR root"); return; }
                if (!src.exists()) { reply(out, "ERR notfound"); return; }
                if ((dst.getPath() + "/").startsWith(src.getPath() + "/")) { reply(out, "ERR intoself"); return; }
                File parent = dst.getParentFile();
                if (parent == null || !parent.isDirectory()) { reply(out, "ERR noparent"); return; }
                boolean existed = dst.exists();
                if (existed && !overwrite) { reply(out, "ERR exists"); return; }
                if (existed && !deleteTree(dst)) { reply(out, "ERR delete"); return; }
                boolean ok = op.equals("move") ? (src.renameTo(dst) || (copyTree(src, dst) && deleteTree(src)))
                        : copyTree(src, dst);
                reply(out, ok ? (existed ? "OK replaced" : "OK created") : "ERR " + op);
                return;
            }
            case "unlock": {
                String pin = arg(p, 2);
                reply(out, "OK " + PhoneUnlock.unlock(pin));
                return;
            }
            case "space": {
                File r = new File(root);
                reply(out, "OK " + r.getUsableSpace() + " " + r.getTotalSpace());
                return;
            }
            case "appslist": {
                PhoneApps.list(out);
                return;
            }
            case "appicons": {
                int n = p.length > 2 ? Integer.parseInt(p[2]) : 0;
                PhoneApps.icons(n, in, out);
                return;
            }
            default:
                reply(out, "ERR unknown");
        }
    }

    /** A path under ROOT, or an exception: ".." and anything that resolves outside ROOT are refused. */
    private static File resolve(String rel) throws IOException {
        String clean = rel.replace('\\', '/');
        for (String part : clean.split("/")) {
            if (part.equals("..")) throw new SecurityException("path escapes the storage root");
        }
        File f = new File(root, clean);
        String canon = f.getCanonicalPath(), base = new File(root).getCanonicalPath();
        if (!canon.equals(base) && !canon.startsWith(base + "/")) throw new SecurityException("path escapes the storage root");
        return new File(base, canon.substring(base.length()));
    }

    private static boolean isRoot(File f) throws IOException {
        return f.getCanonicalPath().equals(new File(root).getCanonicalPath());
    }

    private static boolean deleteTree(File f) {
        // Never follow a symlink into another tree: delete the link itself.
        try {
            if (f.isDirectory() && f.getCanonicalPath().equals(f.getAbsolutePath())) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) if (!deleteTree(k)) return false;
            }
        } catch (IOException e) {
            return false;
        }
        return f.delete();
    }

    private static boolean copyTree(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.mkdir()) return false;
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) if (!copyTree(k, new File(dst, k.getName()))) return false;
            return true;
        }
        try (InputStream i = new FileInputStream(src); OutputStream o = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 20];
            for (int r; (r = i.read(buf)) > 0; ) o.write(buf, 0, r);
        }
        dst.setLastModified(src.lastModified());
        return true;
    }

    private static void drainFrames(InputStream in) throws IOException {
        byte[] buf = new byte[65536];
        while (true) {
            String h = readLine(in);
            if (h == null) return;
            long n = Long.parseLong(h.trim());
            if (n <= 0) return;
            while (n > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, n));
                if (r < 0) return;
                n -= r;
            }
        }
    }

    private static String arg(String[] p, int i) throws Exception {
        return i < p.length ? URLDecoder.decode(p[i], "UTF-8") : "";
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return "phone"; }
    }

    private static void reply(OutputStream out, String s) throws IOException {
        out.write((s + "\n").getBytes("UTF-8"));
        out.flush();
    }

    private static boolean constantTimeEq(String a, String b) {
        try {
            return MessageDigest.isEqual(a.getBytes("UTF-8"), b.getBytes("UTF-8"));
        } catch (Exception e) {
            return false;
        }
    }

    /** One '\n'-terminated line as UTF-8 (byte-wise, so the raw bytes after it stay in the stream). */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(128);
        while (true) {
            int c = in.read();
            if (c < 0) return b.size() == 0 ? null : b.toString("UTF-8");
            if (c == '\n') return b.toString("UTF-8");
            if (b.size() > 16384) throw new IOException("request line too long");
            b.write(c);
        }
    }
}
