package com.dewitt.cassidycallguard;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/** On-device storage: block/allow lists, screened-call log, rule prefs. */
final class Store extends SQLiteOpenHelper {
    static final String PREFS = "rules";
    // Rule preference keys
    static final String P_BLOCK_PRIVATE = "block_private";
    static final String P_UNKNOWN_ON = "unknown_on";
    static final String P_UNKNOWN_REJECT = "unknown_reject"; // false = silence
    static final String P_PREFIXES = "prefixes"; // comma-separated digit prefixes
    static final String P_NOTIFY = "notify_blocked";
    static final String P_SKIP_NOTIF = "skip_notification";
    static final String P_SPAM_ON = "spam_list_on";
    static final String P_SPAM_UPDATED = "spam_list_updated"; // last new list downloaded
    static final String P_SPAM_CHECKED = "spam_list_checked"; // last successful check (200 or 304)
    static final String P_SPAM_COUNT = "spam_list_count";
    static final String P_SPAM_ETAG = "spam_list_etag";
    static final String P_SPAM_RESULT = "spam_list_result"; // last plain-language result line
    static final String P_SPAM_RESULT_AT = "spam_list_result_at";

    Store(Context ctx) {
        super(ctx.getApplicationContext(), "callguard.db", null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE lists (kind TEXT, number TEXT, raw TEXT, created INTEGER,"
                + " PRIMARY KEY(kind, number))");
        db.execSQL("CREATE TABLE log (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER,"
                + " number TEXT, verdict TEXT, reason TEXT, contact TEXT)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- Crash-proof preference reads (v1.2.2) ---
    // A value written by an older version with a different type makes
    // the typed getter throw ClassCastException. That must never crash
    // launch: fall back to the default instead.

    static boolean prefBool(Context ctx, String key, boolean def) {
        try {
            return prefs(ctx).getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    static int prefInt(Context ctx, String key, int def) {
        try {
            return prefs(ctx).getInt(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    static long prefLong(Context ctx, String key, long def) {
        try {
            return prefs(ctx).getLong(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    static String prefString(Context ctx, String key, String def) {
        try {
            String v = prefs(ctx).getString(key, def);
            return v == null ? def : v;
        } catch (Throwable t) {
            return def;
        }
    }

    /** Digits only; drop a leading US country code 1 on 11-digit numbers. */
    static String normalize(String raw) {
        if (raw == null) return "";
        String d = raw.replaceAll("[^0-9]", "");
        if (d.length() == 11 && d.startsWith("1")) d = d.substring(1);
        return d;
    }

    static String pretty(String number) {
        if (number == null || number.isEmpty()) return "Private / hidden number";
        String d = normalize(number);
        if (d.length() == 10) {
            return "(" + d.substring(0, 3) + ") " + d.substring(3, 6) + "-" + d.substring(6);
        }
        return number;
    }

    void addToList(String kind, String raw) {
        try {
            String n = normalize(raw);
            if (n.isEmpty()) return;
            SQLiteDatabase db = getWritableDatabase();
            // A number lives on one list at a time: latest choice wins.
            db.delete("lists", "number=?", new String[]{n});
            ContentValues v = new ContentValues();
            v.put("kind", kind);
            v.put("number", n);
            v.put("raw", raw);
            v.put("created", System.currentTimeMillis());
            db.insert("lists", null, v);
        } catch (Throwable ignored) {
            // Storage trouble must never crash the UI or a call.
        }
    }

    void removeFromList(String kind, String number) {
        try {
            getWritableDatabase().delete("lists", "kind=? AND number=?",
                    new String[]{kind, normalize(number)});
        } catch (Throwable ignored) {
        }
    }

    boolean inList(String kind, String number) {
        try (Cursor c = getReadableDatabase().query("lists", new String[]{"number"},
                "kind=? AND number=?", new String[]{kind, normalize(number)},
                null, null, null)) {
            return c.moveToFirst();
        } catch (Throwable t) {
            return false;
        }
    }

    List<String> listNumbers(String kind) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("lists", new String[]{"number"},
                "kind=?", new String[]{kind}, null, null, "created DESC")) {
            while (c.moveToNext()) {
                String n = c.getString(0);
                if (n != null) out.add(n);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    void logCall(String number, String verdict, String reason, String contact) {
        try {
            ContentValues v = new ContentValues();
            v.put("ts", System.currentTimeMillis());
            v.put("number", number == null ? "" : number);
            v.put("verdict", verdict == null ? "" : verdict);
            v.put("reason", reason == null ? "" : reason);
            v.put("contact", contact == null ? "" : contact);
            getWritableDatabase().insert("log", null, v);
        } catch (Throwable ignored) {
        }
    }

    static final class Entry {
        long ts;
        String number, verdict, reason, contact;
    }

    List<Entry> recentLog(int limit) {
        List<Entry> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("log",
                new String[]{"ts", "number", "verdict", "reason", "contact"},
                null, null, null, null, "ts DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                Entry e = new Entry();
                e.ts = c.getLong(0);
                e.number = c.getString(1);
                e.verdict = c.getString(2);
                e.reason = c.getString(3);
                e.contact = c.getString(4);
                out.add(e);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** [allowed, silenced, rejected] since the given time. */
    int[] countsSince(long since) {
        int[] counts = new int[3];
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT verdict, COUNT(*) FROM log WHERE ts>=? GROUP BY verdict",
                new String[]{String.valueOf(since)})) {
            while (c.moveToNext()) {
                String v = c.getString(0);
                int n = c.getInt(1);
                if ("allowed".equals(v)) counts[0] = n;
                else if ("silenced".equals(v)) counts[1] = n;
                else if ("rejected".equals(v)) counts[2] = n;
            }
        } catch (Throwable ignored) {
        }
        return counts;
    }
}
