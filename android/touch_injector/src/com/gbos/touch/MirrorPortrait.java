package com.gbos.touch;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;

/**
 * Keeps Display 0 upright in portrait while a plain Mirror Mode window is open, even if the physical
 * phone is resting sideways with Auto-rotate enabled. Saves the phone's prior rotation settings in
 * {@link #APPLIED} and restores them 2 s after leaving Mirror Mode (or on exit/restart recovery).
 */
final class MirrorPortrait {
    private MirrorPortrait() {}

    private static final String APPLIED = "/data/local/tmp/gb-mirror-rot";
    private static final long RESTORE_AFTER_MS = 2000;

    static volatile boolean applied = new File(APPLIED).exists();
    private static boolean checkedThisWindow;
    private static long offSince;

    /** Restores any portrait lock left behind if a previous helper process was killed. */
    static void recoverAfterKill() {
        if (new File(APPLIED).exists()) restore("helper restarted");
    }

    /** Restores saved rotation settings synchronously on helper exit. */
    static void shutdownRestore() {
        if (new File(APPLIED).exists()) restore("touch injector exiting");
    }

    /** Immediately restores saved rotation settings when leaving plain Mirror Mode. */
    static synchronized void ensureRestored(String why) {
        checkedThisWindow = false;
        if (applied) restore(why);
    }

    /** Called periodically from ShellCast's privacy loop to lock/restore Display 0 orientation. */
    static void tick(boolean window, boolean offstage, boolean tablet) {
        boolean want = window && !offstage && !tablet && !ShellCast.keyguardLocked();
        if (want) {
            offSince = 0;
            if (!applied && !checkedThisWindow) {
                checkedThisWindow = true;
                apply();
            }
            return;
        }
        checkedThisWindow = false;
        if (!applied) return;
        if (offstage || tablet) {
            offSince = 0;
            restore("another mode took over");
            return;
        }
        long now = System.currentTimeMillis();
        if (offSince == 0) offSince = now;
        if (now - offSince >= RESTORE_AFTER_MS) {
            restore(!window ? "cast window closed" : "phone locked");
        }
    }

    private static synchronized void apply() {
        if (applied) return;
        String accel = readSetting("accelerometer_rotation");
        String rot = readSetting("user_rotation");
        accel = "1".equals(accel) ? "1" : "0";
        rot = rot.matches("[0-3]") ? rot : "0";
        if ("0".equals(accel) && "0".equals(rot)) return;

        try (FileOutputStream f = new FileOutputStream(APPLIED)) {
            f.write((accel + " " + rot + "\n").getBytes());
        } catch (Exception e) {
            System.out.println("MIRROR can't record rotation (" + e + "): skipping portrait lock");
            return;
        }
        exec("settings", "put", "system", "accelerometer_rotation", "0");
        exec("settings", "put", "system", "user_rotation", "0");
        applied = true;
        System.out.println("MIRROR portrait lock on (saved accel=" + accel + " rot=" + rot + ")");
    }

    private static synchronized void restore(String why) {
        String accel = "1";
        String rot = "0";
        try {
            String[] p = new String(Files.readAllBytes(new File(APPLIED).toPath())).trim().split("\\s+");
            if (p.length >= 2) {
                if ("0".equals(p[0]) || "1".equals(p[0])) accel = p[0];
                if (p[1].matches("[0-3]")) rot = p[1];
            }
        } catch (Exception ignored) {}
        exec("settings", "put", "system", "user_rotation", rot);
        exec("settings", "put", "system", "accelerometer_rotation", accel);
        new File(APPLIED).delete();
        applied = false;
        offSince = 0;
        checkedThisWindow = false;
        System.out.println("MIRROR portrait lock off (" + why + "; restored accel=" + accel + " rot=" + rot + ")");
    }

    private static String readSetting(String key) {
        return exec("settings", "get", "system", key).trim();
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
