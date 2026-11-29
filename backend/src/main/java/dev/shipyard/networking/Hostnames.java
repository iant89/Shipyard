package dev.shipyard.networking;

import dev.shipyard.common.BadRequestException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Hostname rules for the server name, the local DNS domain and application hostnames. */
public final class Hostnames {
    private Hostnames() {}

    /** One DNS label: lowercase letters, digits and inner hyphens, at most 63 characters (RFC 1123). No underscores. */
    private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
    /** Names an application hostname may not start with: they belong to the platform or are commonly reserved. */
    public static final Set<String> RESERVED_LABELS = Set.of("shipyard", "www", "localhost", "local", "api", "admin", "caddy", "proxy",
            "dns", "mdns", "wpad", "_dns-sd", "mail", "ns", "ns1", "ns2");
    /** The management hostname's first label (shipyard.saturn.home.arpa). */
    public static final String MANAGEMENT_LABEL = "shipyard";

    public static boolean isLabel(String s) {
        return s != null && LABEL.matcher(s).matches();
    }

    /** The server hostname: one DNS label, lowercase. */
    public static String serverHostname(String raw) {
        if (raw == null || raw.isBlank()) throw new BadRequestException("Hostname is required");
        String h = raw.strip();
        if (!h.equals(h.toLowerCase(Locale.ROOT))) throw new BadRequestException("Hostname must be lowercase: " + raw);
        if (h.contains(" ")) throw new BadRequestException("Hostname must not contain spaces");
        if (h.contains("_")) throw new BadRequestException("Hostname must not contain underscores");
        if (h.contains(".")) throw new BadRequestException("Hostname is a single name such as saturn, without a domain");
        if (h.length() > 63) throw new BadRequestException("Hostname must be at most 63 characters");
        if (!isLabel(h)) throw new BadRequestException("Hostname may only contain a-z, 0-9 and inner hyphens: " + raw);
        return h;
    }

    /** Turns an operating-system hostname (SATURN, saturn.lan, my_box) into a valid server hostname. */
    public static String sanitize(String raw) {
        if (raw == null) return null;
        String h = raw.strip().toLowerCase(Locale.ROOT);
        int dot = h.indexOf('.');
        if (dot > 0) h = h.substring(0, dot);
        h = h.replaceAll("[^a-z0-9-]", "-").replaceAll("-+", "-").replaceAll("^-|-$", "");
        if (h.length() > 63) h = h.substring(0, 63).replaceAll("-$", "");
        return isLabel(h) ? h : null;
    }

    /** The local DNS domain (home.arpa, lan.example.com). .local belongs to mDNS and is refused. */
    public static String domain(String raw) {
        if (raw == null || raw.isBlank()) throw new BadRequestException("DNS domain is required");
        String d = raw.strip().replaceAll("\\.$", "").replaceFirst("^\\.", "");
        if (!d.equals(d.toLowerCase(Locale.ROOT))) throw new BadRequestException("DNS domain must be lowercase");
        if (d.equals("local") || d.endsWith(".local")) {
            throw new BadRequestException(".local is reserved for mDNS; use a DNS domain such as home.arpa");
        }
        validateName(d, "DNS domain");
        return d;
    }

    /** An application hostname: a full DNS name, lowercase, not under .local, not reserved, not the server's own name. */
    public static String applicationHostname(String raw) {
        if (raw == null || raw.isBlank()) throw new BadRequestException("Hostname is required");
        String h = raw.strip().replaceAll("\\.$", "");
        if (h.contains(" ")) throw new BadRequestException("Hostname must not contain spaces");
        if (!h.equals(h.toLowerCase(Locale.ROOT))) throw new BadRequestException("Hostname must be lowercase: " + raw);
        if (h.contains("_")) throw new BadRequestException("Hostname must not contain underscores");
        if (h.endsWith(".local")) throw new BadRequestException(".local hostnames are for mDNS; use a name in your DNS domain such as app.home.arpa");
        if (!h.contains(".")) throw new BadRequestException("Hostname must be a full name such as app.saturn.home.arpa");
        validateName(h, "Hostname");
        String first = h.substring(0, h.indexOf('.'));
        if (RESERVED_LABELS.contains(first)) throw new BadRequestException("'" + first + "' is reserved; choose another hostname");
        return h;
    }

    /** {@code <slug>.<server>.<domain>}; the slug is shortened to one valid label. */
    public static String generate(String slug, String serverHostname, String domain) {
        String label = sanitize(slug == null ? "" : slug.replace('_', '-'));
        if (label == null) label = "app";
        if (RESERVED_LABELS.contains(label)) label = label + "-app";
        return label + "." + serverHostname + "." + domain;
    }

    private static void validateName(String name, String what) {
        if (name.length() > 253) throw new BadRequestException(what + " must be at most 253 characters");
        for (String label : name.split("\\.", -1)) {
            if (!isLabel(label)) throw new BadRequestException(what + " has an invalid part '" + label + "': use a-z, 0-9 and inner hyphens");
        }
    }
}
