package io.github.abdurazaaqmohammed;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.abdurazaaqmohammed.privilege.internal.ShizukuShell;
import rikka.shizuku.Shizuku;

/**
 * Temporary live-test helper: uses Shizuku to remove the ghost/other-user
 * installation of the main MP Manager package, then writes a report to
 * Download/shizuku-fix-result.txt.
 */
public final class LiveShizukuFixActivity extends Activity {
    private static final String TAG = "LiveShizukuFix";
    private static final String TARGET = "io.github.abdurazaaqmohammed.MPManager";
    private static final String REPORT_NAME = "shizuku-fix-result.txt";
    private static final int PERMISSION_CODE = 5101;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private Button retryButton;
    private Button shizukuButton;
    private boolean running;
    private int waitTries;
    private Shizuku.OnRequestPermissionResultListener permissionListener;

    private final Runnable binderPoll = new Runnable() {
        @Override
        public void run() {
            boolean ready;
            try {
                ready = Shizuku.pingBinder();
            } catch (Throwable t) {
                ready = false;
            }
            if (ready) {
                onBinderReady();
                return;
            }
            waitTries++;
            if (waitTries >= 80) {
                running = false;
                setStatus("Shizuku binder not received.\nMake sure OmniShizuku service is running, then tap RETRY.");
                return;
            }
            main.postDelayed(this, 250);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        startFlow();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("MP Shizuku Fix");
        title.setTextSize(22);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setText("Starting...");
        statusView.setTextIsSelectable(true);
        statusView.setPadding(0, pad / 2, 0, pad);
        root.addView(statusView);

        retryButton = new Button(this);
        retryButton.setText("RETRY");
        retryButton.setOnClickListener(v -> startFlow());
        root.addView(retryButton);

        shizukuButton = new Button(this);
        shizukuButton.setText("OPEN SHIZUKU");
        shizukuButton.setOnClickListener(v -> openShizukuApp());
        root.addView(shizukuButton);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
    }

    private void setStatus(final String text) {
        Log.i(TAG, text);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusView.setText(text);
        } else {
            main.post(() -> statusView.setText(text));
        }
    }

    private void startFlow() {
        if (running) return;
        running = true;
        waitTries = 0;
        main.removeCallbacks(binderPoll);
        setStatus("Waiting for Shizuku service...");
        try {
            ShizukuShell.warmUp(getApplicationContext());
        } catch (Throwable t) {
            Log.w(TAG, "warmUp failed", t);
        }
        main.postDelayed(binderPoll, 250);
    }

    private void onBinderReady() {
        int permission;
        try {
            permission = Shizuku.checkSelfPermission();
        } catch (Throwable t) {
            running = false;
            setStatus("Shizuku binder check failed: " + t + "\nTap RETRY.");
            return;
        }
        if (permission == PackageManager.PERMISSION_GRANTED) {
            runFix();
            return;
        }
        setStatus("Shizuku connected.\nRequesting permission - tap Allow on the prompt.");
        if (permissionListener == null) {
            permissionListener = (code, result) -> main.post(() -> {
                if (permissionListener != null) {
                    try {
                        Shizuku.removeRequestPermissionResultListener(permissionListener);
                    } catch (Throwable ignored) {
                    }
                    permissionListener = null;
                }
                if (result == PackageManager.PERMISSION_GRANTED) {
                    runFix();
                } else {
                    running = false;
                    setStatus("Shizuku permission denied.\nOpen OmniShizuku to grant it, or tap RETRY.");
                }
            });
            try {
                Shizuku.addRequestPermissionResultListener(permissionListener);
            } catch (Throwable t) {
                Log.w(TAG, "add listener failed", t);
            }
        }
        try {
            Shizuku.requestPermission(PERMISSION_CODE);
        } catch (Throwable t) {
            running = false;
            setStatus("requestPermission failed: " + t + "\nTap RETRY.");
        }
    }

    private void runFix() {
        running = true;
        setStatus("Permission granted. Running fix...");
        new Thread(() -> {
            String report = executeFix();
            saveReport(report);
            boolean stillPresent = report.contains("FINAL_LIST_STILL_HAS_PACKAGE=YES");
            main.post(() -> {
                running = false;
                statusView.setText(report);
                Toast.makeText(this, stillPresent
                        ? "Package still listed - see report"
                        : "Fix finished - see report", Toast.LENGTH_LONG).show();
            });
        }, "shizuku-fix").start();
    }

    private String executeFix() {
        StringBuilder out = new StringBuilder();
        out.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        out.append("target=").append(TARGET).append('\n');
        out.append("report=").append(REPORT_NAME).append('\n');

        section(out, "ID");
        section(out, "USERS", exec("pm list users"));

        section(out, "PACKAGES_BEFORE", exec("pm list packages -u -f | grep -i abdurazaaq"));
        section(out, "DUMP_BEFORE", exec("dumpsys package " + TARGET
                + " | grep -E 'User |installed=|enabled=|codePath|versionCode' | head -60"));

        String global = exec("pm uninstall " + TARGET);
        section(out, "GLOBAL_UNINSTALL", global);

        String users = exec("pm list users");
        Matcher matcher = Pattern.compile("UserInfo\\{(\\d+):").matcher(users);
        StringBuilder userIds = new StringBuilder();
        while (matcher.find()) {
            String id = matcher.group(1);
            if (userIds.length() > 0) userIds.append(',');
            userIds.append(id);
        }
        out.append("USER_IDS=").append(userIds).append('\n');
        if (!global.contains("Success")) {
            for (String id : userIds.toString().split(",")) {
                id = id.trim();
                if (id.isEmpty()) continue;
                section(out, "UNINSTALL_USER_" + id, exec("pm uninstall --user " + id + " " + TARGET));
            }
        }

        String after = exec("pm list packages -u -f | grep -i abdurazaaq");
        section(out, "PACKAGES_AFTER", after);
        if (after.contains(TARGET)) {
            section(out, "INSTALL_EXISTING_USER_0", exec("pm install-existing --user 0 " + TARGET));
            section(out, "UNINSTALL_AFTER_INSTALL_EXISTING", exec("pm uninstall " + TARGET));
            for (String id : userIds.toString().split(",")) {
                id = id.trim();
                if (id.isEmpty()) continue;
                section(out, "UNINSTALL_EXISTING_USER_" + id, exec("pm uninstall --user " + id + " " + TARGET));
            }
            after = exec("pm list packages -u -f | grep -i abdurazaaq");
            section(out, "PACKAGES_AFTER_FALLBACK", after);
        }

        section(out, "DUMP_AFTER", exec("dumpsys package " + TARGET
                + " | grep -E 'User |installed=|enabled=|codePath|versionCode' | head -60"));
        section(out, "USERS_AFTER", exec("pm list users"));
        out.append("FINAL_LIST_STILL_HAS_PACKAGE=")
                .append(after.contains(TARGET) ? "YES" : "NO").append('\n');
        return out.toString();
    }

    private String exec(String command) {
        try {
            ShizukuShell.Result r = ShizukuShell.exec(command, 30);
            StringBuilder sb = new StringBuilder();
            sb.append("$ ").append(command).append('\n');
            sb.append("exit=").append(r.exitCode).append('\n');
            if (r.stdout != null && !r.stdout.isEmpty()) {
                sb.append("stdout:\n").append(r.stdout);
                if (!r.stdout.endsWith("\n")) sb.append('\n');
            }
            if (r.stderr != null && !r.stderr.isEmpty()) {
                sb.append("stderr:\n").append(r.stderr);
                if (!r.stderr.endsWith("\n")) sb.append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "$ " + command + "\nEXCEPTION: " + t + '\n';
        }
    }

    private static void section(StringBuilder out, String title, String body) {
        out.append("=== ").append(title).append(" ===\n");
        if (body == null || body.isEmpty()) {
            out.append("(empty)\n");
        } else {
            out.append(body);
            if (!body.endsWith("\n")) out.append('\n');
        }
    }

    private void saveReport(String text) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = getContentResolver();
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                Uri existing = null;
                try (Cursor c = cr.query(collection,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{REPORT_NAME}, null)) {
                    if (c != null && c.moveToFirst()) {
                        existing = ContentUris.withAppendedId(collection, c.getLong(0));
                    }
                } catch (Throwable ignored) {
                }
                if (existing != null) {
                    try (OutputStream os = cr.openOutputStream(existing, "wt")) {
                        if (os != null) os.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                    return;
                }
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, REPORT_NAME);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = cr.insert(collection, values);
                if (uri != null) {
                    try (OutputStream os = cr.openOutputStream(uri)) {
                        if (os != null) os.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                }
            } else {
                java.io.File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) dir.mkdirs();
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(new java.io.File(dir, REPORT_NAME))) {
                    fos.write(text.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "saveReport failed", t);
        }
    }

    private void openShizukuApp() {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage("com.krishna.omnishizuku");
            if (i == null) i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (i != null) startActivity(i);
        } catch (Throwable t) {
            Log.w(TAG, "openShizukuApp failed", t);
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(binderPoll);
        if (permissionListener != null) {
            try {
                Shizuku.removeRequestPermissionResultListener(permissionListener);
            } catch (Throwable ignored) {
            }
            permissionListener = null;
        }
        super.onDestroy();
    }
}
