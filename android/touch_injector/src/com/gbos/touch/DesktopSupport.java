package com.gbos.touch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shell-side support for Offstage Desktop Mode:
 * - Reads Pixel Launcher's workspace & folders via dumpsys to seed DesktopHomeActivity without mutating Display 0.
 * - Passes the seed JSON via base64 intent extra on launch so SELinux untrusted_app restrictions on /data/local/tmp
 *   never block seeding.
 * - Launches DesktopHomeActivity and DesktopShadeActivity on the decorated Offstage VirtualDisplay.
 */
final class DesktopSupport {
    private DesktopSupport() {}

    static final String SEED_FILE = "/data/local/tmp/gb-launcher-seed.json";
    static final String STOCK_HOME_FLAG = "/data/local/tmp/gb-desktop-stock-home";

    private static final Pattern ITEM_HEAD = Pattern.compile("ItemInfo\\(id=(-?\\d+) type=([A-Za-z0-9_]+)");
    private static final Pattern COMP_PKG = Pattern.compile("ComponentInfo\\{([A-Za-z0-9._]+)/");
    private static final Pattern SCREEN_CELL = Pattern.compile("screen=(-?\\d+) cell\\((-?\\d+),(-?\\d+)\\)");
    private static final Pattern RANK_PAT = Pattern.compile("rank=(-?\\d+)");
    private static final Pattern TITLE_PAT = Pattern.compile("title=([^;\\)]+)");

    private static volatile long lastHomeLaunchAt;
    private static volatile int consecutiveHomeTries;

    private static final class ChildItem {
        final int id, rank;
        final String pkg;

        ChildItem(int id, int rank, String pkg) {
            this.id = id;
            this.rank = rank;
            this.pkg = pkg;
        }
    }

    private static final class FolderEntry {
        final int id, screen, cellX, cellY;
        final boolean hotseat;
        final String title;
        final List<ChildItem> items = new ArrayList<>();

        FolderEntry(int id, String title, boolean hotseat, int screen, int cellX, int cellY) {
            this.id = id;
            this.title = title;
            this.hotseat = hotseat;
            this.screen = screen;
            this.cellX = cellX;
            this.cellY = cellY;
        }

        boolean hasRank(int r) {
            for (ChildItem c : items) if (c.rank == r) return true;
            return false;
        }

        void addPkg(int id, int rank, String pkg) {
            for (ChildItem c : items) if (c.pkg.equals(pkg)) return;
            items.add(new ChildItem(id, rank, pkg));
        }

        List<String> sortedPkgs() {
            Collections.sort(items, new Comparator<ChildItem>() {
                @Override public int compare(ChildItem a, ChildItem b) {
                    int r = Integer.compare(a.rank, b.rank);
                    return r != 0 ? r : Integer.compare(a.id, b.id);
                }
            });
            List<String> out = new ArrayList<>(items.size());
            for (ChildItem c : items) out.add(c.pkg);
            return out;
        }
    }

    private static final class AppEntry {
        final String pkg;
        final boolean hotseat;
        final int screen, cellX, cellY;

        AppEntry(String pkg, boolean hotseat, int screen, int cellX, int cellY) {
            this.pkg = pkg;
            this.hotseat = hotseat;
            this.screen = screen;
            this.cellX = cellX;
            this.cellY = cellY;
        }
    }

    /** Export Pixel Launcher's workspace folders and pinned apps into SEED_FILE for DesktopHomeActivity. */
    static synchronized void syncLauncherSeed() {
        String dump = exec(
                "dumpsys", "activity", "provider",
                "com.google.android.apps.nexuslauncher/com.android.launcher3.LauncherProvider");
        if (dump.isEmpty()) return;

        int start = dump.indexOf("---- items id map");
        if (start < 0) return;
        int end = dump.indexOf("---- extra items", start);
        String section = end > start ? dump.substring(start, end) : dump.substring(start);

        List<String> blocks = splitBlocks(section);
        List<FolderEntry> folders = new ArrayList<>();
        List<AppEntry> topApps = new ArrayList<>();
        List<ChildItem> deferred = new ArrayList<>();
        FolderEntry activeContiguousFolder = null;

        for (String block : blocks) {
            if (block.contains("predicted_hotseat_container")) {
                activeContiguousFolder = null;
                continue;
            }
            Matcher hm = ITEM_HEAD.matcher(block);
            if (!hm.find()) continue;
            int id = parseInt(hm.group(1), -1);
            String type = hm.group(2);
            if (id < 0 || "WIDGET".equals(type) || "14".equals(type)) {
                activeContiguousFolder = null;
                continue;
            }

            boolean isHotseat = block.contains("\n      hotseat {") || block.contains(" hotseat {");
            boolean isWorkspace = block.contains("\n      workspace {") || block.contains(" workspace {");

            int screen = 0, cellX = 0, cellY = 0;
            Matcher sc = SCREEN_CELL.matcher(block);
            if (sc.find()) {
                screen = parseInt(sc.group(1), 0);
                cellX = parseInt(sc.group(2), 0);
                cellY = parseInt(sc.group(3), 0);
            }
            int rank = 0;
            Matcher rm = RANK_PAT.matcher(block);
            if (rm.find()) rank = parseInt(rm.group(1), 0);

            if ("FOLDER".equals(type)) {
                String title = "Folder";
                Matcher tm = TITLE_PAT.matcher(block);
                if (tm.find()) {
                    String raw = tm.group(1).trim();
                    if (!raw.isEmpty() && !"null".equals(raw)) title = raw;
                }
                FolderEntry fe = new FolderEntry(id, title, isHotseat, screen, cellX, cellY);
                folders.add(fe);
                activeContiguousFolder = fe;
                continue;
            }

            if (!"APP".equals(type) && !"DEEP_SHORTCUT".equals(type)) {
                activeContiguousFolder = null;
                continue;
            }
            Matcher pm = COMP_PKG.matcher(block);
            if (!pm.find()) continue;
            String pkg = pm.group(1);
            if ("com.gbos.cast".equals(pkg)) continue;

            if (isHotseat || isWorkspace) {
                activeContiguousFolder = null;
                topApps.add(new AppEntry(pkg, isHotseat, screen, cellX, cellY));
            } else if (activeContiguousFolder != null) {
                // Contiguous children immediately following a FOLDER belong to it regardless of rank order.
                activeContiguousFolder.addPkg(id, rank, pkg);
            } else {
                deferred.add(new ChildItem(id, rank, pkg));
            }
        }

        // Resolve non-contiguous folder children (e.g. later additions or empty folders listed at the tail).
        Collections.sort(deferred, new Comparator<ChildItem>() {
            @Override public int compare(ChildItem a, ChildItem b) {
                return Integer.compare(a.id, b.id);
            }
        });
        List<FolderEntry> emptyFolders = new ArrayList<>();
        for (FolderEntry f : folders) {
            if (f.items.isEmpty()) emptyFolders.add(f);
        }
        int emptyIdx = -1;
        for (ChildItem d : deferred) {
            FolderEntry best = null;
            // Extension of an existing populated folder (e.g. rank 18, 19 added to an 18-item folder).
            if (d.rank > 0) {
                for (FolderEntry f : folders) {
                    if (!f.items.isEmpty() && !f.hasRank(d.rank)
                            && d.rank >= f.items.size() && d.rank <= f.items.size() + 3) {
                        best = f;
                        break;
                    }
                }
            }
            if (best == null && !emptyFolders.isEmpty()) {
                if (d.rank == 0 || emptyIdx < 0) {
                    if (emptyIdx + 1 < emptyFolders.size()) emptyIdx++;
                }
                if (emptyIdx >= 0 && emptyIdx < emptyFolders.size()) {
                    best = emptyFolders.get(emptyIdx);
                }
            }
            if (best != null) {
                best.addPkg(d.id, d.rank, d.pkg);
            }
        }

        Collections.sort(folders, new Comparator<FolderEntry>() {
            @Override public int compare(FolderEntry a, FolderEntry b) {
                if (a.hotseat != b.hotseat) return a.hotseat ? 1 : -1;
                if (a.screen != b.screen) return Integer.compare(a.screen, b.screen);
                if (a.cellY != b.cellY) return Integer.compare(a.cellY, b.cellY);
                return Integer.compare(a.cellX, b.cellX);
            }
        });
        Collections.sort(topApps, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                if (a.hotseat != b.hotseat) return a.hotseat ? -1 : 1;
                if (a.screen != b.screen) return Integer.compare(a.screen, b.screen);
                if (a.cellY != b.cellY) return Integer.compare(a.cellY, b.cellY);
                return Integer.compare(a.cellX, b.cellX);
            }
        });

        try {
            JSONArray items = new JSONArray();
            for (FolderEntry f : folders) {
                List<String> sorted = f.sortedPkgs();
                if (sorted.isEmpty()) continue;
                JSONObject o = new JSONObject();
                o.put("type", "folder");
                o.put("title", f.title);
                JSONArray pa = new JSONArray();
                for (String p : sorted) pa.put(p);
                o.put("pkgs", pa);
                items.put(o);
            }
            Set<String> seenTop = new LinkedHashSet<>();
            for (AppEntry a : topApps) {
                if (!seenTop.add(a.pkg)) continue;
                JSONObject o = new JSONObject();
                o.put("type", "app");
                o.put("pkg", a.pkg);
                items.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("items", items);

            File tmp = new File(SEED_FILE + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((root.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            tmp.setReadable(true, false);
            File dst = new File(SEED_FILE);
            if (tmp.renameTo(dst)) dst.setReadable(true, false);
            System.out.println("DESKTOP seed synced: " + folders.size() + " folders, " + seenTop.size() + " top apps");
        } catch (Throwable t) {
            System.out.println("DESKTOP seed write failed: " + t);
        }
    }

    static void syncLauncherSeedAsync(final boolean force) {
        File f = new File(SEED_FILE);
        long now = System.currentTimeMillis();
        if (!force && f.exists() && now - f.lastModified() < 600_000L) return;
        Thread t = new Thread(new Runnable() {
            public void run() { syncLauncherSeed(); }
        }, "gb-desktop-seed");
        t.setDaemon(true);
        t.start();
    }

    static void onDesktopDisplayCreated(final int displayId) {
        if (displayId < 0) return;
        DesktopWindows.watch(displayId);    // apps on the Desktop as windows (maximize as a toggle)
        consecutiveHomeTries = 0;
        Thread t = new Thread(new Runnable() {
            public void run() {
                File f = new File(SEED_FILE);
                boolean hasSeed = f.exists() && f.length() > 0;
                if (!hasSeed) syncLauncherSeed();
                try { Thread.sleep(hasSeed ? 80 : 250); } catch (InterruptedException ignored) {}
                if (!new File(STOCK_HOME_FLAG).exists()) {
                    launchDesktopHome(displayId);
                }
                if (hasSeed && System.currentTimeMillis() - f.lastModified() > 600_000L) {
                    syncLauncherSeed();
                }
            }
        }, "gb-desktop-init");
        t.setDaemon(true);
        t.start();
    }

    static void noteNonLauncherTop() {
        consecutiveHomeTries = 0;
    }

    static void launchDesktopHome(int displayId) {
        if (displayId < 0) return;
        List<String> cmd = new ArrayList<>();
        cmd.add("am");
        cmd.add("start");
        cmd.add("--display");
        cmd.add(String.valueOf(displayId));
        // As the display's home: it stays behind the app windows (DesktopWindows), where an ordinary fullscreen task
        // came to the front and covered them all. Fullscreen: the display itself defaults to windows.
        cmd.add("--activityType");
        cmd.add("2");
        cmd.add("--windowingMode");
        cmd.add("1");
        cmd.add("-f");
        cmd.add("0x10000000");
        cmd.add("-n");
        cmd.add("com.gbos.cast/.DesktopHomeActivity");
        File f = new File(SEED_FILE);
        if (f.exists() && f.length() > 0 && f.length() <= 48_000) {
            try {
                byte[] b = Files.readAllBytes(f.toPath());
                String b64 = Base64.getEncoder().encodeToString(b);
                cmd.add("--es");
                cmd.add("seed_b64");
                cmd.add(b64);
            } catch (Throwable ignored) {}
        }
        exec(cmd.toArray(new String[0]));
    }

    static void maybeEnsureDesktopHome(final int displayId) {
        if (displayId < 0 || new File(STOCK_HOME_FLAG).exists()) return;
        long now = System.currentTimeMillis();
        long cooldown = consecutiveHomeTries >= 3 ? 15_000L : 1500L;
        if (now - lastHomeLaunchAt < cooldown) return;
        lastHomeLaunchAt = now;
        consecutiveHomeTries++;
        Thread t = new Thread(new Runnable() {
            public void run() { launchDesktopHome(displayId); }
        }, "gb-desktop-home");
        t.setDaemon(true);
        t.start();
    }

    static void openShadeAsync(final int displayId, final boolean toggle) {
        if (displayId < 0) return;
        Thread t = new Thread(new Runnable() {
            public void run() {
                if (toggle) {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopShadeActivity",
                            "--ez", "toggle", "true");
                } else {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopShadeActivity");
                }
            }
        }, "gb-desktop-shade");
        t.setDaemon(true);
        t.start();
    }

    static void openRecentsAsync(final int displayId, final boolean toggle) {
        if (displayId < 0) return;
        Thread t = new Thread(new Runnable() {
            public void run() {
                String json = DesktopWindows.tasksJson(displayId);
                String b64 = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
                if (toggle) {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopRecentsActivity",
                            "--es", "tasks_b64", b64, "--ez", "toggle", "true");
                } else {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopRecentsActivity",
                            "--es", "tasks_b64", b64);
                }
            }
        }, "gb-desktop-recents");
        t.setDaemon(true);
        t.start();
    }

    static void openAppsAsync(final int displayId, final boolean toggle) {
        if (displayId < 0) return;
        Thread t = new Thread(new Runnable() {
            public void run() {
                if (toggle) {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopAppsActivity",
                            "--ez", "toggle", "true");
                } else {
                    exec("am", "start", "--display", String.valueOf(displayId),
                            "--windowingMode", "1", "-f", "0x10010000",
                            "-n", "com.gbos.cast/.DesktopAppsActivity");
                }
            }
        }, "gb-desktop-apps");
        t.setDaemon(true);
        t.start();
    }

    private static List<String> splitBlocks(String section) {
        List<String> out = new ArrayList<>();
        String[] lines = section.split("\n");
        StringBuilder cur = null;
        for (String l : lines) {
            if (l.contains("ItemInfo(id=")) {
                if (cur != null) out.add(cur.toString());
                cur = new StringBuilder(l);
            } else if (cur != null) {
                cur.append('\n').append(l);
            }
        }
        if (cur != null) out.add(cur.toString());
        return out;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private static String exec(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                for (String l; (l = r.readLine()) != null; ) sb.append(l).append('\n');
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
