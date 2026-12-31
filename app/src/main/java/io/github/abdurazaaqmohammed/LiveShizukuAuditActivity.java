package io.github.abdurazaaqmohammed;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.abdurazaaqmohammed.privilege.internal.ShizukuShell;
import rikka.shizuku.Shizuku;

/**
 * Temporary diagnostic helper: audits per-user package state through Shizuku
 * and can clean stale package records belonging to users that no longer exist.
 */
public final class LiveShizukuAuditActivity extends Activity {
    private static final String TAG = "MpShizukuAudit";
    private static final String AUDIT_PATH = "/sdcard/Download/mp-audit-report.txt";
    private static final String CLEAN_PATH = "/sdcard/Download/mp-cleanup-report.txt";
    private static final int PERMISSION_CODE = 5102;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private boolean binderReady;
    private boolean permissionRequested;
    private boolean running;
    private boolean started;
    private int binderTries;
    private int permissionTries;

    private final Runnable binderPoll = new Runnable() {
        @Override
        public void run() {
            if (!started) return;
            boolean ready;
            try {
                ready = Shizuku.pingBinder();
            } catch (Throwable t) {
                ready = false;
            }
            if (ready) {
                binderReady = true;
                pollPermission();
                return;
            }
            binderTries++;
            if (binderTries >= 120) {
                setStatus("Shizuku binder not received.\nStart OmniShizuku, then tap RETRY.");
                return;
            }
            main.postDelayed(this, 500);
        }
    };

    private final Runnable permissionPoll = new Runnable() {
        @Override
        public void run() {
            if (!started || running) return;
            int permission;
            try {
                permission = Shizuku.checkSelfPermission();
            } catch (Throwable t) {
                permission = PackageManager.PERMISSION_DENIED;
            }
            if (permission == PackageManager.PERMISSION_GRANTED) {
                beginWork();
                return;
            }
            permissionTries++;
            if (permissionRequested && permissionTries < 6) {
                main.postDelayed(this, 500);
                return;
            }
            if (!permissionRequested) {
                permissionRequested = true;
                try {
                    Shizuku.requestPermission(PERMISSION_CODE);
                } catch (Throwable t) {
                    Log.w(TAG, "requestPermission failed", t);
                }
                setStatus("Shizuku permission needed.\n\nOpen OmniShizuku -> authorized apps -> allow 'MP Audit Helper' ("
                        + getPackageName() + "), then come back here.\n\nWaiting for permission...");
                main.postDelayed(this, 500);
            } else {
                main.postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        startFlow();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(14 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("MP Audit Helper");
        title.setTextColor(Color.BLACK);
        title.setTextSize(22);
        root.addView(title);

        TextView note = new TextView(this);
        note.setText("Package: " + getPackageName()
                + "\nMode: " + mode());
        note.setTextColor(Color.DKGRAY);
        note.setPadding(0, pad / 3, 0, pad / 2);
        root.addView(note);

        statusView = new TextView(this);
        statusView.setText("Starting...");
        statusView.setTextColor(Color.BLACK);
        statusView.setTextIsSelectable(true);
        statusView.setPadding(0, pad / 2, 0, pad);
        root.addView(statusView);

        Button retry = new Button(this);
        retry.setText("RETRY");
        retry.setOnClickListener(v -> startFlow());
        root.addView(retry);

        Button open = new Button(this);
        open.setText("OPEN SHIZUKU");
        open.setOnClickListener(v -> openShizuku());
        root.addView(open);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    private String mode() {
        String m = getIntent() == null ? null : getIntent().getStringExtra("mode");
        if ("clean".equals(m)) return "clean";
        if ("sh".equals(m)) return "sh";
        return "audit";
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        startFlow();
    }

    private void setStatus(String text) {
        Log.i(TAG, text);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusView.setText(text);
        } else {
            main.post(() -> statusView.setText(text));
        }
    }

    private void startFlow() {
        started = true;
        running = false;
        binderReady = false;
        permissionRequested = false;
        binderTries = 0;
        permissionTries = 0;
        main.removeCallbacks(binderPoll);
        main.removeCallbacks(permissionPoll);
        setStatus("Waiting for Shizuku service...");
        try {
            ShizukuShell.warmUp(getApplicationContext());
        } catch (Throwable t) {
            Log.w(TAG, "warmUp failed", t);
        }
        main.postDelayed(binderPoll, 250);
    }

    private void pollPermission() {
        main.removeCallbacks(permissionPoll);
        main.post(permissionPoll);
    }

    private void beginWork() {
        if (running) return;
        running = true;
        setStatus("Permission granted. Running " + mode() + "...");
        new Thread(() -> {
            String report;
            String path;
            if ("clean".equals(mode())) {
                report = executeCleanup();
                path = CLEAN_PATH;
            } else if ("sh".equals(mode())) {
                report = executeShell();
                path = "/sdcard/Download/mp-sh-report.txt";
            } else {
                report = executeAudit();
                path = AUDIT_PATH;
            }
            String saveResult = saveReport(path, report);
            String pushResult = pushReport(report);
            String finalText = "Saved " + path + "\n" + saveResult + "\nlocal_post="
                    + pushResult + "\n\n" + report;
            main.post(() -> {
                running = false;
                statusView.setText(finalText);
                Toast.makeText(this, "Done - report saved", Toast.LENGTH_LONG).show();
            });
        }, "shizuku-audit").start();
    }

    private Object[] execFull(String command, long timeoutSeconds) {
        try {
            ShizukuShell.Result r = ShizukuShell.exec(command, timeoutSeconds);
            return new Object[]{r.exitCode, r.stdout == null ? "" : r.stdout,
                    r.stderr == null ? "" : r.stderr, null};
        } catch (Throwable t) {
            return new Object[]{-1, "", "", t.toString()};
        }
    }

    private String execText(String command, long timeoutSeconds) {
        Object[] r = execFull(command, timeoutSeconds);
        String out = (String) r[1];
        String err = (String) r[2];
        if (!out.isEmpty()) return out;
        if (!err.isEmpty()) return err;
        return r[3] == null ? "" : "EXCEPTION: " + r[3];
    }

    private void section(StringBuilder out, String title, String body) {
        out.append("=== ").append(title).append(" ===\n");
        if (body == null || body.isEmpty()) {
            out.append("(empty)\n");
        } else {
            out.append(body);
            if (!body.endsWith("\n")) out.append('\n');
        }
    }

    private void sectionCommand(StringBuilder out, String title, String command, long timeoutSeconds) {
        Object[] r = execFull(command, timeoutSeconds);
        StringBuilder body = new StringBuilder();
        body.append("$ ").append(command).append('\n');
        body.append("exit=").append(r[0]).append('\n');
        String stdout = (String) r[1];
        String stderr = (String) r[2];
        if (!stdout.isEmpty()) {
            body.append("stdout:\n").append(stdout);
            if (!stdout.endsWith("\n")) body.append('\n');
        }
        if (!stderr.isEmpty()) {
            body.append("stderr:\n").append(stderr);
            if (!stderr.endsWith("\n")) body.append('\n');
        }
        if (r[3] != null) body.append("EXCEPTION: ").append(r[3]).append('\n');
        section(out, title, body.toString());
    }

    private static Set<String> parsePackages(String text) {
        Set<String> set = new LinkedHashSet<>();
        if (text == null) return set;
        for (String line : text.split("\\n")) {
            line = line.trim();
            int idx = line.indexOf("package:");
            if (idx < 0) continue;
            String name = line.substring(idx + "package:".length()).trim();
            int eq = name.lastIndexOf('=');
            if (eq >= 0) name = name.substring(eq + 1).trim();
            if (!name.isEmpty() && !name.contains(" ")) set.add(name);
        }
        return set;
    }

    private static Set<String> parseUserIds(String usersText) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = Pattern.compile("UserInfo\\{(\\d+):").matcher(usersText == null ? "" : usersText);
        while (m.find()) ids.add(m.group(1));
        return ids;
    }

    private String executeAudit() {
        StringBuilder out = new StringBuilder();
        out.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        out.append("package=").append(getPackageName()).append('\n');

        sectionCommand(out, "IDENTITY", "id; getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk", 15);
        String users = execText("pm list users", 15);
        section(out, "USERS", users);
        String currentUser = execText("am get-current-user", 15).trim();
        section(out, "CURRENT_USER", currentUser);
        sectionCommand(out, "USER_LIST_VERBOSE", "cmd user list -v", 15);
        sectionCommand(out, "DUMPSYS_USER_HEAD", "dumpsys user | head -160", 30);
        sectionCommand(out, "INSTALL_LOCATION", "pm get-install-location", 15);

        String userStates = execText("dumpsys package | grep -oE 'User [0-9]+:' | sort | uniq -c", 60);
        section(out, "USER_STATE_LINE_COUNTS", userStates);

        Set<String> discovered = new LinkedHashSet<>();
        Matcher dm = Pattern.compile("User (\\d+):").matcher(userStates);
        while (dm.find()) discovered.add(dm.group(1));
        discovered.addAll(parseUserIds(users));
        for (String id : discovered) {
            String all = execText("pm list packages --user " + id + " | wc -l", 30).trim();
            String third = execText("pm list packages -3 --user " + id + " | wc -l", 30).trim();
            String withUninstalled = execText("pm list packages -u --user " + id + " | wc -l", 30).trim();
            out.append("USER_COUNTS user=").append(id)
                    .append(" installed=").append(all)
                    .append(" third_party=").append(third)
                    .append(" including_uninstalled=").append(withUninstalled).append('\n');
        }

        String u0Text = execText("pm list packages --user 0", 30);
        String u10Text = execText("pm list packages --user 10", 30);
        Set<String> u0 = parsePackages(u0Text);
        Set<String> u10 = parsePackages(u10Text);
        Set<String> both = new LinkedHashSet<>(u0);
        both.retainAll(u10);
        Set<String> only10 = new LinkedHashSet<>(u10);
        only10.removeAll(u0);
        Set<String> only0 = new LinkedHashSet<>(u0);
        only0.removeAll(u10);
        out.append("COMPARE user0=").append(u0.size())
                .append(" user10=").append(u10.size())
                .append(" both=").append(both.size())
                .append(" only_user10=").append(only10.size())
                .append(" only_user0=").append(only0.size()).append('\n');
        section(out, "ONLY_USER_10_SAMPLE", sample(only10, 120));
        section(out, "ONLY_USER_0_SAMPLE", sample(only0, 40));

        sectionCommand(out, "USER10_PACKAGES_HEAD", "pm list packages --user 10 | head -80", 30);
        sectionCommand(out, "USER10_THIRD_PARTY_HEAD", "pm list packages -3 --user 10 | head -120", 30);
        sectionCommand(out, "DEV_PACKAGE_USER_STATES",
                "dumpsys package | grep -i -B1 -A3 -E 'abdurazaaq|editorregression|shizukufix|audit1|benchmark' | head -120", 30);
        sectionCommand(out, "PLAY_STORE_STATE",
                "dumpsys package com.android.vending | grep -E 'User |installed=|versionCode|codePath|installerPackageName' | head -40", 30);
        sectionCommand(out, "GMS_STATE",
                "dumpsys package com.google.android.gms | grep -E 'User |installed=|versionCode|codePath' | head -40", 30);
        sectionCommand(out, "CLONE_RELATED_PACKAGES",
                "pm list packages | grep -i -E 'clone|dual|space|parallel|privacy|user|profile' | head -50", 30);
        sectionCommand(out, "UNINSTALLED_RETAINED_COUNT",
                "dumpsys package | grep -cE 'User 0: .*installed=false'", 60);
        sectionCommand(out, "PACKAGE_SERVICE_SETTINGS_FILES",
                "ls -la /data/system/users 2>&1 | head -40; ls -la /data/system/packages.xml 2>&1", 15);
        return out.toString();
    }

    private static String sample(Set<String> set, int limit) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (String s : set) {
            if (i >= limit) {
                sb.append("... (").append(set.size() - i).append(" more)\n");
                break;
            }
            sb.append(s).append('\n');
            i++;
        }
        return sb.toString();
    }

    private String executeShell() {
        StringBuilder out = new StringBuilder();
        String cmd = getIntent() == null ? null : getIntent().getStringExtra("cmd");
        out.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        out.append("cmd=").append(cmd).append('\n');
        if (cmd == null || cmd.trim().isEmpty()) {
            out.append("(empty cmd)\n");
            return out.toString();
        }
        Object[] r = execFull(cmd, 60);
        out.append("exit=").append(r[0]).append('\n');
        out.append("stdout:\n").append(r[1]).append('\n');
        out.append("stderr:\n").append(r[2]).append('\n');
        if (r[3] != null) out.append("exception=").append(r[3]).append('\n');
        return out.toString();
    }

    private String executeCleanup() {
        StringBuilder out = new StringBuilder();
        out.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        String users = execText("pm list users", 15);
        section(out, "USERS_BEFORE", users);
        Set<String> active = parseUserIds(users);
        if (active.isEmpty()) {
            section(out, "ABORT", "Could not parse active users; no changes made.");
            return out.toString();
        }
        String stateLines = execText("dumpsys package | grep -oE 'User [0-9]+:' | sort -u", 60);
        Set<String> referenced = new LinkedHashSet<>();
        Matcher m = Pattern.compile("User (\\d+):").matcher(stateLines);
        while (m.find()) referenced.add(m.group(1));
        Set<String> stale = new LinkedHashSet<>();
        for (String id : referenced) {
            if ("0".equals(id)) continue;
            if (!active.contains(id)) stale.add(id);
        }
        out.append("active_users=").append(active).append('\n');
        out.append("referenced_package_users=").append(referenced).append('\n');
        out.append("stale_users=").append(stale).append('\n');
        if (stale.isEmpty()) {
            section(out, "RESULT", "No stale users found.");
            return out.toString();
        }

        for (String uid : stale) {
            String list = execText("pm list packages --user " + uid, 30);
            Set<String> pkgs = parsePackages(list);
            out.append("STALE_USER ").append(uid).append(" packages=").append(pkgs.size()).append('\n');
            Object[] rm = execFull("pm remove-user " + uid, 60);
            String rmOut = (String) rm[1];
            String rmErr = (String) rm[2];
            boolean removed = rmOut.contains("Success") || rmErr.contains("Success");
            out.append("REMOVE_USER_").append(uid).append(" exit=").append(rm[0])
                    .append(" out=").append(rmOut.trim())
                    .append(" err=").append(rmErr.trim()).append('\n');
            String remain = "?";
            for (int attempt = 0; removed && attempt < 20; attempt++) {
                remain = execText("dumpsys package | grep -c 'User " + uid + ":'", 30).trim();
                if ("0".equals(remain)) break;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            out.append("USER_REMAINING_STATE_LINES_").append(uid).append("=").append(remain).append('\n');
            if (removed && "0".equals(remain)) {
                continue;
            }
            int success = 0;
            int fail = 0;
            List<String> failures = new ArrayList<>();
            int idx = 0;
            for (String pkg : pkgs) {
                idx++;
                if (idx % 20 == 0) {
                    final int p = idx;
                    final int t = pkgs.size();
                    setStatus("Cleaning stale user " + uid + ": " + p + "/" + t);
                }
                Object[] r = execFull("pm uninstall --user " + uid + " " + pkg, 20);
                String stdout = (String) r[1];
                String stderr = (String) r[2];
                boolean ok = stdout.contains("Success") || stderr.contains("Success");
                if (ok) {
                    success++;
                } else {
                    fail++;
                    if (failures.size() < 80) {
                        failures.add(pkg + " -> exit=" + r[0] + " out=" + stdout.trim()
                                + " err=" + stderr.trim());
                    }
                }
            }
            out.append("UNINSTALL_USER_").append(uid).append(" success=").append(success)
                    .append(" fail=").append(fail).append('\n');
            section(out, "FAILURES_USER_" + uid, joinLines(failures));
            String after = execText("pm list packages --user " + uid + " | wc -l", 30).trim();
            out.append("REMAINING_USER_").append(uid).append("=").append(after).append('\n');
        }
        sectionCommand(out, "USER_STATE_LINE_COUNTS_AFTER",
                "dumpsys package | grep -oE 'User [0-9]+:' | sort | uniq -c", 60);
        sectionCommand(out, "USER10_RESIDUAL_LINES",
                "dumpsys package | grep -n -B4 -A2 'User 10:' | head -80", 60);
        sectionCommand(out, "USER_LIST_VERBOSE_AFTER", "cmd user list -v", 15);
        sectionCommand(out, "DUMPSYS_USER_USERS_AFTER",
                "dumpsys user | grep -E 'UserInfo|Cached user'", 15);
        section(out, "USERS_AFTER", execText("pm list users", 15));
        return out.toString();
    }

    private static String joinLines(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) sb.append(line).append('\n');
        return sb.toString();
    }

    private String pushReport(String report) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:18080/report").openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(report.getBytes(StandardCharsets.UTF_8));
            }
            return "HTTP " + conn.getResponseCode();
        } catch (Throwable t) {
            return "FAIL " + t;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String saveReport(String path, String report) {
        try {
            byte[] bytes = report.getBytes(StandardCharsets.UTF_8);
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            String cmd = "sh -c 'printf %s " + b64 + " | base64 -d > " + path
                    + " && chmod 644 " + path + "'";
            ShizukuShell.Result r = ShizukuShell.exec(cmd, 30);
            if (r.success) {
                return "shell_write=OK bytes=" + bytes.length;
            }
            return "shell_write=FAIL exit=" + r.exitCode + " out=" + r.stdout + " err=" + r.stderr;
        } catch (Throwable t) {
            return "shell_write=EXCEPTION " + t;
        }
    }

    private void openShizuku() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage("com.krishna.omnishizuku");
            if (i == null) i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (i != null) startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "openShizuku failed", t);
        }
    }

    @Override
    protected void onDestroy() {
        started = false;
        main.removeCallbacks(binderPoll);
        main.removeCallbacks(permissionPoll);
        super.onDestroy();
    }
}
