package com.samuelfalk.rokuremote;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.MulticastSocket;
import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * RokuDiscovery performs SSDP discovery to find Roku ECP devices on the local network.
 *
 * <p>Uses Simple Service Discovery Protocol (SSDP) to locate Roku TVs by sending
 * M-SEARCH requests to the multicast group 239.255.255.250:1900. Roku devices
 * respond with HTTP-like packets containing a LOCATION header pointing to their
 * ECP service URL.
 *
 * <p>This class is intentionally dependency-free, using only Android and Java standard library.
 * The public API is designed to be called from MainActivity's background thread.
 */
public class RokuDiscovery {

    private static final String TAG = "RokuDiscovery";
    
    // SSDP multicast group and port for Roku ECP service discovery
    // This is the standard UPnP multicast address used by Roku devices
    private static final String SSDP_MULTICAST_GROUP = "239.255.255.250";
    private static final int SSDP_MULTICAST_PORT = 1900;
    
    // SSDP search target for Roku ECP service
    // Only devices answering this ST header are considered Roku devices
    private static final String SSDP_SEARCH_TARGET = "urn:roku-com:service:ecp:1";
    
    // SSDP M-SEARCH request packet with CRLF line endings
    // The blank line at the end is required by HTTP/1.1 specification
    private static final String MSEARCH_REQUEST =
            "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 3\r\n" +
            "ST: urn:roku-com:service:ecp:1\r\n" +
            "\r\n";
    
    // Listen duration after first send to allow devices time to respond
    // UDP is lossy and devices may need time to process and reply
    private static final long LISTEN_DURATION_MS = 4000;
    
    // Time between repeated M-SEARCH sends to handle UDP packet loss
    // Three attempts cover most cases without excessive delay
    private static final long RETRY_DELAY_MS = 700;
    
    // Timeout for each receive operation to prevent indefinite blocking
    // Set to 500ms to balance responsiveness with allowing slow devices to reply
    private static final int SOCKET_TIMEOUT_MS = 500;

    /**
     * Scans the local network for Roku ECP devices using SSDP discovery.
     *
     * <p>This method is blocking and should be called from a background thread.
     * It performs the following steps:
     * <ul>
     *   <li>Acquires a multicast lock to allow receiving multicast packets</li>
     *   <li>Sends the M-SEARCH request 3 times, ~700ms apart, to handle UDP loss</li>
     *   <li>Listens for ~4 seconds for responses from Roku devices</li>
     *   <li>Parses responses to extract device hosts from LOCATION headers</li>
     *   <li>Returns de-duplicated list of discovered hosts</li>
     * </ul>
     *
     * <p>Returns a list of host strings (IP addresses or hostnames) without
     * port or scheme. Returns an empty list on any failure, but includes
     * any hosts discovered before the failure occurred.
     *
     * @param ctx Android context (needed for WifiManager access)
     * @return List of discovered Roku device hosts, de-duplicated and ordered by first discovery
     */
    public static List<String> scanHosts(Context ctx) {
        try {
            // Acquire multicast lock before any network operations
            // Without this lock, Android filters out multicast packets by default,
            // causing the scan to hear nothing and appear as "no TVs exist"
            WifiManager wifiManager = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock multicastLock = null;
            
            // Only acquire lock if WifiManager is available
            // Some devices/emulators work without it, but acquiring is required for proper operation
            if (wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("rokuremote:ssdp");
                // SetReferenceCounted(false) is crucial: it prevents automatic release
                // when the lock goes out of scope. A leaked lock holds Wi-Fi radio in
                // multicast mode and drains battery significantly.
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            
            try {
                return performDiscovery(multicastLock);
            } finally {
                // Always release the lock in finally block to prevent leaks
                // This ensures Wi-Fi radio is released even if an exception occurs
                if (multicastLock != null) {
                    multicastLock.release();
                }
            }
        } catch (Exception e) {
            // Log the error but return empty list on any failure
            Log.e(TAG, "SSDP discovery failed", e);
            return Collections.emptyList();
        }
    }

    /**
     * Performs the actual SSDP discovery, given that multicast lock is acquired.
     *
     * @param multicastLock the acquired multicast lock (assumed non-null)
     * @return List of discovered Roku device hosts
     * @throws Exception if a critical error occurs
     */
    private static List<String> performDiscovery(WifiManager.MulticastLock multicastLock) throws Exception {
        // Use a set to track discovered hosts and prevent duplicates
        // A Roku device answers all 3 M-SEARCH sends, so we expect multiple identical replies
        Set<String> discoveredHosts = new HashSet<>();
        // Use a list to maintain order of first discovery (insertion order)
        List<String> orderedHosts = new ArrayList<>();
        
        // The socket must be a MulticastSocket: joinGroup/leaveGroup do
        // not exist on a plain DatagramSocket. Port 0 = an ephemeral
        // local port; SSDP replies are unicast back to the sender's
        // port, so there is no need to fight other UPnP apps over 1900.
        MulticastSocket socket = new MulticastSocket(0);

        // Declared outside the try so the finally block can leave the
        // group with the same address object.
        InetAddress group = null;

        try {
            socket.setReuseAddress(true);

            // Join the SSDP multicast group: on some stacks a socket
            // only hears multicast traffic for groups it has joined.
            group = InetAddress.getByName(SSDP_MULTICAST_GROUP);
            socket.joinGroup(group);
            
            // Get the multicast address we're bound to for constructing packets
            InetAddress localAddress = socket.getLocalAddress();
            
            // Send the M-SEARCH request 3 times with ~700ms intervals between each
            // UDP is inherently lossy, and a Roku device that misses the only copy
            // would silently never appear. Three sends cost nothing and make a miss unlikely.
            for (int attempt = 0; attempt < 3; attempt++) {
                if (attempt > 0) {
                    Thread.sleep(RETRY_DELAY_MS);
                }
                
                sendMSearch(socket, localAddress);
            }
            
            // The listening deadline starts only now, after the sends:
            // starting it earlier would let the send sleeps eat the
            // window, and a TV that waits (SSDP lets a device delay its
            // reply by up to MX seconds) could answer after we stopped
            // listening. Sends (~1.4s) + this window ~= 4.6s total.
            long deadline = System.currentTimeMillis() + LISTEN_DURATION_MS;

            // Listen for responses until the deadline is reached
            byte[] buffer = new byte[4096];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            
            while (System.currentTimeMillis() < deadline) {
                try {
                    socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                    socket.receive(packet);
                    
                    // Parse the response and extract the host from LOCATION header
                    String host = parseResponse(new String(packet.getData(), 0, packet.getLength()));
                    if (host != null) {
                        discoveredHosts.add(host);
                        // Maintain insertion order: add only if not already in list
                        if (!orderedHosts.contains(host)) {
                            orderedHosts.add(host);
                        }
                    }
                } catch (java.net.SocketTimeoutException e) {
                    // Expected timeout - continue listening until deadline
                    continue;
                }
            }
            
            return orderedHosts;
        } finally {
            // Leave the group before closing; a failure here must not
            // mask the scan result or escape - the socket is closing
            // anyway, which drops the membership with it.
            try {
                if (group != null) socket.leaveGroup(group);
            } catch (Exception ignored) {
            }
            socket.close();
        }
    }

    /**
     * Sends an M-SEARCH SSDP request to the multicast group.
     *
     * @param socket the UDP socket to use
     * @param localAddress the local address the socket is bound to
     */
    private static void sendMSearch(MulticastSocket socket, InetAddress localAddress) {
        try {
            byte[] requestBytes = MSEARCH_REQUEST.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            DatagramPacket packet = new DatagramPacket(
                    requestBytes, requestBytes.length,
                    InetAddress.getByName(SSDP_MULTICAST_GROUP),
                    SSDP_MULTICAST_PORT);
            
            // Send to the multicast group; Android will handle routing
            socket.send(packet);
        } catch (Exception e) {
            Log.w(TAG, "Failed to send M-SEARCH", e);
        }
    }

    /**
     * Parses an SSDP response packet to extract the device host.
     *
     * <p>Extracts the host from the LOCATION header, parsing it case-insensitively.
     * The host is extracted from the full URL (scheme and port stripped).
     *
     * <p>Only accepts packets where the ST (search target) header contains "roku"
     * to filter out non-Roku UPnP devices that might respond to the broadcast.
     *
     * <p>Ignores packets with malformed LOCATION headers - one bad packet from
     * another UPnP gadget should not fail the entire scan.
     *
     * @param response the SSDP response packet content
     * @return the host string (IP or hostname) if valid, null otherwise
     */
    private static String parseResponse(String response) {
        if (response == null || response.isEmpty()) {
            return null;
        }
        
        // Split into lines and find relevant headers
        String location = null;
        boolean stMatchesRoku = false;
        String[] lines = response.split("\r?\n");
        for (String line : lines) {
            line = line.trim();
            // Header names are matched case-insensitively: HTTP/SSDP
            // header names are case-insensitive, and a TV answering
            // "location:" or "st:" is the same TV.
            String lower = line.toLowerCase();

            // Check for ST header - verify it's the Roku ECP service
            // The ST header identifies what service we're searching for
            if (lower.startsWith("st:")) {
                String stValue = line.substring(3).trim();
                // Only accept responses from devices advertising Roku services
                // This filters out random UPnP devices that answer generic SSDP queries
                if (stValue != null && stValue.toLowerCase().contains("roku")) {
                    stMatchesRoku = true;
                }
            }
            // Check for LOCATION header - this is the device's ECP URL
            else if (lower.startsWith("location:")) {
                location = line.substring(9).trim();
            }
        }
        
        // Must have both matching ST and valid LOCATION
        if (!stMatchesRoku || location == null || location.isEmpty()) {
            return null;
        }
        
        // Parse the URL to extract host (scheme and port stripped)
        try {
            URL url = new URL(location);
            String host = url.getHost();
            
            // Validate we got a proper host
            if (host != null && !host.isEmpty()) {
                return host;
            }
        } catch (Exception e) {
            // Malformed URL - ignore this packet
            // One malformed packet from another device must not fail the scan
            Log.w(TAG, "Failed to parse LOCATION: " + location, e);
            return null;
        }
        
        return null;
    }
}
