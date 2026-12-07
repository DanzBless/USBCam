package com.usb.cam;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Connects to the PC listener either over USB (`127.0.0.1:PORT` via `adb reverse`)
 * or over Wi-Fi (`wifiHost:wifiPort`), pushes framed video packets, and reads
 * lightweight remote-control commands back from the PC.
 *
 * Frame dropping is codec-aware:
 * - JPEG: always keeps only the newest frame.
 * - H.264 / HEVC: never drops SPS/PPS/VPS config packets; if the network falls
 *   behind, flushes delta frames, requests an immediate IDR sync frame, and
 *   resumes cleanly on the next keyframe (zero green artifacts, zero latency creep).
 */
final class FrameSender {

    interface Listener {
        void onStateChange(boolean connected, String transport, String target);
        void onRequestKeyframe();
        void onCommand(String commandLine);
    }

    private static final class Packet {
        final byte[] data;
        final boolean isConfig;
        final boolean isKeyframe;
        final boolean isEncoded;
        final boolean isMeta;

        Packet(byte[] data, boolean isConfig, boolean isKeyframe, boolean isEncoded, boolean isMeta) {
            this.data = data;
            this.isConfig = isConfig;
            this.isKeyframe = isKeyframe;
            this.isEncoded = isEncoded;
            this.isMeta = isMeta;
        }
    }

    private final BlockingQueue<Packet> inbox = new ArrayBlockingQueue<>(10);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Listener listener;

    private volatile int connMode = StreamConfig.DEFAULT_CONN_MODE;
    private volatile String wifiHost = "";
    private volatile int wifiPort = StreamConfig.PORT;

    private volatile byte[] latestConfigPacket = null;
    private volatile byte[] latestMetaPacket = null;
    private volatile boolean waitingForKeyframe = false;
    private volatile boolean connectedNow = false;

    private Socket socket;
    private volatile boolean reconnectRequested = false;

    void setListener(Listener l) {
        listener = l;
    }

    boolean isRunning() {
        return running.get();
    }

    boolean isConnected() {
        return connectedNow;
    }

    synchronized void setTarget(int mode, String host, int port) {
        String cleanHost = host == null ? "" : host.trim();
        int cleanPort = port > 0 ? port : StreamConfig.PORT;
        boolean changed = (mode != connMode) || !cleanHost.equals(wifiHost) || (cleanPort != wifiPort);
        connMode = mode;
        wifiHost = cleanHost;
        wifiPort = cleanPort;
        if (changed && running.get()) {
            reconnect();
        }
    }

    /** Force dropping the current connection and re-evaluating USB/Wi-Fi target. */
    synchronized void reconnect() {
        reconnectRequested = true;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /** Clear cached config & queued frames (called when switching codec/resolution/camera). */
    void resetStream(boolean clearCodecConfig) {
        if (clearCodecConfig) {
            latestConfigPacket = null;
        }
        waitingForKeyframe = false;
        inbox.clear();
    }

    void offerCodecConfig(byte[] packet) {
        latestConfigPacket = packet;
        // Ensure config packet is never lost due to full queue.
        if (!inbox.offer(new Packet(packet, true, true, true, false))) {
            inbox.clear();
            inbox.offer(new Packet(packet, true, true, true, false));
        }
    }

    void offerMeta(byte[] packet) {
        latestMetaPacket = packet;
        inbox.offer(new Packet(packet, false, false, false, true));
    }

    void offerJpeg(byte[] packet) {
        if (!inbox.offer(new Packet(packet, false, true, false, false))) {
            inbox.clear();
            inbox.offer(new Packet(packet, false, true, false, false));
        }
    }

    void offerEncodedFrame(byte[] packet, boolean isKeyframe) {
        if (waitingForKeyframe) {
            if (!isKeyframe) return;
            waitingForKeyframe = false;
        }
        Packet pkt = new Packet(packet, false, isKeyframe, true, false);
        if (!inbox.offer(pkt)) {
            // Queue backed up (slow Wi-Fi): preserve any pending config/meta, drop stale P-frames.
            Packet configKeep = null;
            for (Packet p : inbox) {
                if (p.isConfig) configKeep = p;
            }
            inbox.clear();
            if (configKeep != null) {
                inbox.offer(configKeep);
            }
            if (isKeyframe) {
                inbox.offer(pkt);
            } else {
                waitingForKeyframe = true;
                Listener l = listener;
                if (l != null) l.onRequestKeyframe();
            }
        }
    }

    synchronized void start() {
        if (running.getAndSet(true)) return;
        Thread t = new Thread(this::loop, "frame-sender");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running.set(false);
        inbox.clear();
        synchronized (this) {
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) {}
                socket = null;
            }
        }
    }

    private void loop() {
        while (running.get()) {
            reconnectRequested = false;
            Socket s = null;
            String activeTransport = null;
            String activeTarget = null;
            try {
                ConnectionAttempt attempt = openTargetSocket();
                if (attempt == null) {
                    notifyState(false, null, null);
                    sleepIdle();
                    continue;
                }
                s = attempt.socket;
                activeTransport = attempt.transport;
                activeTarget = attempt.target;
                synchronized (this) { socket = s; }
                connectedNow = true;
                notifyState(true, activeTransport, activeTarget);

                startCommandReader(s);
                sendLoop(s);
            } catch (IOException | InterruptedException ignored) {
                // Normal disconnect or reconnect request
            } finally {
                connectedNow = false;
                if (s != null) try { s.close(); } catch (IOException ignored) {}
                synchronized (this) { socket = null; }
                notifyState(false, null, null);
            }
            if (!running.get()) break;
            if (!reconnectRequested) {
                sleepIdle();
            }
        }
    }

    private static final class ConnectionAttempt {
        final Socket socket;
        final String transport;
        final String target;

        ConnectionAttempt(Socket socket, String transport, String target) {
            this.socket = socket;
            this.transport = transport;
            this.target = target;
        }
    }

    private ConnectionAttempt openTargetSocket() {
        int mode = connMode;
        String host = wifiHost;
        int port = wifiPort;

        if (mode == StreamConfig.CONN_USB || mode == StreamConfig.CONN_AUTO) {
            Socket usb = tryConnect("127.0.0.1", StreamConfig.PORT, mode == StreamConfig.CONN_AUTO ? 350 : 1200);
            if (usb != null) {
                return new ConnectionAttempt(usb, "USB", "127.0.0.1:" + StreamConfig.PORT);
            }
        }
        if ((mode == StreamConfig.CONN_WIFI || mode == StreamConfig.CONN_AUTO)
                && host != null && !host.isEmpty()) {
            Socket wifi = tryConnect(host, port, 1200);
            if (wifi != null) {
                return new ConnectionAttempt(wifi, "Wi-Fi", host + ":" + port);
            }
        }
        return null;
    }

    private Socket tryConnect(String host, int port, int timeoutMs) {
        if (!running.get() || reconnectRequested) return null;
        Socket s = null;
        try {
            s = new Socket();
            s.bind(null);
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setTcpNoDelay(true);
            s.setSendBufferSize(256 * 1024);
            s.setSoTimeout(0);
            return s;
        } catch (IOException e) {
            if (s != null) try { s.close(); } catch (IOException ignored) {}
            return null;
        }
    }

    private void startCommandReader(Socket s) {
        Thread cmdThread = new Thread(() -> {
            try {
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while (running.get() && !s.isClosed() && (line = br.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) {
                        Listener l = listener;
                        if (l != null) l.onCommand(line);
                    }
                }
            } catch (IOException ignored) {}
        }, "pc-cmd-reader");
        cmdThread.setDaemon(true);
        cmdThread.start();
    }

    private void sendLoop(Socket s) throws IOException, InterruptedException {
        OutputStream out = s.getOutputStream();
        ByteBuffer len = ByteBuffer.allocate(StreamConfig.HEADER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);

        // Immediately send latest codec config + metadata, and request a fresh IDR keyframe.
        byte[] cfg = latestConfigPacket;
        if (cfg != null) {
            writePacket(out, len, cfg);
        }
        byte[] meta = latestMetaPacket;
        if (meta != null) {
            writePacket(out, len, meta);
        }
        Listener l = listener;
        if (l != null) l.onRequestKeyframe();

        while (running.get() && !reconnectRequested) {
            Packet pkt = inbox.poll(250, TimeUnit.MILLISECONDS);
            if (pkt == null) continue;

            // For JPEG, drain to the latest JPEG so latency never builds up.
            if (!pkt.isEncoded && !pkt.isMeta && !pkt.isConfig) {
                while (!inbox.isEmpty()) {
                    Packet next = inbox.peek();
                    if (next != null && !next.isEncoded && !next.isMeta && !next.isConfig) {
                        inbox.poll();
                        pkt = next;
                    } else {
                        break;
                    }
                }
            }

            writePacket(out, len, pkt.data);
            out.flush();
        }
    }

    private static void writePacket(OutputStream out, ByteBuffer len, byte[] data) throws IOException {
        len.clear();
        len.putInt(data.length);
        out.write(len.array());
        out.write(data);
    }

    private void sleepIdle() {
        try {
            inbox.poll(450, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
    }

    private void notifyState(boolean connected, String transport, String target) {
        Listener l = listener;
        if (l != null) l.onStateChange(connected, transport, target);
    }
}
