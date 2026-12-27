// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.system.Os;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Publishes active IP prefixes, next-hop gateways, and DNS servers across both the underlying
 * default network and any active TUN VPN or 464XLAT CLAT link, which an app UID cannot read from
 * Linux's routing tables. Keeps one subscription across panel reconnections and activity recreation.
 */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    // Writers hold NetworkLink.class. A diagnostics dialog can compare
    // generations without blocking on route publication or retaining a
    // Network object, an address, or a name.
    private static volatile long defaultGeneration;

    static long defaultGeneration() { return defaultGeneration; }

    private final ConnectivityManager cm;
    private final File file;
    private final File lockFile;
    private RandomAccessFile lockRaf;
    private FileLock publisherLock;
    private Network defaultNetwork;
    private LinkProperties defaultProperties;
    private final LinkedHashSet<Network> vpnNetworks = new LinkedHashSet<>();
    private final HashMap<Network, NetworkCapabilities> capabilities = new HashMap<>();
    private final HashMap<Network, LinkProperties> vpnLinks = new HashMap<>();
    private List<LinkSnapshot> publishedLinks;
    private Network publishedPrimary;
    private int pathGeneration = ThreadLocalRandom.current().nextInt();

    // The default and VPN subscriptions can refer to the same Network.
    // Drop the old snapshot only when neither subscription still owns it.
    private void forgetIfInactive(Network network) {
        if (network != null && !network.equals(defaultNetwork) && !vpnNetworks.contains(network)) {
            capabilities.remove(network);
            vpnLinks.remove(network);
        }
    }

    private LinkProperties properties(Network network) {
        // A synchronous query in a callback can return the old DNS, route or
        // MTU. Use it only for the initial snapshot before the first callback.
        return vpnLinks.containsKey(network) ? vpnLinks.get(network) : cm.getLinkProperties(network);
    }

    private final ConnectivityManager.NetworkCallback vpnCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this || !vpnNetworks.contains(network)) return;
                vpnLinks.put(network, properties);
                refreshAll();
            }
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this || !vpnNetworks.contains(network)) return;
                capabilities.put(network, caps);
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                if (!vpnNetworks.remove(network)) return;
                vpnLinks.remove(network);
                forgetIfInactive(network);
                refreshAll();
            }
        }
    };

    private NetworkLink(ConnectivityManager cm, File home) {
        this.cm = cm;
        this.file = new File(home, "network-v4");
        this.lockFile = new File(home, "network-dns.lock");
    }

    private void acquireLock() {
        try {
            lockRaf = new RandomAccessFile(lockFile, "rw");
            FileChannel ch = lockRaf.getChannel();
            publisherLock = ch.tryLock();
            if (publisherLock == null) {
                releaseLock();
                Log.w("iDroid", "Cannot lock network-dns.lock: already held");
            }
        } catch (IOException | RuntimeException e) {
            releaseLock();
            Log.w("iDroid", "Cannot lock network-dns.lock", e);
        }
    }

    private void releaseLock() {
        if (publisherLock != null) {
            try { publisherLock.release(); } catch (IOException | RuntimeException ignored) { }
            publisherLock = null;
        }
        if (lockRaf != null) {
            try { lockRaf.close(); } catch (IOException ignored) { }
            lockRaf = null;
        }
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) {
                try { cm.unregisterNetworkCallback(current); } catch (RuntimeException ignored) { }
                try { cm.unregisterNetworkCallback(current.vpnCallback); } catch (RuntimeException ignored) { }
                current.releaseLock();
            }
            current = new NetworkLink(cm, home);
            ++defaultGeneration;
            cm.registerDefaultNetworkCallback(current);
            NetworkRequest vpnReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            try {
                cm.registerNetworkCallback(vpnReq, current.vpnCallback);
            } catch (RuntimeException unavailable) {
                // Keep Android's UID-scoped default (which may itself be a
                // VPN). Never substitute another transport or public resolver.
                Log.w("iDroid", "Additional VPN monitoring unavailable", unavailable);
            }
            if (current.defaultNetwork == null) {
                current.defaultNetwork = cm.getActiveNetwork();
                if (current.defaultNetwork != null) {
                    try { current.defaultProperties = cm.getLinkProperties(current.defaultNetwork); }
                    catch (RuntimeException ignored) { }
                }
            }
            current.refreshAll();
            current.acquireLock();
        } catch (RuntimeException e) {
            if (current != null) {
                try { cm.unregisterNetworkCallback(current); } catch (RuntimeException ignored) { }
                try { cm.unregisterNetworkCallback(current.vpnCallback); } catch (RuntimeException ignored) { }
                current.releaseLock();
            }
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    @Override public void onAvailable(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            Network previous = defaultNetwork;
            if (!network.equals(defaultNetwork)) {
                ++defaultGeneration;
                defaultProperties = null;
            }
            defaultNetwork = network;
            forgetIfInactive(previous);
            refreshAll();
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(defaultNetwork)) return;
            // As with capabilities, the callback can be newer than a synchronous query.
            defaultProperties = properties;
            refreshAll();
        }
    }

    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(defaultNetwork)) return;
            capabilities.put(network, caps);
            refreshAll();
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(defaultNetwork)) return;
            ++defaultGeneration;
            defaultNetwork = null;
            defaultProperties = null;
            forgetIfInactive(network);
            refreshAll();
        }
    }

    private static boolean isUsableRoute(RouteInfo r) {
        return Build.VERSION.SDK_INT < 33 || r.getType() == RouteInfo.RTN_UNICAST;
    }

    private static boolean unicastV6(InetAddress ip) {
        return ip instanceof Inet6Address && !ip.isAnyLocalAddress() && !ip.isLoopbackAddress()
                && !ip.isLinkLocalAddress() && !ip.isMulticastAddress();
    }

    // A link-local address alone says nothing about Internet connectivity.
    // ikernel checks the effective path for this app before advertising it.
    private static RouteInfo defaultV6(LinkProperties lp, boolean selectedVpn) {
        if (lp == null) return null;
        boolean source = false;
        for (LinkAddress item : lp.getLinkAddresses()) {
            if (unicastV6(item.getAddress())) { source = true; break; }
        }
        if (!source) return null;
        RouteInfo first = null, global = null;
        // A selected VPN can explicitly cover IANA's 2000::/3 global
        // unicast allocation and leave local traffic on the LAN. Do not
        // promote a secondary VPN or a link with only a site prefix.
        BigInteger publicStart = selectedVpn ? BigInteger.ONE.shiftLeft(125) : null;
        for (RouteInfo r : lp.getRoutes()) {
            if (!isUsableRoute(r) || !(r.getDestination().getAddress() instanceof Inet6Address)) continue;
            if (r.isDefaultRoute()) return r;
            if (r.getDestination().getAddress().isAnyLocalAddress() && (first == null
                    || r.getDestination().getPrefixLength() < first.getDestination().getPrefixLength())) first = r;
            if (selectedVpn && (global == null ||
                    r.getDestination().getPrefixLength() < global.getDestination().getPrefixLength())) {
                if (new BigInteger(1, r.getDestination().getAddress().getAddress()).equals(publicStart)) global = r;
            }
        }
        // A TUN interface can cover the entire space with ::/1 and
        // 8000::/1 (or smaller prefixes). The ordinary /0 exits above.
        if (first != null && coversV6(lp, first, BigInteger.ZERO, BigInteger.ONE.shiftLeft(128))) return first;
        if (global != null && coversV6(lp, global, publicStart, publicStart.shiftLeft(1))) return global;
        return null;
    }

    private static boolean coversV6(LinkProperties lp, RouteInfo first, BigInteger covered, BigInteger limit) {
        TreeMap<BigInteger, BigInteger> ranges = new TreeMap<>();
        for (RouteInfo route : lp.getRoutes()) {
            InetAddress addr = route.getDestination().getAddress();
            if (!(addr instanceof Inet6Address)) continue;
            int bits = route.getDestination().getPrefixLength();
            if (bits < 1 || bits > 128) continue;
            BigInteger start = new BigInteger(1, addr.getAddress());
            if (start.compareTo(covered) < 0 || start.compareTo(limit) >= 0) continue;
            // A more specific throw or unreachable route leaves a hole
            // even if a broader unicast prefix spans the entire range.
            if (!isUsableRoute(route)) return false;
            if (!Objects.equals(first.getGateway(), route.getGateway())) continue;
            BigInteger end = start.add(BigInteger.ONE.shiftLeft(128 - bits));
            ranges.merge(start, end, BigInteger::max);
        }
        for (Map.Entry<BigInteger, BigInteger> range : ranges.entrySet()) {
            if (range.getKey().compareTo(covered) > 0) return false;
            covered = covered.max(range.getValue());
            if (covered.compareTo(limit) >= 0) return true;
        }
        return false;
    }

    // Usable IPv4 prefixes can describe a full default with /0, two /1s,
    // four /2s, or a mixture. Merge their coverage rather than special-casing /1.
    private static boolean hasFullV4Default(LinkProperties lp) {
        if (lp == null) return false;
        List<long[]> ranges = new ArrayList<>();
        for (RouteInfo r : lp.getRoutes()) {
            if (!isUsableRoute(r)) continue;
            if (!(r.getDestination().getAddress() instanceof Inet4Address)) continue;
            int prefix = r.getDestination().getPrefixLength();
            if (prefix == 0) return true;
            byte[] bytes = r.getDestination().getAddress().getAddress();
            long start = 0;
            for (byte b : bytes) start = (start << 8) | (b & 0xff);
            ranges.add(new long[] {start, start + (1L << (32 - prefix))});
        }
        ranges.sort((left, right) -> Long.compare(left[0], right[0]));
        long end = 0;
        for (long[] range : ranges) {
            if (range[0] > end) return false;
            end = Math.max(end, range[1]);
            if (end == (1L << 32)) return true;
        }
        return false;
    }

    private List<LinkSnapshot> collectOrderedLinkProperties() {
        List<LinkSnapshot> out = new ArrayList<>();
        LinkedHashSet<Network> seen = new LinkedHashSet<>();
        // Active full-tunnel IPv4 or IPv6 VPNs take precedence over the underlying physical default
        // network so TUN addresses and VPN-scoped DNS resolvers lead without leaking to IMS/MMS.
        // Only record a VPN in seen when accepted, so an unpromoted split-tunnel VPN that is also
        // Android's defaultNetwork is still retained by the default-network branch below.
        for (Network vpn : vpnNetworks) {
            if (vpn == null || seen.contains(vpn)) continue;
            try {
                LinkProperties lp = vpn.equals(defaultNetwork)
                        ? defaultProperties : properties(vpn);
                if (lp == null) continue;
                LinkSnapshot link = snapshot(vpn, lp);
                if (link.full4 || link.ipv6 != null) {
                    seen.add(vpn);
                    out.add(link);
                }
            } catch (RuntimeException ignored) {
            }
        }
        // After a transition, onLinkPropertiesChanged supplies the new route and DNS.
        // Querying here can briefly pair the new transport with the old network's data.
        if (defaultProperties != null && !seen.contains(defaultNetwork))
            out.add(snapshot(defaultNetwork, defaultProperties));
        return out;
    }

    private static final class LinkSnapshot {
        final Network network;
        final LinkProperties properties;
        final boolean full4;
        final RouteInfo ipv6;
        final int flags, mtu;
        LinkSnapshot(Network network, LinkProperties properties, int flags, boolean selectedVpn) {
            this.network = network;
            this.properties = properties;
            full4 = hasFullV4Default(properties);
            ipv6 = defaultV6(properties, selectedVpn);
            this.flags = ipv6 == null ? flags : flags | 128;
            mtu = Build.VERSION.SDK_INT >= 29 ? properties.getMtu() : 0;
        }
    }

    private LinkSnapshot snapshot(Network network, LinkProperties properties) {
        int value = indexBits(properties.getInterfaceName());
        // The delivered callback is authoritative; a synchronous query inside
        // that callback can still return the preceding capabilities.
        boolean vpn = vpnNetworks.contains(network);
        try {
            NetworkCapabilities caps = capabilities.containsKey(network)
                    ? capabilities.get(network) : cm.getNetworkCapabilities(network);
            value |= flags(caps);
            vpn |= caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (RuntimeException ignored) { }
        return new LinkSnapshot(network, properties, value, vpn && network.equals(defaultNetwork));
    }

    // Every replacement wakes all listening guest processes. The route file
    // does not encode Android network identity or MTU, so compare those too.
    // A missing, invalid or first publication always gets a fresh inode.
    private boolean unchangedRoutes(List<LinkSnapshot> next, byte[] bytes) {
        if (publishedLinks == null || publishedLinks.size() != next.size()) return false;
        for (int i = 0; i < next.size(); i++) {
            LinkSnapshot a = publishedLinks.get(i), b = next.get(i);
            if (!a.network.equals(b.network) || a.mtu != b.mtu || a.flags != b.flags) return false;
        }
        try {
            return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == bytes.length
                    && Arrays.equals(bytes, Files.readAllBytes(file.toPath()));
        } catch (IOException ignored) {
            return false;
        }
    }

    // network-v4 uses the transport bits and host index from tiann/iDroid #1685.
    // Cost is independent of transport, including on VPNs and metered Wi-Fi.
    private static int flags(NetworkCapabilities caps) {
        if (caps == null) return 0;
        int value = 4 | 32;  // transport known, cost known
        boolean unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                || (Build.VERSION.SDK_INT >= 30 &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED));
        if (!unmetered) value |= 64;
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) value |= 2;
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) value |= 8;
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) value |= 16;
        }
        return value;
    }

    private static int indexBits(String name) {
        if (name == null) return 0;
        try {
            int index = Os.if_nametoindex(name);
            return index > 0 && index <= 0xffffff ? index << 8 : 0;
        } catch (SecurityException hidden) {
            return 0;  // The route remains usable when Android hides the interface.
        }
    }

    // Select the default gateway for a LinkProperties that already satisfies hasFullV4Default().
    // Prefer an explicit usable IPv4 /0 default route (including a zero gateway for a direct
    // route) so a preceding /1 split-default route cannot override it; fall back to /1 routes
    // only when no explicit /0 default route is present.
    static byte[] selectDefaultGateway(List<RouteInfo> routes) {
        byte[] halfGateway = null;
        for (RouteInfo r : routes) {
            if (!isUsableRoute(r)) continue;
            if (!(r.getDestination().getAddress() instanceof Inet4Address)) continue;
            if (r.isDefaultRoute()) {
                if (r.getGateway() instanceof Inet4Address && !r.getGateway().isAnyLocalAddress()) {
                    return r.getGateway().getAddress();
                }
                return new byte[4];
            }
            if (halfGateway == null && r.getDestination().getPrefixLength() == 1) {
                int first = r.getDestination().getAddress().getAddress()[0] & 0xff;
                if ((first == 0 || first == 128)
                        && r.getGateway() instanceof Inet4Address
                        && !r.getGateway().isAnyLocalAddress()) {
                    halfGateway = r.getGateway().getAddress();
                }
            }
        }
        return halfGateway != null ? halfGateway : new byte[4];
    }

    // Keep IPv6 independent of the old network-v4 format. Android can hand
    // us a routed IPv6 link before 464XLAT starts, or without CLAT at all.
    // Include temporary addresses so the host's exact source can be matched.
    private void publishV6(List<LinkSnapshot> links) {
        File dest = new File(file.getParentFile(), "network-v6");
        File tmp = new File(file.getParentFile(), "network-v6.tmp");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                for (LinkSnapshot link : links) {
                    if (link.ipv6 == null) continue;
                    InetAddress gw = link.ipv6.getGateway();
                    byte[] gateway = gw instanceof Inet6Address ? gw.getAddress() : new byte[16];
                    for (LinkAddress item : link.properties.getLinkAddresses()) {
                        if (!unicastV6(item.getAddress())) continue;
                        int prefix = item.getPrefixLength();
                        if (prefix < 0 || prefix > 128) continue;
                        out.writeBytes("IXN6");
                        out.write(item.getAddress().getAddress());
                        out.writeInt(Integer.reverseBytes(prefix));
                        out.write(gateway);
                        out.writeInt(Integer.reverseBytes(link.flags | 1));
                    }
                }
            }
            byte[] next = bytes.toByteArray();
            if (next.length == 0) {
                Files.deleteIfExists(dest.toPath());
                return;
            }
            if (Files.isRegularFile(dest.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && dest.length() == next.length && Arrays.equals(next, Files.readAllBytes(dest.toPath()))) return;
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(next);
            }
            if (!tmp.renameTo(dest)) throw new IOException("Cannot publish IPv6 routes");
        } catch (IOException failure) {
            tmp.delete();
            dest.delete();
            Log.w("iDroid", "Cannot update network-v6", failure);
        }
    }

    // Android can replace a Network without changing the interface, addresses,
    // gateway, cost or DNS. The guest can miss the short gap between callbacks.
    // Signal a new path without exposing a network handle, SSID or access point.
    private void publishPath(List<LinkSnapshot> links) {
        if (links.isEmpty()) {
            publishedPrimary = null;
            return;
        }
        Network primary = links.get(0).network;
        if (primary.equals(publishedPrimary)) return;
        File dest = new File(file.getParentFile(), "network-path");
        File tmp = new File(file.getParentFile(), "network-path.tmp");
        if (++pathGeneration == 0) ++pathGeneration;
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                out.writeBytes("IXNH");
                out.writeInt(Integer.reverseBytes(pathGeneration));
            }
            if (!tmp.renameTo(dest)) throw new IOException("Cannot publish network generation");
            publishedPrimary = primary;
        } catch (IOException failure) {
            // Retry on the next callback. The route and DNS files stand alone.
            publishedPrimary = null;
            tmp.delete();
            Log.w("iDroid", "Cannot update network-path", failure);
        }
    }

    // 16-byte IPv4 records: address, mask, gateway, flags (bit 0: default), all network order.
    private void refreshAll() {
        List<LinkSnapshot> snapshots = collectOrderedLinkProperties();
        List<LinkProperties> allProps = new ArrayList<>();
        for (LinkSnapshot snapshot : snapshots) {
            allProps.add(snapshot.properties);
            // A full VPN with no exported resolvers must leave DNS to
            // Android. Never publish the physical link's DNS in its place.
            if (vpnNetworks.contains(snapshot.network)) break;
        }
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            LinkedHashSet<Integer> writtenAddrs = new LinkedHashSet<>();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                for (LinkSnapshot snapshot : snapshots) {
                    LinkProperties properties = snapshot.properties;
                    boolean hasDefault = snapshot.full4;
                    byte[] gateway = hasDefault ? selectDefaultGateway(properties.getRoutes()) : new byte[4];
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        byte[] addrBytes = a.getAddress().getAddress();
                        int ipInt = ((addrBytes[0] & 0xff) << 24) | ((addrBytes[1] & 0xff) << 16)
                                | ((addrBytes[2] & 0xff) << 8) | (addrBytes[3] & 0xff);
                        if (ipInt == 0 || !writtenAddrs.add(ipInt)) continue;
                        int prefix = a.getPrefixLength();
                        int mask = prefix <= 0 ? 0 : -1 << (32 - prefix);
                        out.write(addrBytes);
                        out.writeInt(mask);
                        out.write(gateway);
                        out.writeInt(snapshot.flags | (hasDefault ? 1 : 0));
                    }
                }
            }
            byte[] next = bytes.toByteArray();
            boolean changed = !unchangedRoutes(snapshots, next);
            if (changed) {
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(next);
                }
            }
            // DNS policy can change independently, including enabling Private DNS.
            writeDns(allProps);
            publishV6(snapshots);
            if (changed && !tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
            publishedLinks = snapshots;
            publishPath(snapshots);
            WifiLink.refresh();
        } catch (IOException e) {
            publishedLinks = null;
            tmp.delete();
            file.delete();
            new File(file.getParentFile(), "network-v6").delete();
            // No routes were published, so no DNS servers of this network either:
            // clear the previous network's list rather than leave it stale.
            writeDns(null);
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }

    // Active DNS servers, one per line (IPv4 servers first so carrier IPv6 resolvers do not
    // crowd them out), for the kernel's UDP resolver fallback and idroid-dns's ServerAddresses.
    // Publishes an empty list when strict or active opportunistic Private DNS is enabled.
    private void writeDns(List<LinkProperties> allProps) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                if (allProps != null && !allProps.isEmpty()) {
                    LinkProperties primary = allProps.get(0);
                    if (!privateDnsActive(primary)) {
                        LinkedHashSet<String> v4Servers = new LinkedHashSet<>();
                        LinkedHashSet<String> v6Servers = new LinkedHashSet<>();
                        // Use the first eligible network's resolvers alone.
                        for (LinkProperties lp : allProps) {
                            if (privateDnsActive(lp)) break;
                            for (InetAddress a : lp.getDnsServers()) {
                                if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress()) continue;
                                String host = a.getHostAddress();
                                if (host == null || host.isEmpty()) continue;
                                if (a instanceof Inet4Address) {
                                    if (v4Servers.size() < 4) v4Servers.add(host);
                                } else {
                                    if (v6Servers.size() < 4) v6Servers.add(host);
                                }
                            }
                            if (!v4Servers.isEmpty() || !v6Servers.isEmpty()) break;
                        }
                        LinkedHashSet<String> servers = new LinkedHashSet<>(v4Servers);
                        for (String v6 : v6Servers) {
                            if (servers.size() >= 8) break;
                            servers.add(v6);
                        }
                        for (String host : servers) {
                            out.write((host + "\n").getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            byte[] next = bytes.toByteArray();
            // A duplicate callback must not lose a valid publication to a failed
            // staging write. Compare the file itself: absence is not an empty policy.
            try {
                if (Files.isRegularFile(dns.toPath(), LinkOption.NOFOLLOW_LINKS) && dns.length() == next.length
                        && Arrays.equals(next, Files.readAllBytes(dns.toPath()))) return;
            } catch (IOException ignored) {
                // An unreadable publication still needs replacing.
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(next);
            }
            if (!tmp.renameTo(dns)) throw new IOException("Cannot publish DNS servers");
        } catch (IOException e) {
            tmp.delete();
            dns.delete();
            Log.w("iDroid", "Cannot update network-dns", e);
        }
    }

    static boolean privateDnsActive(LinkProperties properties) {
        return Build.VERSION.SDK_INT >= 28
                && (properties.getPrivateDnsServerName() != null || properties.isPrivateDnsActive());
    }
}
