package io.chartroom.adxpatch;

import android.os.SystemClock;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class RoomDiscovery {
    private static final byte[] QUERY = "ADX-LAN-ROOMS-1".getBytes(StandardCharsets.US_ASCII);
    private static final String REPLY = "ADX-LAN-HTTPS-1";

    static List<Listing> find(String configured, String pin) throws Exception {
        List<Listing> rooms = new ArrayList<>();
        Exception configuredError = null;
        if (!configured.isEmpty()) {
            try {
                if (list(configured, pin, rooms)) return rooms;
            } catch (Exception error) {
                if (pin.isEmpty()) throw error;
                configuredError = error;
            }
        }
        if (!rooms.isEmpty()) return rooms;
        int port = configured.isEmpty() ? 8766 : new URI(configured).getPort();
        if (port == -1) port = 443;
        for (String alternate : broadcast(port)) {
            if (alternate.equals(configured) || (alternate + "/").equals(configured)) continue;
            try {
                list(alternate, pin, rooms);
                configuredError = null;
            } catch (Exception ignored) {
                // Discovery announcements carry no trust. Only a pinned HTTPS connection can list rooms.
            }
        }
        if (rooms.isEmpty() && configuredError != null) throw configuredError;
        return rooms;
    }

    private static boolean list(String origin, String pin, List<Listing> rooms) throws Exception {
        RoomClient client = new RoomClient(origin, pin, 1800, 1800);
        JSONArray found = client.rooms().getJSONArray("rooms");
        for (int i = 0; i < found.length(); i++) {
            JSONObject listing = found.getJSONObject(i);
            if (listing.getString("code").matches("[0-9]{4}")) rooms.add(new Listing(origin, listing));
        }
        return client.isCloud();
    }

    private static Set<String> broadcast(int port) {
        Set<String> origins = new LinkedHashSet<>();
        if (port < 1 || port > 65535) return origins;
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.setBroadcast(true);
            Set<InetAddress> destinations = new LinkedHashSet<>();
            destinations.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> adapters = NetworkInterface.getNetworkInterfaces();
            while (adapters != null && adapters.hasMoreElements()) {
                NetworkInterface adapter = adapters.nextElement();
                if (!adapter.isUp() || adapter.isLoopback()) continue;
                for (InterfaceAddress address : adapter.getInterfaceAddresses()) {
                    if (address.getBroadcast() != null) destinations.add(address.getBroadcast());
                }
            }
            for (InetAddress destination : destinations) {
                try { probe.send(new DatagramPacket(QUERY, QUERY.length, destination, port)); }
                catch (java.io.IOException ignored) { }
            }
            long end = SystemClock.elapsedRealtime() + 700;
            byte[] data = new byte[64];
            while (origins.size() < 4) {
                int remaining = (int) (end - SystemClock.elapsedRealtime());
                if (remaining <= 0) break;
                probe.setSoTimeout(remaining);
                DatagramPacket response = new DatagramPacket(data, data.length);
                probe.receive(response);
                if (response.getPort() == port && REPLY.equals(new String(data, 0, response.getLength(),
                        StandardCharsets.US_ASCII))) {
                    origins.add("https://" + response.getAddress().getHostAddress() + ":" + port);
                }
            }
        } catch (SocketTimeoutException ignored) {
            // End of this discovery window.
        } catch (Exception ignored) {
            // Some VPNs and emulator networks do not carry broadcast packets.
        }
        return origins;
    }

    static final class Listing {
        final String origin;
        final String code;
        final String host;
        final String type;
        final String song;
        final int players;

        Listing(String origin, JSONObject listing) throws Exception {
            this.origin = origin;
            code = listing.getString("code");
            type = listing.optString("roomType", "");
            host = listing.optString("host");
            song = listing.optString("song", listing.optString("title", "尚未选谱"));
            players = listing.getInt("players");
        }

        String label() {
            return code + "  ·  " + (host.isEmpty() ? "" : host + "  ·  ") + song + "  ·  " + players + " 人";
        }
    }
}
