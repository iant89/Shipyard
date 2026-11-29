package dev.shipyard.networking;

import java.util.List;

/**
 * One network interface of the host.
 *
 * @param ipv4       addresses with prefix length, e.g. 10.251.2.10/24
 * @param kind       ETHERNET, WIFI, VPN, DOCKER, VIRTUAL, LOOPBACK or OTHER
 * @param candidate  eligible as the LAN interface when none is configured
 */
public record NetworkInterfaceInfo(String name, int index, boolean up, boolean loopback, boolean multicast, String mac,
                                   List<String> ipv4, List<String> ipv6, boolean defaultRoute, String kind, boolean candidate) {

    /** IPv4 addresses without prefix length. */
    public List<String> ipv4Addresses() {
        return ipv4.stream().map(a -> a.replaceFirst("/.*$", "")).toList();
    }

    public List<String> ipv6Addresses() {
        return ipv6.stream().map(a -> a.replaceFirst("/.*$", "")).toList();
    }

    public String firstIpv4() {
        return ipv4Addresses().stream().filter(a -> !a.startsWith("169.254.")).findFirst().orElse(null);
    }

    public static String kindOf(String name, boolean loopback) {
        if (loopback || name.equals("lo")) return "LOOPBACK";
        if (name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth") || name.startsWith("cni")
                || name.startsWith("flannel") || name.startsWith("lxc") || name.startsWith("cali") || name.startsWith("vxlan")) return "DOCKER";
        if (name.startsWith("virbr") || name.startsWith("vnet") || name.startsWith("vmnet") || name.startsWith("vboxnet")) return "VIRTUAL";
        if (name.startsWith("tun") || name.startsWith("tap") || name.startsWith("wg") || name.startsWith("tailscale") || name.startsWith("zt")
                || name.startsWith("ppp") || name.startsWith("ipsec") || name.startsWith("utun") || name.startsWith("nordlynx")) return "VPN";
        if (name.startsWith("wl") || name.startsWith("wifi") || name.startsWith("ath")) return "WIFI";
        if (name.startsWith("en") || name.startsWith("eth") || name.startsWith("em") || name.startsWith("bond") || name.startsWith("team")
                || name.startsWith("lan") || name.startsWith("p") && name.matches("p\\d+p\\d+.*")) return "ETHERNET";
        return "OTHER";
    }

    /** RFC 1918, CGNAT (100.64/10) and link-local addresses are not WAN addresses. */
    public static boolean isPrivate(String ipv4) {
        if (ipv4 == null) return false;
        String[] p = ipv4.split("\\.");
        if (p.length != 4) return false;
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168) || (a == 100 && b >= 64 && b <= 127) || (a == 169 && b == 254);
    }
}
