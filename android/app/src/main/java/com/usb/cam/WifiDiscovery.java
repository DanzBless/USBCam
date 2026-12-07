package com.usb.cam;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Discovers USBCam PC receivers on the local Wi-Fi network via UDP port 8421.
 * Sends periodic discovery probes and listens for PC beacons / probe replies.
 */
final class WifiDiscovery {

    private static final String TAG = "WifiDiscovery";
    private static final long STALE_MS = 9000L;

    static final class PcEndpoint {
        final String name;
        final String ip;
        final int port;
        long lastSeenMs;

        PcEndpoint(String name, String ip, int port, long lastSeenMs) {
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.lastSeenMs = lastSeenMs;
        }
    }

    interface Listener {
        void onPeersUpdated(List<PcEndpoint> peers);
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, PcEndpoint> peers = new LinkedHashMap<>();
    private volatile Listener listener;
    private DatagramSocket socket;
    private Thread listenThread;
    private Thread probeThread;

    void setListener(Listener l) {
        this.listener = l;
    }

    synchronized void start() {
        if (running.getAndSet(true)) return;
        try {
            socket = new DatagramSocket(StreamConfig.DISCOVERY_PORT);
            socket.setBroadcast(true);
            socket.setSoTimeout(1000);
        } catch (IOException e) {
            // Port might already be bound; fall back to ephemeral port for active probing.
            Log.w(TAG, "bind discovery port failed, using ephemeral: " + e.getMessage());
            try {
                socket = new DatagramSocket();
                socket.setBroadcast(true);
                socket.setSoTimeout(1000);
            } catch (IOException ex) {
                Log.e(TAG, "cannot open discovery socket", ex);
                running.set(false);
                return;
            }
        }

        listenThread = new Thread(this::listenLoop, "wifi-discovery-rx");
        listenThread.setDaemon(true);
        listenThread.start();

        probeThread = new Thread(this::probeLoop, "wifi-discovery-tx");
        probeThread.setDaemon(true);
        probeThread.start();
    }

    synchronized void stop() {
        running.set(false);
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    List<PcEndpoint> getPeersSnapshot() {
        synchronized (peers) {
            return new ArrayList<>(peers.values());
        }
    }

    void triggerProbeNow() {
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        Thread t = new Thread(() -> sendProbes(s), "wifi-probe-once");
        t.setDaemon(true);
        t.start();
    }

    private void listenLoop() {
        byte[] buf = new byte[1024];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (running.get()) {
            DatagramSocket s = socket;
            if (s == null || s.isClosed()) break;
            try {
                pkt.setLength(buf.length);
                s.receive(pkt);
                String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(),
                        StandardCharsets.UTF_8).trim();
                handlePacket(msg, pkt.getAddress().getHostAddress());
            } catch (SocketTimeoutException ignored) {
                pruneStale();
            } catch (IOException e) {
                if (running.get()) Log.d(TAG, "discovery rx: " + e.getMessage());
            }
        }
    }

    private void probeLoop() {
        while (running.get()) {
            DatagramSocket s = socket;
            if (s == null || s.isClosed()) break;
            sendProbes(s);
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                break;
            }
        }
    }

    private void sendProbes(DatagramSocket s) {
        byte[] probe = "USBCAM_DISCOVER\n".getBytes(StandardCharsets.UTF_8);
        List<InetAddress> targets = getBroadcastAddresses();
        for (InetAddress addr : targets) {
            try {
                DatagramPacket p = new DatagramPacket(probe, probe.length, addr, StreamConfig.DISCOVERY_PORT);
                s.send(p);
            } catch (IOException ignored) {}
        }
    }

    private void handlePacket(String msg, String senderIp) {
        // Expected format: USBCAM_PC|<hostname>|<port>|<comma-separated-ips>
        if (!msg.startsWith("USBCAM_PC|")) return;
        String[] parts = msg.split("\\|", -1);
        if (parts.length < 3) return;
        String name = parts[1].isEmpty() ? senderIp : parts[1];
        int port = StreamConfig.PORT;
        try {
            port = Integer.parseInt(parts[2].trim());
        } catch (NumberFormatException ignored) {}

        // Prefer the actual UDP source IP since it is guaranteed reachable on the phone's subnet.
        String ip = senderIp;
        if ((ip == null || ip.isEmpty() || ip.startsWith("127.")) && parts.length >= 4) {
            for (String candidate : parts[3].split(",")) {
                candidate = candidate.trim();
                if (!candidate.isEmpty() && !candidate.startsWith("127.")) {
                    ip = candidate;
                    break;
                }
            }
        }
        if (ip == null || ip.isEmpty() || ip.startsWith("127.")) return;

        long now = System.currentTimeMillis();
        boolean changed;
        synchronized (peers) {
            PcEndpoint existing = peers.get(ip);
            if (existing == null) {
                peers.put(ip, new PcEndpoint(name, ip, port, now));
                changed = true;
            } else {
                changed = !existing.name.equals(name) || existing.port != port;
                existing.lastSeenMs = now;
            }
        }
        if (changed) notifyListener();
    }

    private void pruneStale() {
        long now = System.currentTimeMillis();
        boolean changed = false;
        synchronized (peers) {
            Iterator<Map.Entry<String, PcEndpoint>> it = peers.entrySet().iterator();
            while (it.hasNext()) {
                if (now - it.next().getValue().lastSeenMs > STALE_MS) {
                    it.remove();
                    changed = true;
                }
            }
        }
        if (changed) notifyListener();
    }

    private void notifyListener() {
        Listener l = listener;
        if (l != null) l.onPeersUpdated(getPeersSnapshot());
    }

    private static List<InetAddress> getBroadcastAddresses() {
        List<InetAddress> list = new ArrayList<>();
        try {
            list.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    if (nif.isLoopback() || !nif.isUp()) continue;
                    for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                        InetAddress bcast = ia.getBroadcast();
                        if (bcast != null && !list.contains(bcast)) {
                            list.add(bcast);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return list;
    }

    /** Returns the phone's current non-loopback IPv4 address (Wi-Fi / hotspot), or null. */
    static String getLocalIpAddress(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null) {
                    int ip = wi.getIpAddress();
                    if (ip != 0) {
                        return String.format("%d.%d.%d.%d",
                                (ip & 0xff), (ip >> 8 & 0xff), (ip >> 16 & 0xff), (ip >> 24 & 0xff));
                    }
                }
            }
        } catch (Exception ignored) {}

        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface nif : Collections.list(ifaces)) {
                    if (nif.isLoopback() || !nif.isUp()) continue;
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            return addr.getHostAddress();
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}
