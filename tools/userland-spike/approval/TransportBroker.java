// SPDX-License-Identifier: Apache-2.0
package dev.lusalhi.lumynoid.prootapproval;

import android.net.InetAddresses;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/** Fixture transport only. The authority in an OPEN frame is data, not an approval. */
final class TransportBroker implements Closeable {
    private static final int MAX_BYTES = 128 * 1024;
    private final FileDescriptor pipe;
    private final String httpsHost;
    private final String wssHost;
    private final Map<Integer, Tunnel> tunnels = new HashMap<>();
    private boolean allowed;
    private int lastId;
    private int connections;
    private int privateDenials;
    private int offlineDenials;
    private boolean closed;

    TransportBroker(FileDescriptor pipe, boolean approved, String httpsHost, String wssHost) {
        this.pipe = pipe;
        allowed = approved;
        this.httpsHost = httpsHost;
        this.wssHost = wssHost;
    }

    synchronized int connections() { return connections; }
    synchronized int privateDenials() { return privateDenials; }
    synchronized int offlineDenials() { return offlineDenials; }
    synchronized boolean revoked() { return !allowed && tunnels.isEmpty(); }

    void accept(String frame) throws IOException {
        if (frame.length() > 2048) throw new IOException("Broker frame exceeds the fixture limit");
        String[] fields = frame.split(" ", -1);
        if (fields.length < 2 || !fields[1].matches("[1-8]")) throw new IOException("Invalid channel ID");
        int id = fields[1].charAt(0) - '0';
        switch (fields[0]) {
            case "OPEN" -> {
                if (fields.length != 4) throw new IOException("Invalid OPEN frame");
                open(id, fields[2], fields[3]);
            }
            case "DATA" -> {
                if (fields.length != 3) throw new IOException("Invalid DATA frame");
                Tunnel channel;
                synchronized (this) { channel = tunnels.get(id); }
                if (channel != null) channel.send(Base64.getDecoder().decode(fields[2]));
            }
            case "CLOSE" -> {
                if (fields.length != 2) throw new IOException("Invalid CLOSE frame");
                end(id);
            }
            default -> throw new IOException("Invalid broker frame type");
        }
    }

    private void open(int id, String host, String port) throws IOException {
        synchronized (this) {
            if (id <= lastId) throw new IOException("Channel ID was already used");
            lastId = id;
            if (!allowed) {
                offlineDenials++;
                reply("DENY", id, "OFFLINE");
                return;
            }
        }
        boolean isFixture = host.equals(httpsHost) || host.equals(wssHost);
        if (!isFixture) {
            String numeric = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            if (InetAddresses.isNumericAddress(numeric) && !publicAddress(InetAddresses.parseNumericAddress(numeric))) {
                synchronized (this) { privateDenials++; }
                reply("DENY", id, "PRIVATE");
            } else {
                reply("DENY", id, "TEST_HOST");
            }
            return;
        }
        InetAddress address = null;
        for (InetAddress candidate : InetAddress.getAllByName(host)) {
            if (!publicAddress(candidate)) {
                synchronized (this) { privateDenials++; }
                reply("DENY", id, "PRIVATE");
                return;
            }
            if (address == null || candidate.getAddress().length == 4) address = candidate;
        }
        if (address == null || !port.equals("443")) {
            reply("DENY", id, "DESTINATION");
            return;
        }

        Tunnel tunnel;
        synchronized (this) {
            if (!allowed) {
                reply("DENY", id, "OFFLINE");
                return;
            }
            tunnel = new Tunnel(id);
            tunnels.put(id, tunnel);
            connections++;
        }
        try {
            tunnel.socket.connect(new InetSocketAddress(address, 443), 5000);
            tunnel.socket.setSoTimeout(8000);
            reply("OPEN", id, "");
            new Thread(tunnel::receive, "probe-tunnel-" + id).start();
        } catch (IOException error) {
            end(id);
            reply("DENY", id, "CONNECT");
        }
    }

    private synchronized void reply(String status, int id, String value) throws IOException {
        if (closed) return;
        byte[] frame = (status + " " + id + (value.isEmpty() ? "" : " " + value) + "\n")
                .getBytes(StandardCharsets.US_ASCII);
        try {
            var writable = new StructPollfd();
            writable.fd = pipe;
            writable.events = (short) OsConstants.POLLOUT;
            if (Os.poll(new StructPollfd[] {writable}, 1000) != 1
                    || (writable.revents & OsConstants.POLLOUT) == 0) {
                throw new IOException("Broker reply pipe did not become writable");
            }
            if (Os.write(pipe, frame, 0, frame.length) != frame.length) {
                throw new IOException("Incomplete broker reply");
            }
        } catch (ErrnoException error) {
            throw new IOException("Could not send the broker reply", error);
        }
    }

    private synchronized void end(int id) throws IOException {
        Tunnel tunnel = tunnels.remove(id);
        if (tunnel != null) tunnel.socket.close();
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        allowed = false;
        closed = true;
        IOException failure = null;
        for (Tunnel tunnel : tunnels.values()) {
            try {
                tunnel.socket.close();
            } catch (IOException error) {
                if (failure == null) failure = error;
                else failure.addSuppressed(error);
            }
        }
        tunnels.clear();
        if (failure != null) throw failure;
    }

    private final class Tunnel {
        final int id;
        final Socket socket = new Socket(Proxy.NO_PROXY);
        int sent;

        Tunnel(int id) { this.id = id; }

        void send(byte[] bytes) throws IOException {
            if (bytes.length == 0 || bytes.length > 1024 || (sent += bytes.length) > MAX_BYTES) {
                throw new IOException("Outgoing fixture channel exceeded its limit");
            }
            socket.getOutputStream().write(bytes);
        }

        void receive() {
            try (Socket open = socket; var input = open.getInputStream()) {
                byte[] buffer = new byte[1024];
                int received = 0;
                for (int count; (count = input.read(buffer)) >= 0;) {
                    received += count;
                    if (received > MAX_BYTES) throw new IOException("Incoming fixture channel exceeded its limit");
                    var data = count == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, count);
                    reply("DATA", id, Base64.getEncoder().encodeToString(data));
                }
                reply("EOF", id, "");
            } catch (IOException error) {
                try { reply("DENY", id, "IO"); }
                catch (IOException ignored) { /* Fixture deadline closes both sides. */ }
            } finally {
                synchronized (TransportBroker.this) { tunnels.remove(id); }
            }
        }
    }

    static boolean publicAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
        if (bytes.length == 4) {
            return !(a == 0 || a == 10 || a == 127 || a >= 224
                    || a == 100 && b >= 64 && b <= 127 || a == 169 && b == 254
                    || a == 172 && b >= 16 && b <= 31 || a == 192 && (b == 168 || b == 0 && c <= 2 || b == 88 && c == 99)
                    || a == 198 && (b == 18 || b == 19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113);
        }
        return a >= 0x20 && a <= 0x3f
                && !(a == 0x20 && b == 1 && (c < 2 || c == 0x0d && (bytes[3] & 255) == 0xb8))
                && !(a == 0x20 && b == 2) && !(a == 0x3f && b == 0xff && c < 0x10);
    }
}
