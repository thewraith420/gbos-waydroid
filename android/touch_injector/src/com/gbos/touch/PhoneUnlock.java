package com.gbos.touch;

import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Pocket mode's unlock: the laptop asks for the PIN when pocket mode is switched on with the phone locked, and this
 * types it into the phone's own PIN pad. The PIN travels like the keys typed into a cast window already do (laptop ->
 * helper, token-checked) and is never logged or kept: it lives only as key events.
 */
final class PhoneUnlock {
    private PhoneUnlock() {}

    /** "unlock ok" (unlocked, or wasn't locked), "unlock wrong" (still locked after Enter), "unlock failed <why>". */
    static synchronized String unlock(String pin) {
        if (!ShellCast.keyguardLocked()) return "unlock ok";
        if (pin == null || !pin.matches("[0-9A-Za-z]{4,32}")) return "unlock failed bad-pin";
        if (!PanelPower.isInteractive()) {
            Main.wakePhone("unlock for pocket mode");
            sleep(400);
        }
        // Open the PIN pad: a swipe up from the bottom of the lock screen (MEASURED 2026-11-28: dismiss-keyguard only
        // brings up the fingerprint overlay on a phone with a fingerprint enrolled).
        if (!LockPrompt.pinPadUp()) {
            int[] wh = screenSize();
            int x = wh[0] / 2;
            exec("input", "swipe", "" + x, "" + (wh[1] * 9 / 10), "" + x, "" + (wh[1] * 3 / 10), "250");
            for (int i = 0; i < 15 && !LockPrompt.pinPadUp(); i++) sleep(150);
            if (!LockPrompt.pinPadUp()) return "unlock failed no-pin-pad";
        }
        for (int i = 0; i < pin.length(); i++) {
            char c = pin.charAt(i);
            int code = Character.isDigit(c) ? KeyEvent.KEYCODE_0 + (c - '0')
                    : KeyEvent.KEYCODE_A + (Character.toLowerCase(c) - 'a');
            Main.typeOnPhone(code, Character.isUpperCase(c) ? KeyEvent.META_SHIFT_ON : 0);
        }
        Main.typeOnPhone(KeyEvent.KEYCODE_ENTER, 0);
        for (int i = 0; i < 20; i++) {
            sleep(150);
            if (!ShellCast.keyguardLocked()) {
                System.out.println("UNLOCK phone unlocked for pocket mode");
                if (ShellCast.pocket) ShellCast.pocketUnlocked = true;
                return "unlock ok";
            }
        }
        System.out.println("UNLOCK still locked after the PIN (wrong PIN?)");
        return "unlock wrong";
    }

    /** Lock the phone again (screen off = keyguard on). */
    static void lock(String why) {
        Main.sleepPhone();
        System.out.println("LOCK phone locked again (" + why + ")");
    }

    private static int[] screenSize() {
        String out = exec("wm", "size");
        int w = 1080, h = 2400;
        for (String l : out.split("\n")) {
            int i = l.indexOf(": ");
            if (i < 0) continue;
            String[] p = l.substring(i + 2).trim().split("x");
            try {
                w = Integer.parseInt(p[0].trim());
                h = Integer.parseInt(p[1].trim());
            } catch (RuntimeException ignored) {
            }
        }
        return new int[]{w, h};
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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
