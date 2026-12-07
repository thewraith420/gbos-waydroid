package com.gbos.touch;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fast, incremental, parallel pull of installed launcher apps and PNG icons over the helper's pinned TLS socket.
 * Runs inside the shell uid (VirtualScreen.systemContext), so every paired PC (including GNOME Integration installs
 * without Waydroid) can sync apps directly on demand.
 */
final class PhoneApps {
    private static final int ICON_PX = 96;
    private static final int MAX_ICONS_PER_REQ = 1000;

    private static final ThreadPoolExecutor POOL;

    static {
        int threads = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
        final AtomicInteger seq = new AtomicInteger(1);
        POOL = new ThreadPoolExecutor(
                threads, threads, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "gb-apps-" + seq.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
        POOL.allowCoreThreadTimeOut(true);
    }

    private PhoneApps() {}

    private static final class AppEntry {
        final String pkg;
        final long updatedAt;
        final String label;

        AppEntry(String pkg, long updatedAt, String label) {
            this.pkg = pkg;
            this.updatedAt = updatedAt;
            this.label = label;
        }
    }

    private static final class IconResult {
        final String pkg;
        final byte[] png;

        IconResult(String pkg, byte[] png) {
            this.pkg = pkg;
            this.png = png;
        }
    }

    private static Map<String, ResolveInfo> queryLauncherMap(PackageManager pm) {
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        Map<String, ResolveInfo> byPkg = new LinkedHashMap<>();
        if (ris == null) return byPkg;
        for (ResolveInfo ri : ris) {
            if (ri == null || ri.activityInfo == null || ri.activityInfo.packageName == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (!byPkg.containsKey(pkg)) byPkg.put(pkg, ri);
        }
        return byPkg;
    }

    private static Map<String, Long> packageUpdateTimes(PackageManager pm) {
        Map<String, Long> times = new HashMap<>();
        try {
            List<PackageInfo> pkgs = pm.getInstalledPackages(0);
            if (pkgs != null) {
                for (PackageInfo pi : pkgs) {
                    if (pi != null && pi.packageName != null) {
                        times.put(pi.packageName, pi.lastUpdateTime);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return times;
    }

    private static long fallbackUpdateTime(ResolveInfo ri) {
        try {
            if (ri != null && ri.activityInfo != null && ri.activityInfo.applicationInfo != null) {
                String dir = ri.activityInfo.applicationInfo.sourceDir;
                if (dir != null) return new File(dir).lastModified();
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    /** Return all launcher apps as OK <N> followed by <pkg>\t<lastUpdateTime>\t<label> lines. */
    static void list(OutputStream out) throws Exception {
        final PackageManager pm = VirtualScreen.systemContext().getPackageManager();
        Map<String, ResolveInfo> byPkg = queryLauncherMap(pm);
        Map<String, Long> times = packageUpdateTimes(pm);

        List<Future<AppEntry>> futures = new ArrayList<>(byPkg.size());
        for (Map.Entry<String, ResolveInfo> e : byPkg.entrySet()) {
            final String pkg = e.getKey();
            final ResolveInfo ri = e.getValue();
            Long t = times.get(pkg);
            final long updatedAt = t != null ? t : fallbackUpdateTime(ri);
            futures.add(POOL.submit(new Callable<AppEntry>() {
                @Override public AppEntry call() {
                    String label = pkg;
                    try {
                        CharSequence l = ri.loadLabel(pm);
                        if (l != null && l.length() > 0) {
                            String clean = l.toString().replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim();
                            if (!clean.isEmpty()) label = clean;
                        }
                    } catch (Throwable ignored) {}
                    return new AppEntry(pkg, updatedAt, label);
                }
            }));
        }

        List<AppEntry> entries = new ArrayList<>(futures.size());
        for (Future<AppEntry> f : futures) {
            entries.add(f.get());
        }
        Collections.sort(entries, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                int c = a.label.compareToIgnoreCase(b.label);
                return c != 0 ? c : a.pkg.compareTo(b.pkg);
            }
        });

        StringBuilder sb = new StringBuilder(entries.size() * 48);
        for (AppEntry e : entries) {
            sb.append(e.pkg).append('\t').append(e.updatedAt).append('\t').append(e.label).append('\n');
        }
        out.write(("OK " + entries.size() + "\n").getBytes(StandardCharsets.UTF_8));
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** Render requested launcher icons in parallel and stream OK <N> followed by <pkg>\t<len>\n + raw PNG bytes. */
    static void icons(int count, InputStream in, OutputStream out) throws Exception {
        if (count < 0 || count > MAX_ICONS_PER_REQ) {
            throw new IOException("bad icon count: " + count);
        }
        List<String> pkgs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String line = PhoneFiles.readLine(in);
            if (line == null) throw new IOException("EOF reading icon package list");
            pkgs.add(line.trim());
        }

        final PackageManager pm = VirtualScreen.systemContext().getPackageManager();
        final Map<String, ResolveInfo> byPkg = queryLauncherMap(pm);
        CompletionService<IconResult> cs = new ExecutorCompletionService<>(POOL);

        for (final String pkg : pkgs) {
            cs.submit(new Callable<IconResult>() {
                @Override public IconResult call() {
                    if (pkg.isEmpty()) return new IconResult(pkg, null);
                    try {
                        ResolveInfo ri = byPkg.get(pkg);
                        Drawable d = ri != null ? ri.loadIcon(pm) : null;
                        if (d == null) d = pm.getApplicationIcon(pkg);
                        return new IconResult(pkg, render(d));
                    } catch (Throwable ignored) {
                        return new IconResult(pkg, null);
                    }
                }
            });
        }

        out.write(("OK " + pkgs.size() + "\n").getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < pkgs.size(); i++) {
            IconResult res = cs.take().get();
            int len = res.png != null ? res.png.length : 0;
            out.write((res.pkg + "\t" + len + "\n").getBytes(StandardCharsets.UTF_8));
            if (len > 0) {
                out.write(res.png);
            }
            if ((i & 15) == 15) out.flush();
        }
        out.flush();
    }

    private static byte[] render(Drawable d) {
        if (d == null) return null;
        Bitmap result = null;
        try {
            if (d instanceof AdaptiveIconDrawable) {
                int full = ICON_PX * 108 / 72;
                Bitmap big = Bitmap.createBitmap(full, full, Bitmap.Config.ARGB_8888);
                try {
                    d.setBounds(0, 0, full, full);
                    d.draw(new Canvas(big));
                    int off = (full - ICON_PX) / 2;
                    result = Bitmap.createBitmap(big, off, off, ICON_PX, ICON_PX);
                } finally {
                    if (result != big) big.recycle();
                }
            } else {
                result = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, ICON_PX, ICON_PX);
                d.draw(new Canvas(result));
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream(8192);
            result.compress(Bitmap.CompressFormat.PNG, 100, bo);
            return bo.toByteArray();
        } finally {
            if (result != null) result.recycle();
        }
    }
}
