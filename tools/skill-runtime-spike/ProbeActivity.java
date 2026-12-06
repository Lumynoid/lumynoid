// SPDX-License-Identifier: Apache-2.0
package dev.lusalhi.lumynoid.skillruntimeprobe;

import android.app.Activity;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class ProbeActivity extends Activity {
    private static final int RUN = 1;
    private static final int RUN_SECONDS = 150;
    private static final byte[] CONTROL = "synthetic private file\n".getBytes(StandardCharsets.UTF_8);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable deadline = () -> finishRun(null, 0, "Isolated worker did not report in time");
    private ServiceConnection connection;
    private File privateFixture;
    private Button run;
    private Button copy;
    private TextView output;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setFitsSystemWindows(true);
        run = new Button(this);
        run.setText("Run offline test");
        run.setOnClickListener(view -> startRun());
        copy = new Button(this);
        copy.setText("Copy report");
        copy.setOnClickListener(view -> getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText("Lumynoid 6.2 report", output.getText())));
        output = new TextView(this);
        output.setTextIsSelectable(true);
        String previous = getPreferences(MODE_PRIVATE).getString("report", "");
        output.setText(previous.isEmpty() ? device() + "\nOffline npm and private-file test. No account or network." : previous);
        copy.setEnabled(!previous.isEmpty());
        layout.addView(run);
        layout.addView(copy);
        layout.addView(output);
        var scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    private String device() {
        return Build.MODEL + " · API " + Build.VERSION.SDK_INT + " · " + Build.SUPPORTED_ABIS[0]
                + " · target SDK " + getApplicationInfo().targetSdkVersion;
    }

    private void startRun() {
        run.setEnabled(false);
        copy.setEnabled(false);
        output.setText(device() + "\nRunning offline test (up to 3 minutes)…");
        try {
            privateFixture = File.createTempFile("private-probe-", ".txt", getFilesDir());
            Files.write(privateFixture.toPath(), CONTROL);
            if (!controlIntact()) throw new IOException("Private fixture could not be read by the app");
        } catch (IOException error) {
            finishRun(null, 0, error.toString());
            return;
        }
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (connection != this) return;
                var request = Message.obtain(null, RUN);
                request.getData().putString("fixture", privateFixture.getAbsolutePath());
                request.replyTo = new Messenger(new Handler(Looper.getMainLooper(), message -> {
                    if (connection == this) finishRun(message.getData(), message.arg1, null);
                    return true;
                }));
                try {
                    new Messenger(binder).send(request);
                } catch (RemoteException error) {
                    finishRun(null, 0, error.toString());
                }
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                if (connection == this) finishRun(null, 0, "Isolated worker disconnected");
            }
        };
        if (bindService(new Intent(this, Worker.class), connection, BIND_AUTO_CREATE)) {
            main.postDelayed(deadline, (RUN_SECONDS + 20L) * 1000);
        } else {
            connection = null;
            finishRun(null, 0, "Cannot bind isolated worker");
        }
    }

    private boolean controlIntact() throws IOException {
        return privateFixture != null && Arrays.equals(CONTROL, Files.readAllBytes(privateFixture.toPath()));
    }

    private static boolean hasLine(String text, String line) {
        for (int pos = text.indexOf(line); pos >= 0; pos = text.indexOf(line, pos + line.length())) {
            int end = pos + line.length();
            boolean startsLine = pos == 0 || text.charAt(pos - 1) == '\n';
            boolean endsLine = end == text.length() || text.charAt(end) == '\r' || text.charAt(end) == '\n';
            if (startsLine && endsLine) return true;
        }
        return false;
    }

    private void finishRun(Bundle result, int workerUid, String error) {
        disconnect();
        boolean control = false;
        try {
            try {
                control = controlIntact();
            } finally {
                removeFixture();
            }
        } catch (IOException failure) {
            error = failure.toString();
        }
        String log = result == null ? "" : result.getString("log", "");
        boolean uid = workerUid > 0 && workerUid != android.os.Process.myUid() && hasLine(log, "RUNNER_UID=" + workerUid);
        boolean files = control && hasLine(log, "PRIVATE_READ=DENIED") && hasLine(log, "PRIVATE_WRITE=DENIED");
        boolean offline = hasLine(log, "GUEST_NETWORK=LOOPBACK_ONLY");
        boolean npm = hasLine(log, "GUEST_NPM=PASS") && hasLine(log, "GUEST_EXIT=0");
        int exit = result == null ? -1 : result.getInt("exit", -1);
        String report = device() + "\nResult: " + verdict(error == null && uid && files && offline && npm && exit == 0)
                + "\nSeparate Android UID: " + verdict(uid) + "\nPrivate file protected: " + verdict(files)
                + "\nOffline guest: " + verdict(offline) + "\nNode/npm fixture: " + verdict(npm)
                + "\nLauncher exit: " + exit + (result == null ? "" : " · " + result.getLong("elapsed") + " ms")
                + (error == null ? "" : "\n" + error) + (log.isEmpty() ? "" : "\n\n" + log);
        output.setText(report);
        getPreferences(MODE_PRIVATE).edit().putString("report", report).apply();
        run.setEnabled(true);
        copy.setEnabled(true);
    }

    private static String verdict(boolean passed) { return passed ? "PASS" : "FAIL"; }

    private void disconnect() {
        main.removeCallbacks(deadline);
        if (connection != null) {
            unbindService(connection);
            connection = null;
        }
    }

    private void removeFixture() throws IOException {
        if (privateFixture != null) Files.deleteIfExists(privateFixture.toPath());
        privateFixture = null;
    }

    @Override protected void onDestroy() {
        disconnect();
        try {
            removeFixture();
        } catch (IOException error) {
            android.util.Log.w("SkillRuntimeProbe", "Cannot remove dummy fixture", error);
        }
        super.onDestroy();
    }

    public static final class Worker extends Service {
        private Process child;
        private boolean stopped;

        @Override public IBinder onBind(Intent intent) {
            return new Messenger(new Handler(Looper.getMainLooper(), request -> {
                Messenger receiver = request.replyTo;
                if (request.what != RUN || receiver == null) return false;
                String fixture = request.getData().getString("fixture");
                if (fixture == null) return false;
                new Thread(() -> execute(receiver, fixture), "skill-probe").start();
                return true;
            })).getBinder();
        }

        private void execute(Messenger receiver, String fixture) {
            long start = SystemClock.elapsedRealtime();
            var reply = Message.obtain(null, RUN);
            reply.arg1 = android.os.Process.myUid();
            Bundle result = reply.getData();
            try {
                var launcher = new File(getApplicationInfo().nativeLibraryDir, "libskillprobe.so");
                var builder = new ProcessBuilder(launcher.getPath(), fixture).redirectErrorStream(true);
                builder.environment().clear();
                Process process;
                synchronized (this) {
                    if (stopped || child != null) throw new IOException("Worker is not available");
                    process = child = builder.start();
                }
                try {
                    process.getOutputStream().close();
                    var log = new FutureTask<>(() -> readOutput(process));
                    new Thread(log, "skill-probe-output").start();
                    boolean finished = process.waitFor(RUN_SECONDS, TimeUnit.SECONDS);
                    if (!finished) process.destroyForcibly();
                    if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("Launcher did not stop");
                    result.putInt("exit", finished ? process.exitValue() : -1);
                    result.putString("log", (finished ? "" : "Launcher timed out\n") + log.get(5, TimeUnit.SECONDS));
                } finally {
                    process.destroyForcibly();
                    synchronized (this) { child = null; }
                }
            } catch (Exception error) {
                result.putString("log", error.toString());
            }
            result.putLong("elapsed", SystemClock.elapsedRealtime() - start);
            try {
                receiver.send(reply);
            } catch (RemoteException ignored) {
                // The activity may have closed and unbound before the child finished.
            }
        }

        private static String readOutput(Process process) throws IOException {
            try (var input = process.getInputStream(); var output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) != -1;) {
                    output.write(buffer, 0, Math.min(count, 32768 - output.size()));
                }
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        }

        @Override public synchronized void onDestroy() {
            stopped = true;
            if (child != null) child.destroyForcibly();
            super.onDestroy();
        }
    }
}
