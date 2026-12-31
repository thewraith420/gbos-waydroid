#!/bin/bash
# When GBOS Cast asks a PC to start the phone helper again (HelperPace.java), run on this PC. Needs only a JDK.
# Exit status 0 = all cases pass.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
T="$(mktemp -d "${TMPDIR:-/var/tmp}/pace.XXXXXX")"; trap 'rm -r "$T"' EXIT
mkdir -p "$T/com/gbos/cast"
cat > "$T/com/gbos/cast/PaceTest.java" <<'JAVA'
package com.gbos.cast;

public class PaceTest {
    static int failed;

    static void check(String name, Object got, Object want) {
        boolean ok = got.toString().equals(want.toString());
        if (!ok) failed++;
        System.out.println((ok ? "ok    " : "FAIL  ") + name + (ok ? "" : "   got " + got + ", wanted " + want));
    }

    /** Looks every 10 s for `minutes`; the minutes (rounded down) at which it asks. Each ask takes 20 s. */
    static java.util.List<Long> run(HelperPace p, long from, long minutes, java.util.function.LongPredicate gone,
                                    java.util.function.LongPredicate pc) {
        java.util.List<Long> asked = new java.util.ArrayList<>();
        for (long t = from; t < from + minutes * 60_000; t += 10_000) {
            if (!p.due(t, gone.test(t), pc.test(t))) continue;
            asked.add((t - from) / 60_000);
            t += 20_000;
            p.tried(t);
        }
        return asked;
    }

    public static void main(String[] a) {
        final long START = 5_000_000;
        HelperPace p = new HelperPace();
        check("a running helper is left alone", run(p, START, 600, t -> false, t -> true), "[]");
        check("one miss (an update replacing it) is not enough", p.due(START, true, true) || p.due(START, false, true)
                || p.due(START, true, true), false);

        p = new HelperPace();
        check("gone: asks at the second look", p.due(START, true, true) + " " + p.due(START + 10_000, true, true),
                "false true");

        p = new HelperPace();
        check("no PC: never asks; asks as soon as one answers",
                run(p, START, 480, t -> true, t -> t >= START + 470 * 60_000), "[470, 471, 473, 478]");

        p = new HelperPace();
        check("a PC that cannot start it: ever longer pauses, at most 30 min",
                run(p, START, 180, t -> true, t -> true), "[0, 1, 3, 8, 16, 32, 63, 93, 123, 154]");
        p.fresh();
        check("another network: asks at once", p.due(START + 181 * 60_000, true, true), true);

        // Comes back for a minute after every ask, then dies again.
        p = new HelperPace();
        final long[] upUntil = {0};
        java.util.List<Long> asked = new java.util.ArrayList<>();
        for (long t = START; t < START + 120 * 60_000; t += 10_000) {
            if (!p.due(t, t >= upUntil[0], true)) continue;
            asked.add((t - START) / 60_000);
            p.tried(t);
            upUntil[0] = t + 60_000;
        }
        check("a helper that keeps dying is not restarted every minute", asked.size() <= 9, true);

        p = new HelperPace();
        run(p, START, 60, t -> true, t -> true);
        run(p, START + 60 * 60_000, 40, t -> false, t -> true);
        check("one that ran for long and then stops: asks at once, and soon again",
                run(p, START + 100 * 60_000, 3, t -> true, t -> true), "[0, 1]");

        p = new HelperPace();
        run(p, START, 1, t -> true, t -> true);
        p.giveUp();
        check("USB debugging off: not asked again on this network", run(p, START + 60_000, 600, t -> true, t -> true), "[]");
        p.fresh();
        check("the next network: asked once more", p.due(START + 700 * 60_000, true, true), true);
        p.giveUp();
        p.due(START + 701 * 60_000, false, true);
        check("a helper started by hand that stops: asks again",
                run(p, START + 702 * 60_000, 1, t -> true, t -> true), "[0]");

        System.out.println(failed == 0 ? "all passed" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
JAVA
javac -d "$T" "$ROOT/android/gbcast_app/src/com/gbos/cast/HelperPace.java" "$T/com/gbos/cast/PaceTest.java"
java -cp "$T" com.gbos.cast.PaceTest
