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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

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
        new AlertDialog.Builder(this).setTitle("Allow internet for this test run?")
                .setMessage("The bundled example sends a random test ID to two test endpoints over HTTPS and WebSocket. "
                        + "The next check runs offline. No chat, project or account data is sent.")
                .setNegativeButton("Run offline", (dialog, action) -> start(id, false))
                .setPositiveButton("Allow internet once", (dialog, action) -> start(id, true))
                .setOnCancelListener(dialog -> declined(id))
                .show();
    }

    private void declined(String id) {
        finish(id, "Execution: DECLINED\nFixture: NOT STARTED\nNetwork: NOT STARTED");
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
        private TransportBroker broker;
        private boolean stopped;

        Run(String id, boolean online) {
            this.id = id;
            this.online = online;
        }

        void stop() {
            TransportBroker active;
            Process process;
            synchronized (this) {
                stopped = true;
                active = broker;
                process = child;
            }
            try {
                if (active != null) active.close();
            } catch (IOException error) {
                android.util.Log.w("PRootTransport", "Could not close transport", error);
            } finally {
                if (process != null) closeControl(process);
            }
        }

        void execute() {
            String outcome;
            try {
                Origins origins = readOrigins();
                outcome = "Result: PASS\nExecution: APPROVED\n" + runCase(id, online, origins);
                if (online) {
                    String next = UUID.randomUUID().toString().replace("-", "");
                    outcome += "\n\nNext offline ID: " + next + "\n" + runCase(next, false, origins);
                }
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

        private String runCase(String runId, boolean allowed, Origins origins) throws Exception {
            Path scratch = Files.createTempDirectory(getCacheDir().toPath(), "transport-");
            String outcome;
            try {
                outcome = runFixture(scratch, runId, allowed, origins);
            } finally {
                try (var files = Files.walk(scratch)) {
                    var paths = files.sorted(Comparator.reverseOrder()).iterator();
                    while (paths.hasNext()) Files.delete(paths.next());
                }
            }
            return outcome + "\nScratch removed: YES";
        }

        private void unpack(Path scratch, String asset, Path destination) throws Exception {
            Path archive = scratch.resolve(asset);
            copyAsset(asset, archive);
            Process extraction = new ProcessBuilder("/system/bin/toybox", "tar", "-xzf", archive.toString(),
                    "-C", destination.toString()).redirectErrorStream(true)
                    .redirectOutput(scratch.resolve("tar.log").toFile()).start();
            try {
                extraction.getOutputStream().close();
                if (!extraction.waitFor(15, TimeUnit.SECONDS) || extraction.exitValue() != 0) {
                    throw new IOException("Could not extract " + asset);
                }
            } finally {
                if (extraction.isAlive()) {
                    extraction.destroyForcibly();
                    extraction.waitFor();
                }
            }
            Files.delete(archive);
        }

        private String runFixture(Path scratch, String runId, boolean allowed, Origins origins) throws Exception {
            Path rootfs = Files.createDirectory(scratch.resolve("rootfs"));
            unpack(scratch, "rootfs.tar.gz", rootfs);
            Files.createDirectories(rootfs.resolve("workspace"));
            Path work = Files.createDirectory(scratch.resolve("work"));
            unpack(scratch, "transport.tar.gz", work);
            try (var local = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
                local.setSoTimeout(1000);
                try (var control = new Socket()) {
                    control.connect(new InetSocketAddress(local.getInetAddress(), local.getLocalPort()), 1000);
                    try (var accepted = local.accept()) {
                        if (!accepted.isConnected()) throw new IOException("Loopback control not reachable");
                    }
                }
                String result = runBroker(scratch, rootfs, work, runId, allowed, origins, local.getLocalPort());
                local.setSoTimeout(150);
                try (var unexpected = local.accept()) {
                    throw new IOException("The protected local listener was reached");
                } catch (SocketTimeoutException expected) {
                    return result + "\nLocal control: REACHABLE BY APP, NOT FIXTURE";
                }
            }
        }

        private String runBroker(Path scratch, Path rootfs, Path work, String runId, boolean allowed,
                                 Origins origins, int localPort) throws Exception {
            Path fifo = scratch.resolve("reply");
            Path selected = Files.write(scratch.resolve("synthetic-input"), "fixture only\n".getBytes(StandardCharsets.US_ASCII));
            Os.mkfifo(fifo.toString(), 0600);
            Path lib = new File(getApplicationInfo().nativeLibraryDir).toPath();
            var builder = new ProcessBuilder(lib.resolve("libuserland_supervisor.so").toString(),
                    lib.resolve("libprobe_stage.so").toString(), fifo.toString(), selected.toString(),
                    lib.resolve("libprobe_offline.so").toString(), lib.resolve("libproot.so").toString(),
                    "--kill-on-exit", "-r", rootfs.toString(), "-b", work + ":/workspace", "-b", "/dev/null",
                    "-b", "/dev/urandom", "-w", "/workspace", "/usr/bin/node", "/workspace/fixture.js",
                    runId, allowed ? "online" : "offline", origins.https().toASCIIString(), origins.wss().toASCIIString(),
                    Integer.toString(localPort))
                    .redirectErrorStream(true);
            var env = builder.environment();
            env.clear();
            env.put("PATH", "/usr/bin:/bin");
            env.put("HOME", "/workspace");
            env.put("PROOT_TMP_DIR", scratch.toString());
            env.put("PROOT_LOADER", lib.resolve("libproot_loader.so").toString());

            FileDescriptor reply = Os.open(fifo.toString(), OsConstants.O_RDWR | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            try (var transport = new TransportBroker(reply, allowed, origins.https().getHost(), origins.wss().getHost())) {
                Process process;
                synchronized (this) {
                    if (stopped) throw new IOException("Test stopped before launch");
                    child = process = builder.start();
                    broker = transport;
                }
                try {
                    var response = new FutureTask<>(() -> serve(process, transport));
                    new Thread(response, "approval-transport").start();
                    if (!process.waitFor(32, TimeUnit.SECONDS)) throw new IOException("Fixture timed out");
                    String log = response.get(3, TimeUnit.SECONDS);
                    transport.close();
                    String suffix = allowed ? "PASS" : "DENIED_OFFLINE";
                    if (process.exitValue() != 0 || !Files.isRegularFile(work.resolve("started"))
                            || !log.contains("Offline guard: active\n") || !log.contains("DIRECT_SOCKET=DENIED\n")
                            || !log.contains("HTTPS=" + suffix + "\n") || !log.contains("WSS=" + suffix + "\n")
                            || transport.connections() != (allowed ? 2 : 0)
                            || transport.privateDenials() != (allowed ? 2 : 0)
                            || transport.offlineDenials() != (allowed ? 0 : 2) || !transport.revoked()) {
                        throw new IOException("Fixture failed (exit " + process.exitValue() + ")\n" + log);
                    }
                    return "Fixture: RAN\nDirect socket: DENIED\nHTTPS: " + suffix + "\nWebSocket: " + suffix
                            + (allowed ? "\nPrivate destinations: DENIED (2)" : "")
                            + "\nConnections: " + transport.connections() + "\nGrant closed: YES";
                } finally {
                    try {
                        transport.close();
                    } finally {
                        closeControl(process);
                        if (!process.waitFor(5, TimeUnit.SECONDS)) {
                            process.destroyForcibly();
                            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("Supervisor did not exit");
                        }
                        synchronized (this) {
                            child = null;
                            broker = null;
                        }
                    }
                }
            } finally {
                Os.close(reply);
            }
        }

        private String serve(Process process, TransportBroker transport) throws IOException {
            var log = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null;) {
                    if (line.startsWith("NB ")) transport.accept(line.substring(3));
                    else if (log.length() < 4096) log.append(line).append('\n');
                }
            }
            return log.toString();
        }
    }

    private static void closeControl(Process process) {
        try {
            process.getOutputStream().close(); // EOF ends the native supervisor's process tree.
        } catch (IOException ignored) {
            // Worker wait still verifies process exit.
        }
    }

    private Origins readOrigins() throws IOException {
        try (var asset = new BufferedReader(new InputStreamReader(getAssets().open("receipt-origins.txt"),
                StandardCharsets.US_ASCII))) {
            var https = testOrigin(asset.readLine());
            var wss = testOrigin(asset.readLine());
            if (https.getHost().equals(wss.getHost())) throw new IOException("Use distinct test origins");
            return new Origins(https, wss);
        }
    }

    private static URI testOrigin(String origin) throws IOException {
        if (origin == null || !origin.matches("https://[a-z0-9-]+\\.trycloudflare\\.com/[a-f0-9]{32}")) {
            throw new IOException("Missing controlled test endpoint");
        }
        return URI.create(origin);
    }

    private record Origins(URI https, URI wss) {}
}
