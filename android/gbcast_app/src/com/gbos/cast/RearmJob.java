package com.gbos.cast;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/**
 * Starts the phone helper again after a phone restart, without anyone pressing Re-arm. FOUND 2026-12-08: a restart
 * left the phone "unreachable" in the PC's Phone Hub until the helper was started by hand, because the helper (a shell
 * process the PC starts over wireless debugging) does not survive a restart.
 *
 * Scheduled at boot (BootReceiver), and when the phone joins a Wi-Fi network without a helper (HelperKeeper). Runs once
 * the phone is on Wi-Fi: if no helper answers, it finds the paired PC (the saved address, else the network probe;
 * either way only a PC holding this phone's pairing gets past Link.connect) and asks it to re-arm, exactly as the
 * Re-arm button does (CastControl.rearm: wireless debugging on for the PC, which switches it off again). The PC not
 * there (asleep, another network): retried with a slowly growing back-off, so it comes back by itself once the PC is
 * reachable.
 */
public class RearmJob extends JobService {
    static final int JOB_ID = 4201;
    private static final String TAG = "GBOSCast";

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, RearmJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)      // the PC is on the Wi-Fi, not mobile data
                // Linear: after a night without the PC the next try is some 20 minutes away. Doubling made it hours.
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
                .build();
        int r = js.schedule(job);
        Log.i(TAG, "helper re-arm job " + (r == JobScheduler.RESULT_SUCCESS ? "scheduled" : "NOT scheduled"));
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean done;
            try {
                done = run();
            } catch (Throwable t) {
                Log.w(TAG, "re-arm job failed: " + t);
                done = false;
            }
            jobFinished(params, !done);
        }, "gb-rearm-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;        // stopped early (Wi-Fi gone): try again later
    }

    /** True when there is nothing more to do: the helper runs, or this phone is not set up for it. */
    private boolean run() {
        Context c = getApplicationContext();
        if (!Link.paired(c)) return true;
        if (!HelperKeeper.allowed(c)) {
            Log.i(TAG, "re-arm job: not allowed to switch wireless debugging on");
            return true;
        }
        if (CastControl.helper(c, "cast status") != null) {
            Log.i(TAG, "re-arm job: the helper is already running");
            return true;
        }
        String host = pairedPc(c);
        if (host == null) {
            Log.i(TAG, "re-arm job: no paired PC answered; retrying later");
            return false;
        }
        boolean armed = CastControl.rearm(c, host);
        Log.i(TAG, "re-arm job: " + (armed ? "helper started by " + host : "re-arm through " + host + " failed: " + CastControl.rearmReply));
        return armed || CastControl.rearmReply.startsWith(HelperKeeper.USB_DEBUGGING_OFF);
    }

    /** The paired PC's address if it answers (an authenticated status request, no side effects), else null. */
    private static String pairedPc(Context c) {
        String saved = CaptureService.host(c);
        if (answers(c, saved)) return saved;
        String[] hp = Discovery.probe(c);
        if (hp != null && !hp[0].equals(saved) && answers(c, hp[0])) {
            Discovery.save(c, hp[0], CaptureService.port(c));
            Log.i(TAG, "re-arm job: the PC moved: " + saved + " -> " + hp[0]);
            return hp[0];
        }
        return null;
    }

    private static boolean answers(Context c, String host) {
        if (host == null || host.isEmpty()) return false;
        String rep = MainActivity.askRearm(c, host, "CAST_STATUS", 5000);
        return rep.startsWith("SHELL_CAST") || rep.equals("NO_SHELL_CAST");
    }
}
