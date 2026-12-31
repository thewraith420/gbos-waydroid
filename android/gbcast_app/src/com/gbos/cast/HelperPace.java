package com.gbos.cast;

/** When HelperKeeper asks a PC for a new phone helper. No Android in here: tools/test-helper-pace.sh runs it on a PC. */
final class HelperPace {
    static final long FIRST_MS = 60_000, MAX_MS = 30 * 60_000, STEADY_MS = 10 * 60_000;
    private long next = FIRST_MS, wait, last;
    private boolean tried, gaveUp;
    private int missed;

    /**
     * One look at the helper. True: ask a PC for a new one now. Two looks in a row must miss it, because an update
     * replaces it within seconds. Each further try waits longer, up to MAX_MS, and a helper that keeps dying does
     * not start the count over: only one that lasted STEADY_MS does.
     */
    synchronized boolean due(long now, boolean gone, boolean canAsk) {
        if (!gone) {
            missed = 0;
            if (gaveUp || tried && now - last >= STEADY_MS) fresh();
            return false;
        }
        missed++;
        return missed >= 2 && canAsk && !gaveUp && !(tried && now - last < wait);
    }

    /** A try has ended, however it went. */
    synchronized void tried(long now) {
        tried = true;
        last = now;
        wait = next;
        next = Math.min(next * 2, MAX_MS);
    }

    /** No use asking again on this network, unless a helper turns up some other way. */
    synchronized void giveUp() {
        gaveUp = true;
    }

    /** Another network: what failed before says nothing about this one. */
    synchronized void fresh() {
        tried = gaveUp = false;
        next = FIRST_MS;
    }
}
