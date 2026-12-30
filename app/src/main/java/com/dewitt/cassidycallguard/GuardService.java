package com.dewitt.cassidycallguard;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.telecom.Call;
import android.telecom.CallScreeningService;

/**
 * Android's official call-screening hook. Runs only while Chris has
 * granted this app the Call Screening role (one system dialog).
 * Contacts + his lists + his rules + a downloaded community spam list
 * matched locally (incoming numbers are never sent anywhere).
 */
public class GuardService extends CallScreeningService {

    @Override
    public void onScreenCall(Call.Details details) {
        // Screening must never crash the app or block a call by
        // accident: any failure answers "allowed" and moves on.
        try {
            screenCall(details);
        } catch (Throwable t) {
            try {
                respondToCall(details, new CallResponse.Builder().build());
            } catch (Throwable ignored) {
            }
        }
    }

    private void screenCall(Call.Details details) {
        String number = "";
        Uri handle = details.getHandle();
        if (handle != null && "tel".equals(handle.getScheme())) {
            number = handle.getSchemeSpecificPart();
            if (number != null) number = Uri.decode(number);
        }
        if (number == null) number = "";
        String digits = Store.normalize(number);
        boolean isPrivate = digits.isEmpty();

        Store store = new Store(this);
        SharedPreferences p = Store.prefs(this);
        String verdict = "allowed";
        String reason = "rang normally";
        String contact = "";
        CallResponse.Builder b = new CallResponse.Builder();

        if (!isPrivate && store.inList("block", digits)) {
            verdict = "rejected";
            reason = "on your blocklist";
            reject(b, p);
        } else if (!isPrivate && store.inList("allow", digits)) {
            verdict = "allowed";
            reason = "on your allow list";
        } else if (!isPrivate && (contact = contactName(number)) != null) {
            verdict = "allowed";
            reason = "in your contacts";
        } else if (!isPrivate && SpamList.enabled(this)
                && SpamList.contains(this, digits)) {
            verdict = "rejected";
            reason = "known spam list";
            reject(b, p);
        } else if (!isPrivate && matchesPrefix(p, digits)) {
            verdict = "rejected";
            reason = "blocked area code / prefix";
            reject(b, p);
        } else if (isPrivate && Store.prefBool(this, Store.P_BLOCK_PRIVATE, false)) {
            verdict = "rejected";
            reason = "private / hidden number rule";
            reject(b, p);
        } else if (!isPrivate && Store.prefBool(this, Store.P_UNKNOWN_ON, false)) {
            reason = "unknown number rule";
            if (Store.prefBool(this, Store.P_UNKNOWN_REJECT, false)) {
                verdict = "rejected";
                reject(b, p);
            } else {
                verdict = "silenced";
                b.setSilenceCall(true);
            }
        }

        store.logCall(number, verdict, reason, contact == null ? "" : contact);
        try { store.close(); } catch (Throwable ignored) {}
        if (!"allowed".equals(verdict) && Store.prefBool(this, Store.P_NOTIFY, false)) {
            notifyBlocked(number, verdict, reason);
        }
        respondToCall(details, b.build());
    }

    private void reject(CallResponse.Builder b, SharedPreferences p) {
        b.setDisallowCall(true);
        b.setRejectCall(true);
        b.setSkipCallLog(false);
        b.setSkipNotification(Store.prefBool(this, Store.P_SKIP_NOTIF, true));
    }

    private boolean matchesPrefix(SharedPreferences p, String digits) {
        String raw = Store.prefString(this, Store.P_PREFIXES, "");
        if (raw == null || raw.trim().isEmpty()) return false;
        for (String part : raw.split(",")) {
            String prefix = Store.normalize(part.trim());
            if (!prefix.isEmpty() && digits.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Contact display name for a number, or null. Needs READ_CONTACTS. */
    private String contactName(String number) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        Uri uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
            // A lookup failure must never block a call: treat as unknown.
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private void notifyBlocked(String number, String verdict, String reason) {
        try {
            notifyBlockedInner(number, verdict, reason);
        } catch (Throwable ignored) {
        }
    }

    private void notifyBlockedInner(String number, String verdict, String reason) {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                "blocked", "Blocked calls", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "blocked")
                .setSmallIcon(android.R.drawable.sym_call_missed)
                .setContentTitle("Cassidy Call Guard " + verdict + " a call")
                .setContentText(Store.pretty(number) + " — " + reason)
                .setAutoCancel(true)
                .build();
        nm.notify((int) (System.currentTimeMillis() & 0xFFFF), n);
    }
}
