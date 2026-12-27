# SPDX-License-Identifier: GPL-3.0-or-later
"""Replay the production multi-network publisher with synthetic Android services."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from test_network_dns import PANEL, STUBS as DNS_STUBS

STUBS = dict(DNS_STUBS)
STUBS.update({
    "android.content.Context": """
        public android.net.ConnectivityManager cm = new android.net.ConnectivityManager();
        public Context getApplicationContext() { return this; }
        public <T> T getSystemService(Class<T> type) { return type.cast(cm); }
    """,
    "android.net.NetworkCapabilities": """
        public static final int TRANSPORT_WIFI=1, TRANSPORT_CELLULAR=0, TRANSPORT_ETHERNET=3, TRANSPORT_VPN=4;
        public static final int NET_CAPABILITY_NOT_VPN=15, NET_CAPABILITY_NOT_METERED=11,
                                NET_CAPABILITY_TEMPORARILY_NOT_METERED=25;
        public int transports;
        public boolean metered, temporary, vpn;
        public NetworkCapabilities(int bits) { transports=bits; }
        public boolean hasTransport(int t) { return (transports & (1<<t)) != 0; }
        public boolean hasCapability(int c) {
            return c==NET_CAPABILITY_NOT_VPN ? !vpn :
                   c==NET_CAPABILITY_NOT_METERED ? !metered : temporary;
        }
    """,
    "android.net.ConnectivityManager": """
        public static class NetworkCallback {
            public void onAvailable(Network n) {}
            public void onLost(Network n) {}
            public void onLinkPropertiesChanged(Network n, LinkProperties p) {}
            public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {}
        }
        public Network active;
        public boolean deny, denyVpn;
        public int capabilityQueries;
        public NetworkCallback primary, vpn;
        public Runnable onRegisterDefault;
        public java.util.Map<Network,LinkProperties> links = new java.util.HashMap<>();
        public java.util.Map<Network,NetworkCapabilities> caps = new java.util.HashMap<>();
        public Network getActiveNetwork() { return active; }
        public Network[] getAllNetworks() { return new Network[0]; }
        public LinkProperties getLinkProperties(Network n) { return links.get(n); }
        public NetworkCapabilities getNetworkCapabilities(Network n) {
            capabilityQueries++;
            if (deny) throw new SecurityException();
            return caps.get(n);
        }
        public void registerDefaultNetworkCallback(NetworkCallback c) {
            primary=c;
            if (onRegisterDefault != null) {
                Runnable r = onRegisterDefault;
                onRegisterDefault = null;
                r.run();
            }
        }
        public void registerNetworkCallback(NetworkRequest r, NetworkCallback c) { if (denyVpn) throw new SecurityException(); vpn=c; }
        public void unregisterNetworkCallback(NetworkCallback c) {
            if (c==primary) primary=null;
            if (c==vpn) vpn=null;
        }
    """,
    "android.net.LinkAddress": """
        public java.net.InetAddress address;
        public java.net.InetAddress getAddress() { return address; }
        public int getPrefixLength() { return address instanceof java.net.Inet6Address ? 64 : 24; }
    """,
    "android.net.IpPrefix": """
        private String address="0.0.0.0";
        private int prefix;
        public IpPrefix() {}
        public IpPrefix(String address, int prefix) { this.address=address; this.prefix=prefix; }
        public java.net.InetAddress getAddress() {
            try { return java.net.InetAddress.getByName(address); }
            catch (Exception e) { throw new AssertionError(e); }
        }
        public int getPrefixLength() { return prefix; }
    """,
    "android.net.RouteInfo": """
        public static final int RTN_UNICAST=1;
        public int type = RTN_UNICAST;
        public int getType() { return type; }
        private IpPrefix prefix=new IpPrefix();
        public RouteInfo() {}
        public RouteInfo(String address, int bits) { prefix=new IpPrefix(address,bits); }
        public boolean isDefaultRoute() { return prefix.getPrefixLength()==0; }
        public IpPrefix getDestination() { return prefix; }
        public java.net.InetAddress gateway;
        public java.net.InetAddress getGateway() { return gateway; }
    """,
    "android.system.Os": """
        public static int if_nametoindex(String name) {
            if (name.equals("hidden")) throw new SecurityException();
            return Integer.parseInt(name);
        }
    """,
    "dev.idroid.panel.WifiLink": "static void refresh() {}",
})
STUBS["android.net.LinkProperties"] = STUBS["android.net.LinkProperties"].replace(
    "public java.util.List<LinkAddress> getLinkAddresses() { return java.util.Collections.emptyList(); }",
    "public String iface=\"7\"; public LinkAddress address = new LinkAddress(), extra; "
    "public java.util.List<LinkAddress> getLinkAddresses() { return extra == null ? "
    "java.util.Collections.singletonList(address) : java.util.Arrays.asList(address,extra); }")
STUBS["android.net.LinkProperties"] = STUBS["android.net.LinkProperties"].replace(
    "public java.util.List<RouteInfo> getRoutes() { return java.util.Collections.emptyList(); }",
    "public java.util.List<RouteInfo> routes=new java.util.ArrayList<>(java.util.Collections.singletonList(new RouteInfo())); "
    "public java.util.List<RouteInfo> getRoutes() { return routes; }")
STUBS["android.net.LinkProperties"] = STUBS["android.net.LinkProperties"].replace(
    "public String getInterfaceName() { return null; }", "public String getInterfaceName() { return iface; }")

DRIVER = r"""package dev.idroid.panel;
import android.content.Context;
import android.net.*;
import java.nio.*;
import java.nio.file.*;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collections;
public class TransportReplay {
    static Path home;
    static int count;
    static void expect(int... flags) throws Exception {
        byte[] bytes=Files.readAllBytes(home.resolve("network-v4"));
        if (bytes.length!=flags.length*16) throw new AssertionError("record count");
        ByteBuffer b=ByteBuffer.wrap(bytes);
        for (int i=0;i<flags.length;i++)
            if (b.getInt(i*16+12)!=flags[i]) throw new AssertionError("flags "+Integer.toHexString(b.getInt(i*16+12)));
        count++;
    }
    static LinkProperties link(String index,String ip,String dns) throws Exception {
        LinkProperties p=new LinkProperties(); p.iface=index;
        p.address.address=InetAddress.getByName(ip);
        p.setDnsServers(Collections.singletonList(InetAddress.getByName(dns))); return p;
    }
    static void expectLink(int flags, String address, String dns) throws Exception {
        expect(flags);
        byte[] route = Files.readAllBytes(home.resolve("network-v4"));
        byte[] actualAddress = java.util.Arrays.copyOfRange(route, 0, 4);
        if (!InetAddress.getByAddress(actualAddress).getHostAddress().equals(address))
            throw new AssertionError("published the wrong default address");
        String actualDns = new String(Files.readAllBytes(home.resolve("network-dns")), "UTF-8");
        if (!actualDns.equals(dns + "\n"))
            throw new AssertionError("published the wrong default DNS");
    }
    static void expectNoLink() throws Exception {
        expect();
        if (Files.exists(home.resolve("network-v6"))) throw new AssertionError("stale IPv6 service");
        if (Files.size(home.resolve("network-dns")) != 0)
            throw new AssertionError("published stale default DNS");
    }
    static void expectV6(int flags, String source, String gateway) throws Exception {
        byte[] bytes=Files.readAllBytes(home.resolve("network-v6"));
        ByteBuffer b=ByteBuffer.wrap(bytes);
        if (bytes.length != 44 || b.getInt() != 0x49584e36) throw new AssertionError("IPv6 header");
        byte[] ip = new byte[16], gw = new byte[16];
        b.get(ip);
        int prefix = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
        b.get(gw);
        if (prefix != 64 || b.getInt() != flags
                || !InetAddress.getByAddress(ip).equals(InetAddress.getByName(source))
                || !InetAddress.getByAddress(gw).equals(InetAddress.getByName(gateway)))
            throw new AssertionError("IPv6 address, gateway, prefix or flags");
        count++;
    }
    static void select(ConnectivityManager cm, Network network) {
        cm.active = network;
        cm.primary.onAvailable(network);
        cm.primary.onLinkPropertiesChanged(network, cm.links.get(network));
    }
    public static void main(String[] args) throws Exception {
        home=Paths.get(args[0]); Context c=new Context(); ConnectivityManager cm=c.cm;
        Network a=new Network(); cm.active=a;
        LinkProperties p=link("7","192.0.2.1","192.0.2.53"); cm.links.put(a,p);
        NetworkCapabilities wifi=new NetworkCapabilities(1<<1); cm.caps.put(a,wifi);
        cm.denyVpn = args.length > 1;
        NetworkLink.start(c,home.toFile()); expect(0x0727);
        if (cm.denyVpn) {
            if (cm.primary == null || cm.vpn != null) throw new AssertionError("lost default network");
            cm.primary.onLinkPropertiesChanged(a,link("11","203.0.113.1","203.0.113.53"));
            expect(0x0b27);
            if (!new String(Files.readAllBytes(home.resolve("network-dns")),"UTF-8").equals("203.0.113.53\n"))
                throw new AssertionError("lost DNS after callback failure");
            Network tunnel = new Network();
            LinkProperties selected = link("9","2001:db8:5::2","2001:db8:5::53");
            selected.routes = java.util.Arrays.asList(new RouteInfo("2000::",3));
            selected.setUsePrivateDns(true);
            cm.links.put(tunnel,selected);
            cm.caps.put(tunnel,wifi);
            select(cm,tunnel);
            if (Files.exists(home.resolve("network-v6"))) throw new AssertionError("global-only Wi-Fi");
            NetworkCapabilities selectedCaps = new NetworkCapabilities(1<<4);
            selectedCaps.vpn = true;
            cm.primary.onCapabilitiesChanged(tunnel,selectedCaps);
            expectV6(0x09a5,"2001:db8:5::2","::");
            if (Files.size(home.resolve("network-dns")) != 0) throw new AssertionError("private default VPN DNS");
            return;
        }
        p.routes.add(new RouteInfo("::",0));
        cm.primary.onLinkPropertiesChanged(a,p);
        expect(0x0727);  // no IPv6 source
        p.extra = new LinkAddress();
        for (String unusable : new String[] {"::","::1","fe80::1","ff02::1"}) {
            p.extra.address=InetAddress.getByName(unusable);
            cm.primary.onLinkPropertiesChanged(a,p);
            expect(0x0727);
        }
        p.extra.address=InetAddress.getByName("2001:db8:1::2");
        cm.primary.onLinkPropertiesChanged(a,p);
        expectLink(0x07a7,"192.0.2.1","192.0.2.53");
        expectV6(0x07a7, "2001:db8:1::2", "::");
        Path six = home.resolve("network-v6"), keep = home.resolve("previous-v6");
        Files.createLink(keep, six);
        cm.primary.onCapabilitiesChanged(a,wifi);
        if (!Files.isSameFile(keep,six)) throw new AssertionError("duplicate IPv6 publication");
        LinkProperties only = link("12","2001:db8:2::2","2001:db8:2::53");
        only.routes.clear();
        RouteInfo default6 = new RouteInfo("::",0);
        default6.gateway = InetAddress.getByName("fe80::f");
        only.routes.add(default6);
        only.setUsePrivateDns(true);
        cm.primary.onLinkPropertiesChanged(a,only);
        expect();
        expectV6(0x0ca7, "2001:db8:2::2", "fe80::f");
        if (Files.isSameFile(keep,six) || Files.size(home.resolve("network-dns")) != 0)
            throw new AssertionError("IPv6 switch missed or exposed Private DNS");
        only.address.address = InetAddress.getByName("2001:db8:2::3");
        cm.primary.onLinkPropertiesChanged(a,only);
        expectV6(0x0ca7, "2001:db8:2::3", "fe80::f");
        only.address.address = InetAddress.getByName("fe80::2");
        cm.primary.onLinkPropertiesChanged(a,only);
        expectNoLink();
        p.routes.remove(1);
        p.routes.add(new RouteInfo("2001:db8:1::",64));
        cm.primary.onLinkPropertiesChanged(a,p);
        expect(0x0727);  // local prefix, no default
        if (Files.exists(six)) throw new AssertionError("IPv6 without a default route");
        p.routes.remove(1);
        p.extra=null;
        Path route = home.resolve("network-v4"), hold = home.resolve("previous-v4");
        Files.createLink(hold, route);
        // One radio can send many capability callbacks with identical routing.
        for (int i = 0; i < 128; i++) cm.primary.onCapabilitiesChanged(a,wifi);
        if (!Files.isSameFile(hold,route)) throw new AssertionError("duplicate route woke the guest");
        Path path = home.resolve("network-path");
        byte[] originalPath = Files.readAllBytes(path);
        if (originalPath.length != 8 || originalPath[0]!='I' || originalPath[1]!='X'
                || originalPath[2]!='N' || originalPath[3]!='H')
            throw new AssertionError("missing Android network generation");
        p.setUsePrivateDns(true);
        cm.primary.onLinkPropertiesChanged(a,p);
        if (!Files.isSameFile(hold,route) || Files.size(home.resolve("network-dns")) != 0)
            throw new AssertionError("DNS policy or route changed incorrectly");
        p.setUsePrivateDns(false);
        cm.primary.onLinkPropertiesChanged(a,p);
        expectLink(0x0727, "192.0.2.1", "192.0.2.53");
        p.mtu=1380;
        cm.primary.onLinkPropertiesChanged(a,p);
        if (Files.isSameFile(hold,route)) throw new AssertionError("MTU change was lost");
        if (!Arrays.equals(originalPath, Files.readAllBytes(path)))
            throw new AssertionError("DNS and MTU updates changed Android network identity");
        Files.delete(hold);
        Files.delete(route);
        cm.primary.onLinkPropertiesChanged(a,p);
        expect(0x0727);
        Files.write(route, new byte[16]);
        cm.primary.onLinkPropertiesChanged(a,p);
        expect(0x0727);
        Files.createDirectory(home.resolve("network-v4.tmp"));
        cm.primary.onCapabilitiesChanged(a,wifi);
        expect(0x0727);
        Files.delete(home.resolve("network-v4.tmp"));
        NetworkCapabilities cell=new NetworkCapabilities(1); cell.metered=true; cm.caps.put(a,cell);
        cm.caps.put(a,wifi); // Deliberately stale synchronous service reply.
        cm.primary.onCapabilitiesChanged(a,cell); expect(0x076d);
        cell.temporary=true; cm.primary.onCapabilitiesChanged(a,cell); expect(0x072d);
        cm.caps.put(a,wifi); wifi.metered=true; cm.primary.onCapabilitiesChanged(a,wifi); expect(0x0767);
        wifi.metered=false; cm.primary.onCapabilitiesChanged(a,wifi); expect(0x0727);
        cm.caps.put(a,null); cm.primary.onCapabilitiesChanged(a,null); expect(0x0701);
        cm.caps.put(a,wifi); cm.primary.onCapabilitiesChanged(a,wifi);
        p.iface="hidden"; cm.primary.onLinkPropertiesChanged(a,p); expect(0x27);
        p.iface="7"; cm.primary.onLinkPropertiesChanged(a,p); expect(0x0727);
        Network v=new Network(); LinkProperties vp=link("8","198.51.100.1","198.51.100.53");
        cm.links.put(v,vp); NetworkCapabilities vpn=new NetworkCapabilities(1<<4); vpn.vpn=true;
        // An unsorted full VPN default need not use /0 or the conventional /1 pair.
        vp.routes=java.util.Arrays.asList(new RouteInfo("192.0.0.0",2),new RouteInfo("0.0.0.0",2),
                new RouteInfo("128.0.0.0",2),new RouteInfo("64.0.0.0",2));
        cm.caps.put(v,vpn); cm.vpn.onAvailable(v); expect(0x0825,0x0727);
        vp.routes=vp.routes.subList(0,3); cm.vpn.onLinkPropertiesChanged(v,vp); expect(0x0727);
        vp.routes=java.util.Arrays.asList(new RouteInfo("128.0.0.0",1),new RouteInfo("0.0.0.0",2),
                new RouteInfo("64.0.0.0",2),new RouteInfo("0.0.0.0",3));
        cm.vpn.onLinkPropertiesChanged(v,vp); expect(0x0825,0x0727);
        if (!new String(Files.readAllBytes(home.resolve("network-dns")),"UTF-8").equals("198.51.100.53\n"))
            throw new AssertionError("VPN DNS precedence");
        vp.setDnsServers(Collections.emptyList());
        cm.vpn.onLinkPropertiesChanged(v,vp); expect(0x0825,0x0727);
        if (Files.size(home.resolve("network-dns")) != 0)
            throw new AssertionError("full VPN inherited underlying resolvers");
        vp.setDnsServers(Collections.singletonList(InetAddress.getByName("198.51.100.53")));
        vpn.metered=true; cm.vpn.onCapabilitiesChanged(v,vpn); expect(0x0865,0x0727);
        // Android may select a VPN with intentional reserved-space exclusions.
        // It is still published as defaultNetwork even without complete /0 coverage.
        vp.routes=java.util.Arrays.asList(new RouteInfo("0.0.0.0",1),new RouteInfo("128.0.0.0",2),
                new RouteInfo("192.0.0.0",3));
        select(cm,v); expect(0x0864);
        select(cm,a); expect(0x0727);
        cm.vpn.onLost(v); expect(0x0727);
        // An IPv6 VPN can cover the entire space without a literal ::/0.
        // Never promote partial coverage or combine unrelated next hops.
        Network tunnel = new Network();
        LinkProperties v6 = link("8","2001:db8:20::1","2001:db8:20::53");
        cm.links.put(tunnel,v6); cm.caps.put(tunnel,vpn);
        RouteInfo upper = new RouteInfo("8000::",1);
        v6.routes = new java.util.ArrayList<>(java.util.Arrays.asList(upper, new RouteInfo("::",2),
                new RouteInfo("::",3), new RouteInfo("4000::",3)));
        cm.vpn.onAvailable(tunnel);
        expectLink(0x0727,"192.0.2.1","192.0.2.53");
        if (Files.exists(six)) throw new AssertionError("incomplete IPv6 VPN promoted");
        v6.routes.add(new RouteInfo("6000::",3));
        cm.vpn.onLinkPropertiesChanged(tunnel,v6);
        expectV6(0x08e5,"2001:db8:20::1","::");
        expectLink(0x0727,"192.0.2.1",InetAddress.getByName("2001:db8:20::53").getHostAddress());
        upper.gateway = InetAddress.getByName("fe80::a");
        cm.vpn.onLinkPropertiesChanged(tunnel,v6);
        if (Files.exists(six)) throw new AssertionError("mixed IPv6 next hops");
        expectLink(0x0727,"192.0.2.1","192.0.2.53");
        // The selected IPv6-only VPN can route the global unicast range
        // while excluding local addresses. A secondary VPN cannot take
        // precedence based on the same partial route table.
        v6.routes = java.util.Arrays.asList(new RouteInfo("2000::",3));
        cm.vpn.onLinkPropertiesChanged(tunnel,v6);
        if (Files.exists(six)) throw new AssertionError("secondary global-only VPN promoted");
        select(cm,tunnel);
        expectV6(0x08e5,"2001:db8:20::1","::");
        RouteInfo blocked = new RouteInfo("2800::",5);
        blocked.type = 7;  // RTN_UNREACHABLE
        v6.routes = java.util.Arrays.asList(new RouteInfo("2000::",3), blocked);
        cm.primary.onLinkPropertiesChanged(tunnel,v6);
        if (Files.exists(six)) throw new AssertionError("unreachable global subrange");
        RouteInfo local = new RouteInfo("fc00::",7);
        local.type = 9;  // RTN_THROW, deliberately on the local side
        v6.routes = java.util.Arrays.asList(local, new RouteInfo("2000::",3));
        cm.primary.onLinkPropertiesChanged(tunnel,v6);
        expectV6(0x08e5,"2001:db8:20::1","::");
        RouteInfo second = new RouteInfo("3000::",4);
        v6.routes = java.util.Arrays.asList(second, new RouteInfo("2000::",4),new RouteInfo("2800::",5));
        cm.primary.onLinkPropertiesChanged(tunnel,v6);
        expectV6(0x08e5,"2001:db8:20::1","::");
        second.gateway = InetAddress.getByName("fe80::1");
        cm.primary.onLinkPropertiesChanged(tunnel,v6);
        if (Files.exists(six)) throw new AssertionError("global range with separate gateways");
        v6.routes = java.util.Arrays.asList(new RouteInfo("2000::",4), new RouteInfo("3800::",5));
        cm.primary.onLinkPropertiesChanged(tunnel,v6);
        if (Files.exists(six)) throw new AssertionError("hole in global unicast coverage");
        select(cm,a);
        expectLink(0x0727,"192.0.2.1","192.0.2.53");
        v6.routes = java.util.Arrays.asList(new RouteInfo("::",1),new RouteInfo("8000::",1));
        v6.setUsePrivateDns(true);
        cm.vpn.onLinkPropertiesChanged(tunnel,v6);
        expectV6(0x08e5,"2001:db8:20::1","::");
        if (Files.size(home.resolve("network-dns")) != 0) throw new AssertionError("private VPN DNS");
        cm.vpn.onLost(tunnel);
        if (Files.exists(six)) throw new AssertionError("retained old IPv6 VPN");
        expectLink(0x0727,"192.0.2.1","192.0.2.53");
        // Leave genuinely different callback capabilities cached for a before
        // selecting another default. Reselecting a must query its new Wi-Fi value.
        cell.temporary=false; cm.primary.onCapabilitiesChanged(a,cell); expect(0x076d);
        Network next=new Network(); cm.active=next;
        cm.links.put(next,link("9","192.0.2.1","192.0.2.53")); cm.caps.put(next,wifi);
        select(cm,next); expect(0x0927);
        cm.caps.put(a,cell); cm.primary.onCapabilitiesChanged(a,cell); expect(0x0927);
        // A stale synchronous reply may lag an actual Wi-Fi handoff or a
        // DNS update. Only the live callback can supersede the current route.
        LinkProperties fresh=link("11","203.0.113.1","203.0.113.53");
        cm.primary.onLinkPropertiesChanged(next,fresh); expect(0x0b27);
        if (!new String(Files.readAllBytes(home.resolve("network-dns")),"UTF-8").equals("203.0.113.53\n"))
            throw new AssertionError("stale DNS during route handoff");
        cm.primary.onLinkPropertiesChanged(a,p); expect(0x0b27);
        cm.primary.onLost(a); expect(0x0b27);
        vp.routes=java.util.Arrays.asList(new RouteInfo("0.0.0.0",0));
        cm.vpn.onLinkPropertiesChanged(v,vp); expect(0x0b27);
        cm.primary.onLost(next); expect();
        if (Files.size(home.resolve("network-dns")) != 0)
            throw new AssertionError("lost network retained a resolver");
        Network denied=new Network(); cm.active=denied;
        cm.links.put(denied,link("10","192.0.2.1","192.0.2.53"));
        int queries=cm.capabilityQueries;
        cm.deny=true; select(cm,denied); expect(0x0a01);
        if (cm.capabilityQueries==queries) throw new AssertionError("denial did not reach service");
        cm.deny=false; cm.primary.onCapabilitiesChanged(denied,wifi); expect(0x0a27);
        cm.active=a; cm.caps.put(a,wifi); queries=cm.capabilityQueries;
        select(cm,a); expect(0x0727);
        if (cm.capabilityQueries==queries) throw new AssertionError("reselection kept stale cache");
        // The callback can carry new LinkProperties while the synchronous service
        // reply still returns the old values. Use distinct addresses and resolvers
        // to catch stale publication even after the transport flag changes.
        Network ethernet = new Network();
        NetworkCapabilities wiredCaps = new NetworkCapabilities(1 << 3);
        cm.caps.put(ethernet, wiredCaps);
        cm.links.put(ethernet, p);
        cm.active = ethernet;
        cm.primary.onAvailable(ethernet);
        expectNoLink();
        cm.primary.onCapabilitiesChanged(ethernet, wiredCaps);
        expectNoLink();
        cm.primary.onLinkPropertiesChanged(a, p);
        expectNoLink();
        LinkProperties wired = link("11", "198.51.100.4", "198.51.100.53");
        cm.primary.onLinkPropertiesChanged(ethernet, wired);
        expectLink(0x0b35, "198.51.100.4", "198.51.100.53");
        cm.primary.onCapabilitiesChanged(ethernet, wiredCaps);
        expectLink(0x0b35, "198.51.100.4", "198.51.100.53");
        cm.active = a;
        cm.primary.onLost(ethernet);
        expectNoLink();
        cm.primary.onAvailable(a);
        expectNoLink();
        cm.primary.onCapabilitiesChanged(a, wifi);
        cm.primary.onLinkPropertiesChanged(a, p);
        expectLink(0x0727, "192.0.2.1", "192.0.2.53");
        Network sameLease = new Network();
        byte[] firstPath = Files.readAllBytes(path);
        long generation = NetworkLink.defaultGeneration();
        cm.primary.onAvailable(a);
        if (NetworkLink.defaultGeneration() != generation)
            throw new AssertionError("duplicate network invalidated a pending service check");
        cm.primary.onAvailable(sameLease);
        if (NetworkLink.defaultGeneration() == generation)
            throw new AssertionError("service check crossed an identical lease handover");
        generation = NetworkLink.defaultGeneration();
        cm.primary.onCapabilitiesChanged(sameLease, wifi);
        cm.primary.onLinkPropertiesChanged(sameLease, p);
        expectLink(0x0727, "192.0.2.1", "192.0.2.53");
        byte[] secondPath = Files.readAllBytes(path);
        if (Arrays.equals(firstPath, secondPath)) throw new AssertionError("identical lease handover lost");
        cm.primary.onLost(a);
        cm.primary.onLinkPropertiesChanged(sameLease, p);
        if (NetworkLink.defaultGeneration() != generation)
            throw new AssertionError("stale callback invalidated an active service check");
        if (!Arrays.equals(secondPath, Files.readAllBytes(path)))
            throw new AssertionError("duplicate or stale event produced another handover");
        // When a full-tunnel VPN is also the default network, the VPN loop must
        // publish defaultProperties rather than a stale synchronous lookup.
        Network defaultVpn = new Network();
        LinkProperties staleVpn = link("12", "198.51.100.1", "198.51.100.53");
        LinkProperties freshVpn = link("12", "198.51.100.9", "198.51.100.54");
        cm.links.put(defaultVpn, staleVpn);
        cm.caps.put(defaultVpn, vpn);
        cm.vpn.onAvailable(defaultVpn);
        cm.active = defaultVpn;
        cm.primary.onAvailable(defaultVpn);
        expectNoLink();
        cm.primary.onLinkPropertiesChanged(defaultVpn, freshVpn);
        expectLink(0x0c65, "198.51.100.9", "198.51.100.54");
        cm.vpn.onLost(defaultVpn);
        cm.primary.onLost(defaultVpn);
        expectNoLink();
        // If the active network disappears during callback registration, start()
        // must not seed and publish its disconnected properties.
        Path startupHome = Files.createDirectory(home.resolve("startup"));
        home = startupHome;
        cm.active = a;
        cm.links.put(a, p);
        cm.onRegisterDefault = () -> { cm.active = null; cm.links.remove(a); };
        NetworkLink.start(c, startupHome.toFile());
        expectNoLink();
        System.out.println("transport replay: "+count+" file-backed cases ok");
    }
}
"""
class NetworkTransportTest(unittest.TestCase):
    def test_same_address_capabilities_and_multi_network_records(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder=Path(tmp)
            for qualified,body in STUBS.items():
                package,name=qualified.rsplit(".",1)
                (folder/(name+".java")).write_text(f"package {package}; public class {name} {{{body}}}\n")
            (folder/'TransportReplay.java').write_text(DRIVER)
            subprocess.run(['javac','--release','8','-d',str(folder),*map(str,folder.glob('*.java')),
                            str(PANEL/'NetworkLink.java')],check=True)
            for options in ([], ["deny-vpn"]):
                subprocess.run(['java','-cp',str(folder),'dev.idroid.panel.TransportReplay',str(folder),*options],check=True)
"""No real network service, application permissions or physical route is exercised."""
