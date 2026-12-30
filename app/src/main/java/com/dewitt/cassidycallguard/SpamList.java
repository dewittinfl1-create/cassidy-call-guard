package com.dewitt.cassidycallguard;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Online community spam-number lists, privacy-first: the app DOWNLOADS
 * the lists and matches incoming calls LOCALLY. An incoming number is
 * never sent to any server.
 *
 * Sources (verified by actual fetch Dec 30, 2026; see BUILD-v1.2.md):
 *  1. MalwareWorld suspiciousPhones.txt — MIT-licensed aggregation of
 *     500+ public blacklists, regenerated daily, ~91.8k NANP numbers.
 *  2. FCC Consumer Complaints "Unwanted Calls" open data
 *     (opendata.fcc.gov, dataset vakf-fz8e) — numbers reported to the
 *     FCC 2+ times in the last 90 days, ~1.6k numbers, official data.
 * Each source downloads/parses independently into its own file; one
 * source failing never wipes the other or the merged list. Screening
 * checks the union, deduped.
 *
 * v1.2: truly automatic updates — a periodic, persisted JobScheduler
 * job refreshes all sources about once a day in the background, even
 * if the app is never opened, and survives restarting the phone.
 * Every attempt records a plain-language result line so Chris can
 * always see what happened and when. Toggle OFF = no downloads at all.
 */
final class SpamList {
    private static final int MAX_NUMBERS = 250_000;
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final long AUTO_REFRESH_MS = 24L * 3600 * 1000;
    private static final int JOB_ID = 4201;

    // Refresh outcomes, so the UI can show exactly what happened.
    static final int OUT_UPDATED = 1;    // new list(s) downloaded
    static final int OUT_UP_TO_DATE = 2; // server(s) said "unchanged"
    static final int OUT_FAILED = 3;     // every source failed; last good kept
    static final int OUT_BUSY = 4;       // a refresh is already running
    static final int OUT_OFF = 5;        // toggle off: downloads disabled
    static final int OUT_PARTIAL = 6;    // some sources updated, some failed

    interface Callback {
        void done(int outcome, String message);
    }

    /** One downloadable spam source. */
    static final class Source {
        final String id;
        final String name;
        final int minSane; // sanity gate: fewer numbers = broken download

        Source(String id, String name, int minSane) {
            this.id = id;
            this.name = name;
            this.minSane = minSane;
        }

        String fileName() {
            return "spamlist_" + id + ".txt";
        }

        String pref(String suffix) {
            return "spam_src_" + id + "_" + suffix;
        }
    }

    static final Source[] SOURCES = {
            new Source("malwareworld", "MalwareWorld community list", 1_000),
            new Source("fcc", "FCC unwanted-call reports", 100),
    };

    /** Per-source status for the UI. */
    static final class SourceInfo {
        String name;
        int count;
        long updated;
        long checked;
    }

    private static Set<String> cache;
    private static long cacheStamp = -1;
    private static volatile boolean refreshing;

    private SpamList() {
    }

    static boolean enabled(Context ctx) {
        return Store.prefBool(ctx, Store.P_SPAM_ON, true);
    }

    /** Merged (union, deduped) number count across all sources. */
    static int count(Context ctx) {
        migrate(ctx);
        return Store.prefInt(ctx, Store.P_SPAM_COUNT, 0);
    }

    /** When any source last downloaded a new list (0 = never). */
    static long updatedAt(Context ctx) {
        migrate(ctx);
        long max = 0;
        for (Source s : SOURCES) max = Math.max(max, sourceUpdated(ctx, s));
        return max;
    }

    /** When we last successfully checked any source (0 = never). */
    static long checkedAt(Context ctx) {
        migrate(ctx);
        long max = Math.max(Store.prefLong(ctx, Store.P_SPAM_CHECKED, 0),
                Store.prefLong(ctx, Store.P_SPAM_UPDATED, 0)); // v1.1 migration
        for (Source s : SOURCES) {
            max = Math.max(max, Store.prefLong(ctx, s.pref("checked"), 0));
            max = Math.max(max, Store.prefLong(ctx, s.pref("updated"), 0));
        }
        return max;
    }

    static int sourceCount(Context ctx, Source s) {
        migrate(ctx);
        return Store.prefInt(ctx, s.pref("count"), 0);
    }

    static long sourceUpdated(Context ctx, Source s) {
        return Store.prefLong(ctx, s.pref("updated"), 0);
    }

    static SourceInfo[] sourceInfos(Context ctx) {
        migrate(ctx);
        SourceInfo[] out = new SourceInfo[SOURCES.length];
        for (int i = 0; i < SOURCES.length; i++) {
            SourceInfo info = new SourceInfo();
            info.name = SOURCES[i].name;
            info.count = Store.prefInt(ctx, SOURCES[i].pref("count"), 0);
            info.updated = Store.prefLong(ctx, SOURCES[i].pref("updated"), 0);
            info.checked = Store.prefLong(ctx, SOURCES[i].pref("checked"), 0);
            out[i] = info;
        }
        return out;
    }

    /** Last plain-language result line ("" = no attempt yet). */
    static String resultMessage(Context ctx) {
        return Store.prefString(ctx, Store.P_SPAM_RESULT, "");
    }

    static long resultAt(Context ctx) {
        return Store.prefLong(ctx, Store.P_SPAM_RESULT_AT, 0);
    }

    static void recordResult(Context ctx, String message) {
        try {
            Store.prefs(ctx).edit()
                    .putString(Store.P_SPAM_RESULT, message)
                    .putLong(Store.P_SPAM_RESULT_AT, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * v1.1 -> v1.2 migration: the single spamlist.txt was MalwareWorld's;
     * move it to that source's file and seed its per-source prefs from
     * the old global ones. Runs once.
     */
    private static synchronized void migrate(Context ctx) {
        // Migration trouble must never crash launch or a call: worst
        // case the list simply reads as "not downloaded yet".
        try {
            SharedPreferences p = Store.prefs(ctx);
            if (Store.prefBool(ctx, "spam_migrated_v12", false)) return;
            File legacy = new File(ctx.getFilesDir(), "spamlist.txt");
            File dest = new File(ctx.getFilesDir(), SOURCES[0].fileName());
            if (legacy.exists() && !dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                legacy.renameTo(dest);
            }
            SharedPreferences.Editor e = p.edit();
            if (!p.contains(SOURCES[0].pref("count"))) {
                e.putInt(SOURCES[0].pref("count"),
                        Store.prefInt(ctx, Store.P_SPAM_COUNT, 0));
                e.putLong(SOURCES[0].pref("updated"),
                        Store.prefLong(ctx, Store.P_SPAM_UPDATED, 0));
                e.putLong(SOURCES[0].pref("checked"),
                        Store.prefLong(ctx, Store.P_SPAM_UPDATED, 0));
                e.putString(SOURCES[0].pref("etag"),
                        Store.prefString(ctx, Store.P_SPAM_ETAG, ""));
            }
            e.putBoolean("spam_migrated_v12", true).apply();
        } catch (Throwable ignored) {
        }
    }

    // --- Automatic daily background refresh (JobScheduler) ---

    /**
     * Make sure the daily background job is scheduled (toggle on) or
     * cancelled (toggle off). Persisted, so it survives reboot — that
     * is what RECEIVE_BOOT_COMPLETED is for. Safe to call often.
     */
    static void ensureScheduled(Context ctx) {
        // Arming the background job is non-essential init: any failure
        // here (scheduler quotas, OEM quirks) must never crash launch.
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js == null) return;
            if (!enabled(ctx)) {
                js.cancel(JOB_ID);
                return;
            }
            if (js.getPendingJob(JOB_ID) != null) return; // already armed
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, SpamUpdateJob.class))
                    .setPeriodic(TimeUnit.HOURS.toMillis(24),
                            TimeUnit.HOURS.toMillis(6))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
        } catch (Throwable ignored) {
        }
    }

    static void cancelScheduled(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignored) {
        }
    }

    static boolean autoScheduled(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            return js != null && js.getPendingJob(JOB_ID) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** True if the 10-digit number is on any downloaded spam list. */
    static synchronized boolean contains(Context ctx, String digits) {
        try {
            return containsInner(ctx, digits);
        } catch (Throwable t) {
            return false; // a list problem must never block or crash a call
        }
    }

    private static boolean containsInner(Context ctx, String digits) {
        if (digits == null || digits.length() != 10) return false;
        migrate(ctx);
        long stamp = 0;
        boolean any = false;
        for (Source s : SOURCES) {
            File f = new File(ctx.getFilesDir(), s.fileName());
            if (f.exists()) {
                any = true;
                stamp += f.lastModified() + f.length();
            }
        }
        if (!any) return false;
        if (cache == null || stamp != cacheStamp) {
            Set<String> loaded = new HashSet<>();
            for (Source s : SOURCES) {
                File f = new File(ctx.getFilesDir(), s.fileName());
                if (!f.exists()) continue;
                try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) loaded.add(line);
                    }
                } catch (Exception ignored) {
                    // unreadable source file: skip it, never block on error
                }
            }
            cache = loaded;
            cacheStamp = stamp;
        }
        return cache.contains(digits);
    }

    /**
     * Catch-up refresh when the app is opened, if the last successful
     * check is over a day old (the background job normally beats us to
     * it; this covers delayed jobs). No-op if fresh or toggle off.
     */
    static void maybeAutoRefresh(Context ctx, Callback cb) {
        try {
            if (!enabled(ctx)) return;
            long last = checkedAt(ctx);
            if (last > 0 && System.currentTimeMillis() - last < AUTO_REFRESH_MS) return;
            refresh(ctx, cb);
        } catch (Throwable ignored) {
            // Catch-up is best-effort; launch must go on regardless.
        }
    }

    /**
     * Refresh every source on a background thread. Each source is
     * independent: one failing never wipes the others or the merged
     * list. Always calls back exactly once and records the result line
     * (except BUSY, which leaves the previous result standing).
     */
    static void refresh(Context ctx, Callback cb) {
        final Context app = ctx.getApplicationContext();
        migrate(app);
        if (!enabled(app)) {
            String message = "⚠️ Downloads are off — turn on "
                    + "\"Check online spam list\" above first.";
            recordResult(app, message);
            safeCallback(cb, OUT_OFF, message);
            return;
        }
        if (refreshing) {
            safeCallback(cb, OUT_BUSY, "Updating… please wait");
            return;
        }
        refreshing = true;
        // An uncaught exception on ANY thread kills the whole app
        // ("keeps stopping"), so the worker body catches Throwable,
        // always resets the flag, and always calls back exactly once.
        new Thread(() -> {
            int outcome = OUT_FAILED;
            String message;
            try {
                int updated = 0, upToDate = 0;
                List<String> failed = new ArrayList<>();
                Exception lastError = null;
                for (Source s : SOURCES) {
                    try {
                        int o = downloadSource(app, s);
                        if (o == OUT_UPDATED) updated++;
                        else upToDate++;
                    } catch (Throwable e) {
                        failed.add(s.name);
                        if (e instanceof Exception) lastError = (Exception) e;
                    }
                }
                int merged = recomputeMerged(app);
                int okSources = updated + upToDate;
                if (okSources == SOURCES.length && updated > 0) {
                    outcome = OUT_UPDATED;
                    message = "✅ Updated — " + SOURCES.length + " sources, "
                            + String.format(Locale.US, "%,d", merged) + " numbers";
                } else if (okSources == SOURCES.length) {
                    outcome = OUT_UP_TO_DATE;
                    message = "✅ Already up to date — checked "
                            + SOURCES.length + " sources";
                } else if (okSources > 0) {
                    outcome = OUT_PARTIAL;
                    message = "⚠️ Updated " + okSources + " of " + SOURCES.length
                            + " sources — "
                            + String.format(Locale.US, "%,d", merged)
                            + " numbers (" + String.join(", ", failed)
                            + " couldn't be reached; keeping its last list)";
                } else {
                    outcome = OUT_FAILED;
                    message = failureMessage(app, lastError);
                }
            } catch (Throwable t) {
                outcome = OUT_FAILED;
                try {
                    message = failureMessage(app, null);
                } catch (Throwable t2) {
                    message = "⚠️ Couldn't update — keeping the last list.";
                }
            } finally {
                refreshing = false;
            }
            recordResult(app, message);
            safeCallback(cb, outcome, message);
        }, "spamlist-refresh").start();
    }

    private static void safeCallback(Callback cb, int outcome, String message) {
        if (cb == null) return;
        try {
            cb.done(outcome, message);
        } catch (Throwable ignored) {
            // A UI callback failure must never take the app down.
        }
    }

    /** Union size across source files; stored as the merged count. */
    private static int recomputeMerged(Context ctx) {
        Set<String> union = new HashSet<>();
        for (Source s : SOURCES) {
            File f = new File(ctx.getFilesDir(), s.fileName());
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) union.add(line);
                }
            } catch (Exception ignored) {
            }
        }
        synchronized (SpamList.class) {
            cache = null;
            cacheStamp = -1;
        }
        try {
            Store.prefs(ctx).edit()
                    .putInt(Store.P_SPAM_COUNT, union.size())
                    .apply();
        } catch (Throwable ignored) {
        }
        return union.size();
    }

    private static String failureMessage(Context ctx, Exception e) {
        boolean noConnection = e instanceof UnknownHostException
                || e instanceof SocketTimeoutException
                || e instanceof ConnectException;
        StringBuilder sb = new StringBuilder("⚠️ Couldn't update");
        if (noConnection) sb.append(" (no connection?)");
        sb.append(" — ");
        int n = count(ctx);
        long updated = updatedAt(ctx);
        if (n > 0 && updated > 0) {
            sb.append("still using the list from ")
                    .append(new SimpleDateFormat("MMM d", Locale.US)
                            .format(new Date(updated)))
                    .append(" (")
                    .append(String.format(Locale.US, "%,d", n))
                    .append(" numbers).");
        } else {
            sb.append("no list downloaded yet. Check your connection "
                    + "and tap Update again.");
        }
        return sb.toString();
    }

    /**
     * Download one source into its own file (atomic swap, sanity gate).
     * Returns OUT_UPDATED or OUT_UP_TO_DATE; throws on failure, leaving
     * that source's previous file untouched.
     */
    private static int downloadSource(Context ctx, Source s) throws Exception {
        if ("fcc".equals(s.id)) return downloadFcc(ctx, s);
        return downloadMalwareWorld(ctx, s);
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        conn.setRequestProperty("User-Agent", "CassidyCallGuard/1.2 (Android)");
        return conn;
    }

    private static int downloadMalwareWorld(Context ctx, Source s) throws Exception {
        SharedPreferences p = Store.prefs(ctx);
        HttpURLConnection conn = open("https://malwareworld.com/data/suspiciousPhones.txt");
        String etag = Store.prefString(ctx, s.pref("etag"), "");
        if (etag != null && !etag.isEmpty() && sourceCount(ctx, s) > 0) {
            conn.setRequestProperty("If-None-Match", etag);
        }
        int code = conn.getResponseCode();
        if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
            conn.disconnect();
            p.edit().putLong(s.pref("checked"), System.currentTimeMillis()).apply();
            return OUT_UP_TO_DATE;
        }
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new java.io.IOException("HTTP " + code);
        }
        String newEtag = conn.getHeaderField("ETag");
        Set<String> numbers = new HashSet<>();
        long bytes = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                bytes += line.length() + 1;
                if (bytes > MAX_BYTES) break;
                String n = normalizeListed(line);
                if (n != null) numbers.add(n);
                if (numbers.size() >= MAX_NUMBERS) break;
            }
        } finally {
            conn.disconnect();
        }
        saveSource(ctx, s, numbers, newEtag);
        return OUT_UPDATED;
    }

    /**
     * FCC unwanted-call reports: numbers reported 2+ times in the last
     * 90 days, aggregated server-side by Socrata SoQL. The query is
     * about complaint data only — no caller number is ever sent.
     */
    private static int downloadFcc(Context ctx, Source s) throws Exception {
        Calendar since = Calendar.getInstance();
        since.add(Calendar.DAY_OF_YEAR, -90);
        String sinceStr = new SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(since.getTime()) + "T00:00:00";
        String url = "https://opendata.fcc.gov/resource/vakf-fz8e.json"
                + "?$select=" + enc("caller_id_number,count(*) as reports")
                + "&$where=" + enc("issue_date > '" + sinceStr
                        + "' AND caller_id_number IS NOT NULL")
                + "&$group=caller_id_number"
                + "&$having=" + enc("count(*) > 1")
                + "&$limit=50000";
        HttpURLConnection conn = open(url);
        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new java.io.IOException("HTTP " + code);
        }
        String body;
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            long total = 0;
            while ((read = in.read(chunk)) != -1) {
                total += read;
                if (total > MAX_BYTES) break;
                buf.write(chunk, 0, read);
            }
            body = buf.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
        JSONArray rows = new JSONArray(body);
        Set<String> numbers = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String n = normalizeListed(row.optString("caller_id_number", ""));
            if (n != null) numbers.add(n);
            if (numbers.size() >= MAX_NUMBERS) break;
        }
        saveSource(ctx, s, numbers, null);
        return OUT_UPDATED;
    }

    private static String enc(String value) throws Exception {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    /** Sanity-gate, atomic swap, and per-source stamps. */
    private static void saveSource(Context ctx, Source s,
                                   Set<String> numbers, String etag) throws Exception {
        if (numbers.size() < s.minSane) {
            throw new java.io.IOException(
                    s.id + " list too small: " + numbers.size());
        }
        File tmp = new File(ctx.getFilesDir(), s.fileName() + ".tmp");
        try (BufferedWriter w = new BufferedWriter(new FileWriter(tmp))) {
            for (String n : numbers) {
                w.write(n);
                w.newLine();
            }
        }
        File dest = new File(ctx.getFilesDir(), s.fileName());
        if (!tmp.renameTo(dest)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("could not save " + s.id + " list");
        }
        long now = System.currentTimeMillis();
        SharedPreferences.Editor e = Store.prefs(ctx).edit()
                .putInt(s.pref("count"), numbers.size())
                .putLong(s.pref("updated"), now)
                .putLong(s.pref("checked"), now);
        if (etag != null) e.putString(s.pref("etag"), etag);
        e.apply();
    }

    /** "+12025550123" / "202-555-0123" -> "2025550123"; null if not NANP. */
    static String normalizeListed(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("[^0-9]", "");
        if (d.length() == 11 && d.startsWith("1")) d = d.substring(1);
        if (d.length() != 10) return null;
        char area = d.charAt(0);
        char exch = d.charAt(3);
        if (area < '2' || area > '9' || exch < '2' || exch > '9') return null;
        return d;
    }
}
