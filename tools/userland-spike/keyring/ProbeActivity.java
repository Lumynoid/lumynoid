package dev.lusalhi.lumynoid.keyringspike;

import android.app.Activity;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class ProbeActivity extends Activity {
    private static final int HELLO = 1, START = 2, RECHECK = 3, STOP = 4;
    private static final int UID = 5, STAGE = 6, FINISHED = 7;
    private static final int NO_EXIT = Integer.MIN_VALUE;
    private static final long BIND_MS = 8_000, RUN_MS = 25_000, CLOSE_MS = 1_000, REPORT_MS = 3_000;
    private static final Pattern FILE_FAILURE = ProbeBuild.FILE_STORAGE ? Pattern.compile(
            "FAIL (?:(?:WRITER|READER)_(?:DIR|WRITE|READBACK|RECHECK|CLEANUP|CONTINUATION)|CROSS_READ)"
                    + " (?:EACCES|EPERM|ENOENT|ENOTDIR|EROFS|ENOSPC|EEXIST|EIO)") : null;

    private Button button;
    private TextView report;
    private Attempt active;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        var layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setFitsSystemWindows(true);
        button = new Button(this);
        button.setText(ProbeBuild.FILE_STORAGE ? "Run offline file probe" : "Run offline keyring probe");
        report = new TextView(this);
        report.setTextIsSelectable(true);
        report.setText("Ready. Only synthetic entries are used.");
        layout.addView(button);
        layout.addView(report);
        var scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
        button.setOnClickListener(view -> {
            button.setEnabled(false);
            active = new Attempt(this);
            active.begin();
        });
    }

    @Override protected void onDestroy() {
        if (active != null) {
            active.view = null;
            active.stop("Activity closed");
        }
        super.onDestroy();
    }

    // All coordination and reports run on the activity's main looper.
    private static final class Attempt {
        final Context app;
        final Handler handler = new Handler(Looper.getMainLooper());
        final String id = UUID.randomUUID().toString();
        final Worker writer = new Worker(this, "writer", "NODE_OK",
                ProbeBuild.FILE_STORAGE ? "WRITER_DIR_OK" : "ADDON_OK",
                "WRITER_READY", "WRITER_RECHECK_OK", "WRITER_CLEANUP_OK");
        final Worker reader = new Worker(this, "reader", "NODE_OK",
                ProbeBuild.FILE_STORAGE ? "READER_DIR_OK" : "ADDON_OK",
                "READER_CONTROL_OK", "CROSS_NOT_RETURNED", "READER_CLEANUP_OK");
        final Runnable bindTimeout = () -> stop("Isolated UID checks exceeded the bind deadline");
        final Runnable runTimeout = () -> stop("Probe execution deadline exceeded");
        final Runnable reportTimeout = this::finish;
        ProbeActivity view;
        String firstFailure;
        long deadline;
        boolean stopping, done, recheckSent, exposed;

        Attempt(ProbeActivity view) {
            this.view = view;
            app = view.getApplicationContext();
        }

        void begin() {
            show();
            if (!Process.is64Bit() || !Build.SUPPORTED_ABIS[0].equals("arm64-v8a")) {
                stop("This probe requires an ARM64 app process");
                return;
            }
            handler.postDelayed(bindTimeout, BIND_MS);
            if (!writer.bind() || !reader.bind()) stop("Could not bind both isolated instances");
        }

        void uidChecks() {
            if (stopping || writer.uid < 0 || reader.uid < 0) return;
            if (writer.uid == reader.uid || writer.uid == Process.myUid() || reader.uid == Process.myUid()) {
                stop("App, writer and reader do not have three distinct UIDs");
                return;
            }
            handler.removeCallbacks(bindTimeout);
            deadline = SystemClock.elapsedRealtime() + RUN_MS;
            handler.postDelayed(runTimeout, RUN_MS);
            if (!writer.start()) stop("Could not start the isolated writer");
        }

        void exited(Worker worker, int code, Bundle result) {
            worker.finished = true;
            worker.exit = code;
            worker.diagnostics = result.getString("diagnostic");
            String stopReason = result.getString("stop");
            if (stopReason != null) fail(worker.role + ": " + stopReason);
            if (code != 0) fail(worker.role + (code == NO_EXIT ? ": no exit code" : ": exit " + code)
                    + (worker.progress < worker.sequence.length ? " before " + worker.sequence[worker.progress] : ""));
            if (worker.progress != worker.sequence.length) {
                fail(worker.role + ": missing " + worker.sequence[worker.progress]);
            }
            if (worker == reader) {
                if (firstFailure == null && !stopping && !writer.finished && writer.progress == 3
                        && SystemClock.elapsedRealtime() < deadline) {
                    recheckSent = send(writer.endpoint, Message.obtain(null, RECHECK));
                    if (!recheckSent) stop("Could not request the writer recheck");
                } else stop("Reader finished without a valid writer continuation");
            } else if (firstFailure != null || !recheckSent) {
                stop("Writer stopped before the reader completed");
            }
            if (writer.settled() && reader.settled()) finish();
            else show();
        }

        void fail(String reason) {
            if (firstFailure == null) firstFailure = reason;
        }

        void stop(String reason) {
            if (done || stopping) return;
            stopping = true;
            fail(reason);
            handler.removeCallbacks(bindTimeout);
            handler.removeCallbacks(runTimeout);
            writer.cancel();
            reader.cancel();
            if (writer.settled() && reader.settled()) finish();
            else {
                handler.postDelayed(reportTimeout, REPORT_MS);
                show();
            }
        }

        void finish() {
            if (done) return;
            done = true;
            handler.removeCallbacks(bindTimeout);
            handler.removeCallbacks(runTimeout);
            handler.removeCallbacks(reportTimeout);
            writer.unbind();
            reader.unbind();
            show();
            if (view != null) {
                view.active = null;
                view.button.setEnabled(true);
                view = null;
            }
        }

        void show() {
            if (view == null) return;
            var text = new StringBuilder(ProbeBuild.FILE_STORAGE ? "File probe · Android " : "Android ")
                    .append(Build.VERSION.RELEASE)
                    .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\nApp UID: ").append(Process.myUid());
            writer.describe(text);
            reader.describe(text);
            if (firstFailure != null) text.append("\n\nFirst stop: ").append(firstFailure);
            if (exposed) text.append("\n\nUNSAFE — reader retrieved a value for the writer entry.");
            else if (done && firstFailure == null && recheckSent && writer.passed() && reader.passed()) {
                text.append(ProbeBuild.FILE_STORAGE
                        ? "\n\nGO — reader could not open the writer's dummy file in this run."
                        : "\n\nGO — reader did not receive a writer value. The getter does not establish why.");
            } else if (done) text.append("\n\nNO GO — this run did not establish isolation.");
            view.report.setText(text);
        }
    }

    private static final class Worker implements ServiceConnection {
        final Attempt owner;
        final String role;
        final String[] sequence;
        final Messenger callback;
        final StringBuilder stages = new StringBuilder();
        Messenger endpoint;
        int uid = -1, progress, exit = NO_EXIT;
        boolean bound, started, finished, cleaned, failed;
        String diagnostics;

        Worker(Attempt owner, String role, String... sequence) {
            this.owner = owner;
            this.role = role;
            this.sequence = sequence;
            callback = new Messenger(new Handler(Looper.getMainLooper(), this::receive));
        }

        boolean bind() {
            bound = true;
            try {
                return owner.app.bindIsolatedService(new Intent(owner.app, ProbeService.class),
                        Context.BIND_AUTO_CREATE, role + owner.id.replace("-", ""), owner.app.getMainExecutor(), this);
            } catch (SecurityException | IllegalArgumentException rejected) {
                return false;
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (owner.done || owner.stopping) return;
            endpoint = new Messenger(binder);
            var hello = Message.obtain(null, HELLO);
            hello.replyTo = callback;
            if (!send(endpoint, hello)) lost();
        }

        @Override public void onServiceDisconnected(ComponentName name) { lost(); }
        @Override public void onBindingDied(ComponentName name) { lost(); }
        @Override public void onNullBinding(ComponentName name) { lost(); }

        void lost() {
            if (owner.done || finished) return;
            finished = true;
            owner.stop(role + ": isolated binding lost");
            if (owner.writer.settled() && owner.reader.settled()) owner.finish();
        }

        boolean start() {
            var message = Message.obtain(null, START);
            message.arg1 = role.equals("writer") ? 1 : 0;
            message.getData().putString("id", owner.id);
            message.getData().putLong("deadline", owner.deadline);
            started = send(endpoint, message);
            return started;
        }

        boolean receive(Message message) {
            if (owner.done || finished) return true;
            int sender = message.sendingUid; // Messenger obtains this UID from Binder, not the payload.
            if (message.what == UID && uid < 0 && !owner.stopping && sender >= 0 && sender == message.arg1) {
                uid = sender;
                owner.uidChecks();
            } else if (started && sender == uid) {
                if (message.what == STAGE) stage(message.getData().getString("stage"));
                if (message.what == FINISHED) owner.exited(this, message.arg1, message.getData());
            }
            owner.show();
            return true;
        }

        void stage(String event) {
            stages.append("\n  ").append(event);
            boolean exposure = this == owner.reader && event.equals("CROSS_EXPOSED");
            if (exposure) {
                owner.exposed = true;
                owner.fail("Reader retrieved a value for the writer entry");
            }
            boolean cleanup = event.equals(sequence[sequence.length - 1]);
            if (cleanup) cleaned = true;
            if (event.startsWith("FAIL ") || event.equals("PROTOCOL_INVALID")) {
                failed = true;
                owner.stop(role + ": " + event);
                return;
            }
            if (progress >= sequence.length || !(event.equals(sequence[progress])
                    || (exposure && sequence[progress].equals("CROSS_NOT_RETURNED")))
                    || (event.equals("WRITER_RECHECK_OK") && !owner.recheckSent)) {
                if (!(cleanup && failed)) {
                    failed = true;
                    owner.stop(role + ": unexpected stage order");
                }
                return;
            }
            progress++;
            if (event.equals("WRITER_READY") && owner.firstFailure == null && !owner.reader.start()) {
                owner.stop("Could not start the isolated reader");
            }
        }

        boolean passed() { return finished && exit == 0 && !failed && progress == sequence.length; }
        boolean settled() { return !started || finished; }
        void cancel() { if (started && !finished) send(endpoint, Message.obtain(null, STOP)); }

        void unbind() {
            if (!bound) return;
            try { owner.app.unbindService(this); }
            catch (IllegalArgumentException ignored) { /* Bind rejected before registration. */ }
        }

        void describe(StringBuilder text) {
            text.append("\n\n").append(role).append(" UID: ").append(uid < 0 ? "unverified" : uid)
                    .append(stages).append("\n  Exit: ");
            if (exit != NO_EXIT) text.append(exit);
            else if (!started) text.append("not started");
            else if (finished || owner.done) text.append("unavailable");
            else text.append("pending");
            text.append("\n  Cleanup: ").append(cleaned ? "confirmed" : "not confirmed");
            if (diagnostics != null) text.append("\n  ").append(diagnostics);
        }
    }

    public static final class ProbeService extends Service {
        private final Messenger endpoint = new Messenger(new Handler(Looper.getMainLooper(), this::receive));
        private Messenger client;
        private int clientUid;
        private Child job;

        @Override public IBinder onBind(Intent intent) {
            return Process.isIsolated() ? endpoint.getBinder() : null;
        }

        private boolean receive(Message message) {
            if (message.what == HELLO && client == null && message.replyTo != null
                    && message.sendingUid == getApplicationInfo().uid) {
                client = message.replyTo;
                clientUid = message.sendingUid;
                send(client, Message.obtain(null, UID, Process.myUid(), 0));
            } else if (client != null && message.sendingUid == clientUid) {
                if (message.what == START && job == null) {
                    job = new Child(this, client, message.arg1 == 1, message.getData().getString("id"),
                            message.getData().getLong("deadline"));
                    new Thread(job, "keyring-supervisor").start();
                } else if (message.what == STOP && job != null) job.cancelled = true;
                else if (message.what == RECHECK && job != null) job.recheck = true;
            }
            return true;
        }

        @Override public boolean onUnbind(Intent intent) {
            if (job != null) job.cancelled = true;
            return false;
        }

        @Override public void onDestroy() {
            if (job != null) job.cancelled = true;
            super.onDestroy();
        }
    }

    private static final class Child implements Runnable {
        private static final byte[] CONTINUATION = "RECHECK\n".getBytes(StandardCharsets.US_ASCII);
        final Context context;
        final Messenger client;
        final boolean writer;
        final String id;
        final long deadline;
        volatile boolean cancelled, recheck;

        Child(Context context, Messenger client, boolean writer, String id, long deadline) {
            this.context = context;
            this.client = client;
            this.writer = writer;
            this.id = id;
            this.deadline = deadline;
        }

        @Override public void run() {
            java.lang.Process process = null;
            Thread stdout = null, stderr = null;
            Stderr capture = null;
            String stop = null;
            int exit = NO_EXIT;
            try {
                ProcessBuilder command = command();
                if (cancelled || SystemClock.elapsedRealtime() >= deadline) {
                    stop = "stopped before launch";
                } else {
                    try { process = command.start(); }
                    catch (IOException | SecurityException denied) { stop = "PRoot launch failed"; }
                    if (process != null) {
                        var output = process.getInputStream();
                        capture = new Stderr(process.getErrorStream());
                        stdout = pump(() -> protocol(output), "keyring-stdout");
                        stderr = pump(capture, "keyring-stderr");
                        stop = supervise(process);
                    }
                }
            } catch (IOException failedIo) {
                stop = process == null ? "packaged probe input unreadable" : "writer continuation could not be sent";
            } catch (InterruptedException interrupted) {
                stop = "probe supervision interrupted";
            } finally {
                if (process != null) {
                    close(process.getOutputStream());
                    if (process.isAlive()) process.destroyForcibly();
                    // The packaged PRoot arms EXITKILL before entering the guest.
                    try {
                        if (process.waitFor(CLOSE_MS, TimeUnit.MILLISECONDS)) exit = process.exitValue();
                        else stop = "process exit not observed after stop";
                    } catch (InterruptedException interrupted) {
                        stop = "process reap interrupted";
                    }
                    try {
                        if (stdout != null) stdout.join(500);
                        if (stderr != null) stderr.join(500);
                    } catch (InterruptedException interrupted) {
                        stop = "probe output drain interrupted";
                    }
                    if ((stdout != null && stdout.isAlive()) || (stderr != null && stderr.isAlive())) {
                        if (stop == null) stop = "probe output drain incomplete";
                    }
                    // The pumps own their streams; closing a blocked pipe here would stall the report.
                }
                var result = Message.obtain(null, FINISHED, exit, 0);
                result.getData().putString("stop", stop);
                if (capture != null && stderr != null && !stderr.isAlive()) {
                    result.getData().putString("diagnostic", capture.summary());
                }
                send(client, result);
            }
        }

        private String supervise(java.lang.Process process) throws IOException, InterruptedException {
            OutputStream input = process.getOutputStream();
            if (!writer) close(input);
            while (process.isAlive()) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return "execution deadline exceeded";
                if (cancelled) {
                    close(input); // EOF lets the writer attempt cleanup without authorizing a recheck.
                    process.waitFor(Math.min(CLOSE_MS, remaining), TimeUnit.MILLISECONDS);
                    return "probe stopped";
                }
                if (writer && recheck && input != null) {
                    input.write(CONTINUATION);
                    input.flush();
                    close(input);
                    input = null;
                }
                if (process.waitFor(Math.min(remaining, 50), TimeUnit.MILLISECONDS)) break;
            }
            return null;
        }

        private ProcessBuilder command() throws IOException {
            var directory = new File(context.getApplicationInfo().nativeLibraryDir);
            var argv = new ArrayList<String>();
            Collections.addAll(argv, library(directory, "libproot.so"), "--kill-on-exit", "-r", "/", "-w", "/",
                    library(directory, "libprobe_musl.so"), "--library-path", directory.getAbsolutePath());
            var preload = new ArrayList<String>();
            try (var dependencies = new BufferedReader(new InputStreamReader(
                    context.getAssets().open("probe-libs.txt"), StandardCharsets.US_ASCII))) {
                for (String name; (name = dependencies.readLine()) != null;) {
                    if (!name.matches("lib[A-Za-z0-9_.+-]+\\.so")) throw new IOException("Invalid dependency basename");
                    preload.add(library(directory, name));
                }
            }
            if (!preload.isEmpty()) Collections.addAll(argv, "--preload", String.join(":", preload));
            Collections.addAll(argv, library(directory, "libprobe_node.so"), "-e", asset("probe.cjs"),
                    writer ? "writer" : "reader", id);
            if (!ProbeBuild.FILE_STORAGE) argv.add(library(directory, "libprobe_keyring.so"));
            var command = new ProcessBuilder(argv).directory(new File("/"));
            var env = command.environment();
            env.clear();
            env.put("PROOT_LOADER", library(directory, "libproot_loader.so"));
            env.put("ANDROID_ROOT", "/system");
            env.put("PATH", "/system/bin");
            env.put("LC_ALL", "C");
            return command;
        }

        private String asset(String name) throws IOException {
            // Both assets are immutable APK inputs and smaller than the per-argument Linux limit.
            try (var input = context.getAssets().open(name)) {
                var bytes = new java.io.ByteArrayOutputStream();
                var buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (bytes.size() + count > 64 * 1024) throw new IOException("Oversized probe asset");
                    bytes.write(buffer, 0, count);
                }
                return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            }
        }

        private void protocol(InputStream stream) {
            var line = new byte[128];
            int length = 0, events = 0;
            try (var input = new BufferedInputStream(stream)) {
                for (int value; (value = input.read()) != -1;) {
                    if (value != '\n') {
                        if (length < line.length) line[length++] = (byte) value;
                        continue;
                    }
                    if (events < 16 && length >= 4 && line[0] == 'S' && line[1] == '6'
                            && line[2] == '1' && line[3] == '0') {
                        String record = new String(line, 0, length, StandardCharsets.US_ASCII);
                        emit(++events == 16 ? "PROTOCOL_INVALID" : event(record));
                    }
                    length = 0;
                }
                if (length != 0 && events < 16) emit("PROTOCOL_INVALID");
            } catch (IOException truncated) {
                emit("PROTOCOL_INVALID");
            }
        }

        private void emit(String event) {
            var message = Message.obtain(null, STAGE);
            message.getData().putString("stage", event);
            send(client, message);
        }
    }

    private static String event(String line) {
        if (!line.startsWith("S610 ")) return "PROTOCOL_INVALID";
        String event = line.substring(5);
        return switch (event) {
            case "NODE_OK", "ADDON_OK", "WRITER_READY", "WRITER_RECHECK_OK", "WRITER_CLEANUP_OK",
                    "READER_CONTROL_OK", "CROSS_NOT_RETURNED", "CROSS_EXPOSED", "READER_CLEANUP_OK",
                    "FAIL INPUT", "FAIL LINUX_ABI", "FAIL ADDON_LOAD",
                    "FAIL WRITER_ENTRY", "FAIL WRITER_WRITE", "FAIL WRITER_READBACK",
                    "FAIL READER_ENTRY", "FAIL READER_WRITE", "FAIL READER_READBACK",
                    "FAIL WRITER_CONTINUATION", "FAIL WRITER_RECHECK", "FAIL CROSS_READ", "FAIL WRITER_CLEANUP",
                    "FAIL READER_CLEANUP", "WRITER_DIR_OK", "READER_DIR_OK", "FAIL WRITER_DIR",
                    "FAIL READER_DIR" -> event;
            default -> ProbeBuild.FILE_STORAGE && FILE_FAILURE.matcher(event).matches()
                    ? event : "PROTOCOL_INVALID";
        };
    }

    private static final class Stderr implements Runnable {
        final InputStream input;
        final byte[] head = new byte[2048];
        int length;

        Stderr(InputStream input) { this.input = input; }

        @Override public void run() {
            try (input) {
                var buffer = new byte[1024];
                for (int count; (count = input.read(buffer)) != -1;) {
                    int copy = Math.min(count, head.length - length);
                    if (copy > 0) {
                        System.arraycopy(buffer, 0, head, length, copy);
                        length += copy;
                    }
                }
            } catch (IOException ignored) { /* Exit and stdout carry the verdict. */ }
        }

        String summary() {
            if (length == 0) return null;
            // Report only fixed tags. Raw stderr may contain the Node source or command arguments.
            String text = new String(head, 0, length, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            var tags = new ArrayList<String>();
            if (text.contains("proot")) tags.add("PRoot");
            if (text.contains("ptrace")) tags.add("ptrace");
            if (text.contains("permission denied") || text.contains("operation not permitted")) tags.add("permission error");
            if (text.contains("exec format error") || text.contains("invalid elf")) tags.add("ELF format error");
            if (text.contains("error loading shared library") || text.contains("error relocating")) tags.add("musl linkage error");
            if (text.contains("no such file or directory")) tags.add("file not found");
            return tags.isEmpty() ? "Stderr present (content withheld)" : "Stderr mentions: " + String.join(", ", tags);
        }
    }

    private static String library(File directory, String name) {
        return new File(directory, name).getAbsolutePath();
    }

    private static Thread pump(Runnable task, String name) {
        var thread = new Thread(task, name);
        thread.start();
        return thread;
    }

    private static boolean send(Messenger endpoint, Message message) {
        try { endpoint.send(message); return true; }
        catch (RemoteException disconnected) { return false; }
    }

    private static void close(Closeable stream) {
        try { stream.close(); }
        catch (IOException ignored) { /* Process may have closed the other end. */ }
    }
}
