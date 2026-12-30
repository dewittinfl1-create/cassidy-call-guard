package com.dewitt.cassidycallguard;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * Background daily spam-list refresh (v1.2). Scheduled by
 * SpamList.ensureScheduled as a periodic, persisted JobScheduler job,
 * so the list stays fresh even if Chris never opens the app, and it
 * survives restarting the phone. If the "Check online spam list"
 * toggle is off, the job does nothing (and is cancelled anyway).
 *
 * v1.2.2: fully guarded — a background job must never crash the app
 * ("keeps stopping"), whatever state it finds.
 */
public class SpamUpdateJob extends JobService {

    @Override
    public boolean onStartJob(JobParameters params) {
        try {
            if (!SpamList.enabled(this)) {
                jobFinished(params, false);
                return false;
            }
            // refresh() works on its own background thread and always
            // calls back exactly once (updated / up to date / failed /
            // busy), even on internal failure.
            SpamList.refresh(this, (outcome, message) -> {
                try {
                    jobFinished(params, false);
                } catch (Throwable ignored) {
                }
            });
            return true; // work is ongoing off the main thread
        } catch (Throwable t) {
            try {
                jobFinished(params, false);
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        // System stopped us early (network lost, etc.): ask to be
        // rescheduled rather than silently skipping a day.
        return true;
    }
}
