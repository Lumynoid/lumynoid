// SPDX-License-Identifier: Apache-2.0
package dev.lusalhi.lumynoid.prootapproval;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.Bundle;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

public final class ApprovalActivity extends Activity {
    private static final String WARNING = "A PRoot program can read, change or delete files the app can access. "
            + "This test runs only a bundled example in a separate test app. It uses no real files or accounts.";
    private Button run, copy;
    private TextView report;
    private Run current;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setFitsSystemWindows(true);
        run = new Button(this);
        run.setText("Run approval test");
        run.setOnClickListener(view -> requestExecution());
        copy = new Button(this);
        copy.setText("Copy report");
        copy.setOnClickListener(view -> getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText("PRoot approval test", report.getText())));
        report = new TextView(this);
        report.setTextIsSelectable(true);
        String saved = getPreferences(MODE_PRIVATE).getString("report", "");
        report.setText(saved.isEmpty() ? "Ready. Only the bundled test can run." : saved);
        copy.setEnabled(!saved.isEmpty());
        layout.addView(run);
        layout.addView(copy);
        layout.addView(report);
        var scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    private void requestExecution() {
        if (current != null) return;
        String id = UUID.randomUUID().toString().replace("-", "");
        new AlertDialog.Builder(this).setTitle("Run the example program?").setMessage(WARNING)
                .setNegativeButton("Decline", (dialog, action) -> declined(id))
                .setOnCancelListener(dialog -> declined(id))
                .setPositiveButton("Approve execution", (dialog, action) -> requestInternet(id))
                .show();
    }

    private void requestInternet(String id) {
        new AlertDialog.Builder(this).setTitle("Allow one test internet request?")
                .setMessage("The test may send one random run ID to the Lumynoid test endpoint. "
                        + "No chat, project or account data is sent. Permission ends with this run.")
                .setNegativeButton("Run offline", (dialog, action) -> start(id, false))
                .setPositiveButton("Allow internet once", (dialog, action) -> start(id, true))
                .setOnCancelListener(dialog -> declined(id))
                .show();
    }

    private void declined(String id) {
        finish(id, "Execution: DECLINED\nFixture: NOT STARTED\nHTTPS receipt: NONE");
    }

    private void start(String id, boolean online) {
        if (current != null) return;
        var trial = new Run(id, online);
        current = trial;
        run.setEnabled(false);
        copy.setEnabled(false);
        report.setText("Running the example…");
        new Thread(trial::execute, "approval-probe").start();
    }

    private void finish(String id, String outcome) {
        String text = Build.MODEL + " · API " + Build.VERSION.SDK_INT + " · " + Build.SUPPORTED_ABIS[0]
                + " · target SDK " + getApplicationInfo().targetSdkVersion + "\nRun ID: " + id + "\n" + outcome;
        getPreferences(MODE_PRIVATE).edit().putString("report", text).apply();
        report.setText(text);
        run.setEnabled(true);
        copy.setEnabled(true);
    }

    private void copyAsset(String name, Path target) throws IOException {
        try (var input = getAssets().open(name)) {
            Files.copy(input, target);
        }
    }

    @Override protected void onDestroy() {
        if (current != null) current.stop();
        super.onDestroy();
    }

    private final class Run {
        final String id;
        final boolean online;
        private Process child;
        private HttpsURLConnection connection;
        private boolean stopped;

        Run(String id, boolean online) {
            this.id = id;
            this.online = online;
        }

        void stop() {
            HttpsURLConnection socket;
            synchronized (this) {
                stopped = true;
                socket = connection;
                if (child != null) {
                    try {
                        child.getOutputStream().close(); // EOF tells the native supervisor to stop its tree.
                    } catch (IOException ignored) {
                        // The worker still waits for the supervisor's exit below.
                    }
                }
            }
            if (socket != null) socket.disconnect();
        }

        void execute() {
            String outcome;
            try {
                Path scratch = Files.createTempDirectory(getCacheDir().toPath(), "approval-");
                try {
                    outcome = runFixture(scratch);
                } finally {
                    try (var files = Files.walk(scratch)) {
                        var paths = files.sorted(Comparator.reverseOrder()).iterator();
                        while (paths.hasNext()) Files.delete(paths.next());
                    }
                }
                outcome += "\nScratch removed: YES";
            } catch (Exception error) {
                outcome = "Result: FAIL\n" + error;
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                stop();
            }
            String result = outcome;
            runOnUiThread(() -> {
                if (current == this && !isDestroyed()) {
                    current = null;
                    finish(id, result);
                }
            });
        }

        private String runFixture(Path scratch) throws Exception {
            Path archive = scratch.resolve("rootfs.tar.gz");
            copyAsset("rootfs.tar.gz", archive);
            Path rootfs = Files.createDirectory(scratch.resolve("rootfs"));
            Process extraction = new ProcessBuilder("/system/bin/toybox", "tar", "-xzf", archive.toString(),
                    "-C", rootfs.toString()).redirectErrorStream(true)
                    .redirectOutput(scratch.resolve("tar.log").toFile()).start();
            try {
                extraction.getOutputStream().close();
                if (!extraction.waitFor(15, TimeUnit.SECONDS) || extraction.exitValue() != 0) {
                    throw new IOException("Could not extract the bundled rootfs");
                }
            } finally {
                if (extraction.isAlive()) {
                    extraction.destroyForcibly();
                    extraction.waitFor();
                }
            }
            Files.delete(archive);
            Files.createDirectories(rootfs.resolve("workspace"));
            Path work = Files.createDirectory(scratch.resolve("work"));
            copyAsset("fixture.js", work.resolve("fixture.js"));
            Path fifo = scratch.resolve("reply");
            Path selected = Files.write(scratch.resolve("synthetic-input"), "fixture only\n".getBytes(StandardCharsets.US_ASCII));
            Os.mkfifo(fifo.toString(), 0600);
            Path lib = new File(getApplicationInfo().nativeLibraryDir).toPath();
            var builder = new ProcessBuilder(lib.resolve("libuserland_supervisor.so").toString(),
                    lib.resolve("libprobe_stage.so").toString(), fifo.toString(), selected.toString(),
                    lib.resolve("libprobe_offline.so").toString(), lib.resolve("libproot.so").toString(),
                    "--kill-on-exit", "-r", rootfs.toString(), "-b", work + ":/workspace", "-b", "/dev/null",
                    "-b", "/dev/urandom", "-w", "/workspace", "/usr/bin/node", "/workspace/fixture.js")
                    .redirectErrorStream(true);
            var env = builder.environment();
            env.clear();
            env.put("PATH", "/usr/bin:/bin");
            env.put("HOME", "/workspace");
            env.put("PROOT_TMP_DIR", scratch.toString());
            env.put("PROOT_LOADER", lib.resolve("libproot_loader.so").toString());

            FileDescriptor reply = Os.open(fifo.toString(), OsConstants.O_RDWR | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            try {
                Process process;
                synchronized (this) {
                    if (stopped) throw new IOException("Test stopped before launch");
                    child = process = builder.start();
                }
                try {
                    var response = new FutureTask<>(() -> serve(process, reply));
                    new Thread(response, "approval-receipt").start();
                    if (!process.waitFor(26, TimeUnit.SECONDS)) throw new IOException("Fixture timed out");
                    String expected = online ? "Y" : "N";
                    String log = response.get(3, TimeUnit.SECONDS);
                    if (process.exitValue() != 0 || !Files.isRegularFile(work.resolve("started"))
                            || !log.contains("DIRECT_SOCKET=DENIED\n") || !log.contains("BROKER_REPLY=" + expected + "\n")) {
                        throw new IOException("Fixture failed (exit " + process.exitValue() + ")\n" + log);
                    }
                    return "Result: PASS\nExecution: APPROVED\nFixture: RAN\nDirect socket: DENIED"
                            + "\nInternet: " + (online ? "APPROVED ONCE\nHTTPS receipt: A:echo:" + id : "DECLINED\nHTTPS receipt: NONE");
                } finally {
                    stop();
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                        process.waitFor();
                    }
                    synchronized (this) { child = null; }
                }
            } finally {
                Os.close(reply);
            }
        }

        private String serve(Process process, FileDescriptor reply) throws Exception {
            boolean received = false;
            var log = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null;) {
                    if (line.equals("BROKER_REQUEST")) {
                        if (received) throw new IOException("Fixture requested a second grant");
                        received = true;
                        byte[] answer = {(byte) (online && receiveHttps() ? 'Y' : 'N')};
                        if (Os.write(reply, answer, 0, 1) != 1) throw new IOException("Cannot reply to the fixture");
                    }
                    if (log.length() < 2048) log.append(line).append('\n');
                }
            }
            return log.toString();
        }

        private boolean receiveHttps() throws IOException {
            String origin;
            try (var asset = new BufferedReader(new InputStreamReader(getAssets().open("receipt-origin.txt"),
                    StandardCharsets.US_ASCII))) {
                origin = asset.readLine();
            }
            if (origin == null || !origin.matches("https://[a-z0-9-]+\\.trycloudflare\\.com/[a-f0-9]{32}")) {
                throw new IOException("Missing fixed test endpoint");
            }
            var request = (HttpsURLConnection) URI.create(origin + "/echo/" + id).toURL().openConnection(Proxy.NO_PROXY);
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(6000);
            request.setReadTimeout(6000);
            request.setUseCaches(false);
            synchronized (this) {
                if (stopped) return false;
                connection = request;
            }
            try {
                if (request.getResponseCode() != 200) return false;
                byte[] expected = ("A:echo:" + id + "\n").getBytes(StandardCharsets.US_ASCII);
                try (var body = request.getInputStream()) {
                    for (byte value : expected) if (body.read() != (value & 255)) return false;
                    return body.read() == -1;
                }
            } finally {
                request.disconnect();
                synchronized (this) { connection = null; }
            }
        }
    }
}
