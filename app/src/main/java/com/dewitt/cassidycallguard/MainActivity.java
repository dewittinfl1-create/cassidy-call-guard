package com.dewitt.cassidycallguard;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.role.RoleManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_ROLE = 1;
    private static final int REQ_CONTACTS = 2;
    private static final int REQ_NOTIFY = 3;

    private LinearLayout root;
    private Store store;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new Store(this);
        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        setContentView(scroll);
        try {
            Ui.applyInsets(this);
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        safeRender();
        // Arm the daily background auto-update job (or cancel it if the
        // toggle is off), then catch up now if the list is stale.
        // Non-essential init: a failure here must never crash launch.
        try {
            SpamList.ensureScheduled(this);
            SpamList.maybeAutoRefresh(this, (outcome, message) -> {
                if (outcome != SpamList.OUT_BUSY) {
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) safeRender();
                    });
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** render() with a last-resort guard: never crash on open. */
    private void safeRender() {
        try {
            render();
        } catch (Throwable t) {
            try {
                root.removeAllViews();
                add(Ui.title(this, "🛡️ Cassidy Call Guard"), 0);
                add(Ui.body(this, "Cassidy hit a snag drawing this screen, "
                        + "but call screening itself is unaffected. "
                        + "Close and reopen the app; if it keeps happening, "
                        + "tell Cassidy and she will fix it."), 8);
                Button retry = Ui.primary(this, "Try again");
                retry.setOnClickListener(v -> safeRender());
                add(retry, 12);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Run one screen section; a bad section degrades, never crashes. */
    private void section(Runnable r) {
        try {
            r.run();
        } catch (Throwable ignored) {
        }
    }

    private boolean roleHeld() {
        try {
            RoleManager rm = getSystemService(RoleManager.class);
            return rm != null && rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)
                    && rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasPerm(String perm) {
        try {
            return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void add(android.view.View v, int topDp) {
        root.addView(v, Ui.matchWrap(this, topDp));
    }

    private void render() {
        root.removeAllViews();
        SharedPreferences p = Store.prefs(this);

        add(Ui.title(this, "🛡️ Cassidy Call Guard"), 0);
        add(Ui.body(this, "Cassidy screens your calls before they ring. "
                + "Your contacts always get through. Numbers on your blocklist "
                + "never ring. Everything else follows the rules you set below.\n\n"
                + "She also checks a downloaded community spam list — the list "
                + "comes to your phone and matching happens on your phone. "
                + "Whoever calls you, their number is never sent anywhere."), 8);

        // --- Setup ---
        add(Ui.heading(this, "Setup"), 20);
        boolean held = roleHeld();
        add(Ui.body(this, held
                ? "✅ Call screening is ON. Cassidy is guarding your calls."
                : "⚠️ Call screening is OFF. Tap the button and approve Android's "
                        + "one dialog — that is the only setup."), 4);
        Button roleBtn = Ui.primary(this, held
                ? "Call screening is on" : "Turn on call screening");
        roleBtn.setEnabled(!held);
        roleBtn.setOnClickListener(v -> {
            RoleManager rm = getSystemService(RoleManager.class);
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
                startActivityForResult(
                        rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING),
                        REQ_ROLE);
            } else {
                Ui.toast(this, "This phone does not offer the call-screening role.");
            }
        });
        add(roleBtn, 10);

        boolean contacts = hasPerm(Manifest.permission.READ_CONTACTS);
        add(Ui.body(this, contacts
                ? "✅ Contacts access is on — people in your contacts always ring."
                : "Contacts access is off. Without it Cassidy cannot tell your "
                        + "people from strangers, so the unknown-number rule would "
                        + "treat everyone as unknown. Your blocklist still works."), 14);
        if (!contacts) {
            Button cBtn = Ui.secondary(this, "Allow contacts access");
            cBtn.setOnClickListener(v -> requestPermissions(
                    new String[]{Manifest.permission.READ_CONTACTS}, REQ_CONTACTS));
            add(cBtn, 8);
        }

        // --- Counts ---
        section(() -> {
            long weekAgo = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
            int[] c = store.countsSince(weekAgo);
            add(Ui.heading(this, "Last 7 days"), 22);
            add(Ui.body(this, "✅ Allowed: " + c[0] + "    🔇 Silenced: " + c[1]
                    + "    🚫 Rejected: " + c[2]), 4);
        });

        // --- Rules ---
        add(Ui.heading(this, "Rules"), 22);
        add(switchRow("Block private / hidden numbers",
                Store.P_BLOCK_PRIVATE, false), 6);
        add(switchRow("Screen unknown numbers (not in contacts)",
                Store.P_UNKNOWN_ON, false), 6);

        add(Ui.body(this, "When an unknown number calls:"), 12);
        RadioGroup rg = new RadioGroup(this);
        RadioButton silence = new RadioButton(this);
        silence.setText("🔇 Silence it (rings silently, still in call log)");
        silence.setTextColor(Ui.TEXT);
        silence.setTextSize(16);
        RadioButton reject = new RadioButton(this);
        reject.setText("🚫 Reject it (call never rings)");
        reject.setTextColor(Ui.TEXT);
        reject.setTextSize(16);
        rg.addView(silence);
        rg.addView(reject);
        boolean rejectUnknown = Store.prefBool(this, Store.P_UNKNOWN_REJECT, false);
        rg.check(rejectUnknown ? reject.getId() : silence.getId());
        rg.setOnCheckedChangeListener((g, id) -> p.edit()
                .putBoolean(Store.P_UNKNOWN_REJECT, id == reject.getId()).apply());
        add(rg, 4);

        add(switchRow("Tell me when a call is blocked (notification)",
                Store.P_NOTIFY, false), 12);
        add(switchRow("Hide Android's missed-call notice for rejected calls",
                Store.P_SKIP_NOTIF, true), 6);

        // --- Online spam list ---
        section(() -> {
        add(Ui.heading(this, "🌐 Online spam list"), 22);
        add(Ui.body(this, "Cassidy downloads known spam and robocall numbers "
                + "from two sources — the MalwareWorld community list (built "
                + "from 500+ public blacklists, refreshed daily) and the FCC's "
                + "own unwanted-call reports — merges them, and checks every "
                + "caller right here on your phone. Your contacts and allow "
                + "list always win. Incoming numbers are never sent to any server."), 4);
        add(switchRow("Check online spam list", Store.P_SPAM_ON, true), 6);
        boolean spamOn = SpamList.enabled(this);
        int spamCount = SpamList.count(this);
        long spamChecked = SpamList.checkedAt(this);
        SimpleDateFormat stampFmt =
                new SimpleDateFormat("MMM d, h:mm a", Locale.US);
        StringBuilder spamStatus = new StringBuilder();
        if (spamCount > 0) {
            spamStatus.append("📋 ")
                    .append(String.format(Locale.US, "%,d", spamCount))
                    .append(" known spam numbers on guard (merged from ")
                    .append(SpamList.SOURCES.length).append(" sources)");
            for (SpamList.SourceInfo info : SpamList.sourceInfos(this)) {
                spamStatus.append("\n• ").append(info.name).append(" — ");
                if (info.count > 0) {
                    spamStatus.append(String.format(Locale.US, "%,d", info.count))
                            .append(" numbers · updated ")
                            .append(stampFmt.format(new Date(info.updated)));
                } else {
                    spamStatus.append("not downloaded yet");
                }
            }
            if (spamChecked > 0) {
                spamStatus.append("\nLast checked ")
                        .append(stampFmt.format(new Date(spamChecked)));
            }
        } else {
            spamStatus.append("📋 Not downloaded yet — tap Update and Cassidy will fetch it.");
        }
        add(Ui.body(this, spamStatus.toString()), 4);
        add(Ui.body(this, spamOn
                ? "🔄 Auto-update is ON — Cassidy refreshes the list about "
                        + "once a day in the background, even if you never open "
                        + "the app, and it survives restarting your phone."
                : "🔄 Auto-update is OFF — turn on \"Check online spam list\" "
                        + "and Cassidy will refresh it about once a day by herself."), 4);
        Button spamBtn = Ui.secondary(this, "⬇ Update spam list now");
        spamBtn.setOnClickListener(v -> {
            if (!SpamList.enabled(this)) {
                SpamList.recordResult(this, "⚠️ Downloads are off — turn on "
                        + "\"Check online spam list\" above first.");
                safeRender();
                return;
            }
            spamBtn.setEnabled(false);
            spamBtn.setText("Updating… please wait");
            SpamList.refresh(this, (outcome, message) -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Ui.toast(this, message);
                safeRender();
            }));
        });
        add(spamBtn, 8);
        String spamResult = SpamList.resultMessage(this);
        long spamResultAt = SpamList.resultAt(this);
        if (spamResult != null && !spamResult.isEmpty()) {
            String when = spamResultAt > 0
                    && System.currentTimeMillis() - spamResultAt < 90_000
                    ? "just now"
                    : stampFmt.format(new Date(spamResultAt));
            add(Ui.body(this, spamResult + " (" + when + ")"), 6);
        }
        });

        // --- Prefixes ---
        section(() -> {
        add(Ui.heading(this, "Blocked area codes / prefixes"), 22);
        String prefixes = Store.prefString(this, Store.P_PREFIXES, "");
        add(Ui.body(this, prefixes == null || prefixes.trim().isEmpty()
                ? "None yet. Add an area code (like 800) or a longer prefix "
                        + "(like 954555) and every number starting with it is rejected. "
                        + "Contacts and your allow list still get through."
                : "Rejecting numbers starting with: " + prefixes), 4);
        Button prefixBtn = Ui.secondary(this, "Edit blocked prefixes");
        prefixBtn.setOnClickListener(v -> editPrefixes());
        add(prefixBtn, 8);

        // --- Blocklist / allow list ---
        add(Ui.heading(this, "🚫 Your blocklist"), 22);
        List<String> blocked = store.listNumbers("block");
        if (blocked.isEmpty()) {
            add(Ui.body(this, "Empty. Add a number below, or tap any call in the "
                    + "log and choose \"Block this number\"."), 4);
        }
        for (String n : blocked) add(listRow(n, "block"), 6);
        Button addBlock = Ui.secondary(this, "➕ Block a number");
        addBlock.setOnClickListener(v -> addNumberDialog("block"));
        add(addBlock, 10);

        add(Ui.heading(this, "✅ Your allow list"), 22);
        List<String> allowed = store.listNumbers("allow");
        if (allowed.isEmpty()) {
            add(Ui.body(this, "Empty. Allowed numbers always ring, even if a "
                    + "rule would stop them — good for doctors, schools, and "
                    + "delivery numbers not in your contacts."), 4);
        }
        for (String n : allowed) add(listRow(n, "allow"), 6);
        Button addAllow = Ui.secondary(this, "➕ Allow a number");
        addAllow.setOnClickListener(v -> addNumberDialog("allow"));
        add(addAllow, 10);

        // --- Log ---
        add(Ui.heading(this, "Screened calls"), 22);
        List<Store.Entry> log = store.recentLog(100);
        if (log.isEmpty()) {
            add(Ui.body(this, "No calls screened yet. Once screening is on, "
                    + "every call Cassidy checks shows up here with her verdict."), 4);
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d, h:mm a", Locale.US);
        for (Store.Entry e : log) {
            String icon = "allowed".equals(e.verdict) ? "✅"
                    : "silenced".equals(e.verdict) ? "🔇" : "🚫";
            String who = e.contact != null && !e.contact.isEmpty()
                    ? e.contact + " · " + Store.pretty(e.number)
                    : Store.pretty(e.number);
            LinearLayout row = Ui.row(this, icon + " " + who,
                    fmt.format(new Date(e.ts)) + " · " + e.verdict + " · " + e.reason);
            row.setOnClickListener(v -> entryDialog(e));
            add(row, 6);
        }
        });
        add(Ui.body(this, "\nCassidy Call Guard v1.2.2 · spam list auto-updates daily, checked on-device"), 16);
    }

    private Switch switchRow(String label, String key, boolean def) {
        SharedPreferences p = Store.prefs(this);
        Switch s = new Switch(this);
        s.setText(label);
        s.setTextColor(Ui.TEXT);
        s.setTextSize(16);
        s.setChecked(Store.prefBool(this, key, def));
        s.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        s.setOnCheckedChangeListener((v, checked) -> {
            try {
                p.edit().putBoolean(key, checked).apply();
                if (checked && Store.P_NOTIFY.equals(key)
                        && !hasPerm(Manifest.permission.POST_NOTIFICATIONS)) {
                    requestPermissions(
                            new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
                }
                if (Store.P_SPAM_ON.equals(key)) {
                    if (checked) {
                        // Arm the daily background job + fetch right away,
                        // with visible feedback.
                        SpamList.ensureScheduled(this);
                        SpamList.refresh(this, (outcome, message) -> runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            Ui.toast(this, message);
                            safeRender();
                        }));
                    } else {
                        // Toggle off = no downloads at all, background included.
                        SpamList.cancelScheduled(this);
                        safeRender();
                    }
                }
            } catch (Throwable ignored) {
            }
        });
        return s;
    }

    private LinearLayout listRow(String number, String kind) {
        LinearLayout row = Ui.row(this, Store.pretty(number),
                "block".equals(kind) ? "Never rings · tap to remove"
                        : "Always rings · tap to remove");
        row.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(Store.pretty(number))
                .setMessage("Remove this number from your "
                        + ("block".equals(kind) ? "blocklist" : "allow list") + "?")
                .setPositiveButton("Remove", (d, w) -> {
                    store.removeFromList(kind, number);
                    safeRender();
                })
                .setNegativeButton("Keep", null)
                .show());
        return row;
    }

    private void addNumberDialog(String kind) {
        EditText input = new EditText(this);
        input.setHint("Phone number");
        input.setInputType(InputType.TYPE_CLASS_PHONE);
        new AlertDialog.Builder(this)
                .setTitle("block".equals(kind) ? "Block a number" : "Allow a number")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (Store.normalize(raw).length() < 7) {
                        Ui.toast(this, "That does not look like a full number.");
                        return;
                    }
                    store.addToList(kind, raw);
                    Ui.toast(this, Store.pretty(raw) + ("block".equals(kind)
                            ? " will never ring." : " will always ring."));
                    safeRender();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void editPrefixes() {
        SharedPreferences p = Store.prefs(this);
        EditText input = new EditText(this);
        input.setHint("e.g. 800, 888, 954555");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setText(Store.prefString(this, Store.P_PREFIXES, ""));
        new AlertDialog.Builder(this)
                .setTitle("Blocked area codes / prefixes")
                .setMessage("Separate with commas. Every number starting with "
                        + "one of these is rejected. Leave empty for none.")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    p.edit().putString(Store.P_PREFIXES,
                            input.getText().toString().trim()).apply();
                    safeRender();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void entryDialog(Store.Entry e) {
        if (e.number == null || Store.normalize(e.number).isEmpty()) {
            Ui.toast(this, "Private numbers have no number to block — "
                    + "use the private-number rule instead.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(Store.pretty(e.number))
                .setMessage("Last verdict: " + e.verdict + " (" + e.reason + ")")
                .setPositiveButton("🚫 Block this number", (d, w) -> {
                    store.addToList("block", e.number);
                    Ui.toast(this, Store.pretty(e.number) + " will never ring.");
                    safeRender();
                })
                .setNeutralButton("✅ Allow this number", (d, w) -> {
                    store.addToList("allow", e.number);
                    Ui.toast(this, Store.pretty(e.number) + " will always ring.");
                    safeRender();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_ROLE) {
            Ui.toast(this, roleHeld()
                    ? "Call screening is on. Cassidy has the door."
                    : "Screening stayed off — tap the button anytime to turn it on.");
        }
        safeRender();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] perms, int[] results) {
        super.onRequestPermissionsResult(request, perms, results);
        safeRender();
    }
}
