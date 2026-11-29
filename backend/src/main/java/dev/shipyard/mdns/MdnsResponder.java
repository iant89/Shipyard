package dev.shipyard.mdns;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shipyard's network agent: a small mDNS / DNS-SD responder (RFC 6762, RFC 6763)
 * that runs in its own container on the host network. Shipyard itself is on a
 * Docker bridge, where multicast cannot reach the LAN and the host's interfaces
 * are invisible, so this process is Shipyard's eyes and voice on the LAN:
 *
 * <ul>
 *   <li>publishes the .local hostnames of running applications (from {@code <dir>/hostnames});</li>
 *   <li>publishes the server's own name ({@code saturn.local}) after probing that no other
 *       responder, such as the host's Avahi, already answers for it;</li>
 *   <li>advertises Shipyard with DNS-SD ({@code _shipyard._tcp.local}: PTR, SRV, TXT);</li>
 *   <li>browses for other Shipyard servers and writes them to {@code <dir>/discovered.json};</li>
 *   <li>reports the host's network interfaces and default route in {@code <dir>/status}.</li>
 * </ul>
 *
 * Shipyard tells it what to publish in {@code <dir>/config.json}. It never edits the
 * host's Avahi configuration: it shares UDP port 5353 with avahi-daemon and stays out
 * of the way of names Avahi already owns. Only the interfaces Shipyard selects are
 * used; with none selected, every LAN interface except Docker/VM bridges.
 *
 * <pre>java -Dloader.main=dev.shipyard.mdns.MdnsResponder -cp shipyard.jar \
 *      org.springframework.boot.loader.launch.PropertiesLauncher /var/lib/shipyard/mdns</pre>
 *
 * Plain Java (plus Jackson from the same jar), no Spring: it starts in well under a
 * second and needs little memory.
 */
public final class MdnsResponder {
    static final InetAddress GROUP = group();
    static final int PORT = 5353;
    /** Host name records (RFC 6762 §10). */
    static final int TTL = 120;
    /** Other records: PTR, SRV, TXT (RFC 6762 §10: 75 minutes). */
    static final int SERVICE_TTL = 4500;
    static final int TYPE_A = 1;
    static final int TYPE_PTR = 12;
    static final int TYPE_TXT = 16;
    static final int TYPE_AAAA = 28;
    static final int TYPE_SRV = 33;
    static final int TYPE_ANY = 255;
    private static final int CLASS_IN = 1;
    static final String SERVICES = "_services._dns-sd._udp.local";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long BROWSE_INTERVAL_MS = 30_000;

    private final Path dir;
    private final String addressOverride;
    private volatile Set<String> names = Set.of();
    private volatile AgentConfig config = AgentConfig.DEFAULT;
    private MulticastSocket socket;
    private final Set<NetworkInterface> joined = new HashSet<>();

    /** Our own hostname (e.g. saturn.local): PROBING, PUBLISHED, SYSTEM (another responder on this host owns it), CONFLICT, DISABLED. */
    private volatile String hostState = "DISABLED";
    private volatile String probing;
    private volatile long probeDeadline;
    private final Set<String> probeAnswers = ConcurrentHashMap.newKeySet();
    private volatile Set<String> ownAddresses = Set.of();

    /** Browse results: full instance name → what we learnt about it. */
    private final Map<String, Discovered> discovered = new ConcurrentHashMap<>();
    /** host.local → its IPv4 addresses, from A records seen on the wire. */
    private final Map<String, Set<String>> hostAddresses = new ConcurrentHashMap<>();
    private volatile boolean discoveredDirty;

    MdnsResponder(Path dir, String addressOverride) {
        this.dir = dir;
        this.addressOverride = addressOverride == null || addressOverride.isBlank() ? null : addressOverride.strip();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "/var/lib/shipyard/mdns");
        new MdnsResponder(dir, System.getenv("SHIPYARD_MDNS_ADDRESS")).run();
    }

    void run() throws IOException {
        Files.createDirectories(dir);
        socket = new MulticastSocket(null);
        socket.setReuseAddress(true); // share port 5353 with avahi-daemon, if the host runs one
        socket.bind(new InetSocketAddress(PORT));
        socket.setTimeToLive(255);
        socket.setSoTimeout(500);
        joinInterfaces();
        Runtime.getRuntime().addShutdownHook(new Thread(this::goodbyeAll));
        log("mDNS agent started; names from " + dir.resolve("hostnames") + ", configuration from " + dir.resolve("config.json"));

        byte[] buf = new byte[9000];
        long nextReload = 0;
        long nextHeartbeat = 0;
        long nextJoin = System.currentTimeMillis() + 30_000;
        long nextBrowse = System.currentTimeMillis() + 1000;
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= nextReload) { reloadNames(); reloadConfig(); signals(); nextReload = now + 2000; }
            if (probing != null && now >= probeDeadline) finishProbe();
            if (now >= nextBrowse) { browse(); nextBrowse = now + BROWSE_INTERVAL_MS; }
            if (now >= nextHeartbeat) { heartbeat(); writeDiscovered(); nextHeartbeat = now + 10_000; }
            if (discoveredDirty) writeDiscovered();
            if (now >= nextJoin) { joinInterfaces(); nextJoin = now + 30_000; }
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            }
            try {
                handle(p);
            } catch (RuntimeException | IOException e) {
                // A malformed packet or a send failure must not stop the responder.
            }
        }
    }

    // ------------------------------------------------------------------ configuration

    /** A DNS-SD service instance this server advertises, e.g. "Shipyard on saturn" of type _shipyard._tcp. */
    record Service(String instance, String type, int port, List<String> txt) {
        String typeName() { return type.toLowerCase(Locale.ROOT) + ".local"; }
        String fullName() { return instance + "." + typeName(); }
    }

    /** What Shipyard asks the agent to do ({@code config.json}). */
    record AgentConfig(boolean enabled, String hostname, Set<String> interfaces, List<Service> services, List<String> browse, String serverId) {
        static final AgentConfig DEFAULT = new AgentConfig(true, null, Set.of(), List.of(), List.of(), null);

        String hostFqdn() {
            return hostname == null || hostname.isBlank() ? null : hostname.toLowerCase(Locale.ROOT) + ".local";
        }

        static AgentConfig parse(JsonNode n) {
            boolean enabled = n.path("enabled").asBoolean(true);
            String hostname = n.path("hostname").asText("").strip().toLowerCase(Locale.ROOT);
            if (!hostname.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")) hostname = null;
            Set<String> ifaces = new TreeSet<>();
            n.path("interfaces").forEach(i -> { if (!i.asText().isBlank()) ifaces.add(i.asText().strip()); });
            List<Service> services = new ArrayList<>();
            n.path("services").forEach(s -> {
                String instance = s.path("instance").asText("").replace('.', '-').strip();
                String type = s.path("type").asText("");
                int port = s.path("port").asInt(0);
                if (instance.isEmpty() || instance.length() > 63 || !type.matches("_[a-z0-9-]+\\._(tcp|udp)") || port <= 0 || port > 65535) return;
                List<String> txt = new ArrayList<>();
                s.path("txt").forEach(t -> { if (t.asText().length() <= 255) txt.add(t.asText()); });
                services.add(new Service(instance, type, port, List.copyOf(txt)));
            });
            List<String> browse = new ArrayList<>();
            n.path("browse").forEach(b -> { if (b.asText().matches("_[a-z0-9-]+\\._(tcp|udp)")) browse.add(b.asText() + ".local"); });
            String serverId = n.path("serverId").asText(null);
            return new AgentConfig(enabled, hostname, Set.copyOf(ifaces), List.copyOf(services), List.copyOf(browse), serverId);
        }
    }

    private void reloadConfig() {
        AgentConfig next;
        try {
            Path f = dir.resolve("config.json");
            next = Files.isRegularFile(f) ? AgentConfig.parse(JSON.readTree(f.toFile())) : AgentConfig.DEFAULT;
        } catch (IOException | RuntimeException e) {
            return; // keep the previous configuration until the file is readable again
        }
        AgentConfig previous = config;
        if (next.equals(previous)) return;
        config = next;
        if (!next.interfaces().equals(previous.interfaces())) joinInterfaces();
        // Services that went away (or changed) get a goodbye; new ones are announced.
        List<Service> gone = previous.services().stream().filter(s -> !next.services().contains(s)).toList();
        if (!gone.isEmpty()) announceRecords(serviceRecords(gone, previous.hostFqdn(), 0));
        String oldHost = previous.hostFqdn();
        String newHost = next.enabled() ? next.hostFqdn() : null;
        if (oldHost != null && !oldHost.equals(newHost) && "PUBLISHED".equals(hostState)) {
            log("Withdrawing " + oldHost);
            announceRecords(hostRecords(oldHost, 0));
        }
        if (newHost == null) {
            hostState = "DISABLED";
            probing = null;
        } else if (!newHost.equals(oldHost) || "DISABLED".equals(hostState)) {
            startProbe(newHost);
        }
        if (next.enabled() && !next.services().isEmpty()) {
            List<Service> added = next.services().stream().filter(s -> !previous.services().contains(s)).toList();
            if (!added.isEmpty()) {
                log("Advertising " + added.stream().map(Service::fullName).toList());
                announceTwice(serviceRecords(added, next.hostFqdn(), SERVICE_TTL));
            }
        }
        if (!next.browse().equals(previous.browse())) browse();
    }

    /** Shipyard drops {@code browse} (browse now) or {@code announce} (announce again, e.g. after an address change). */
    private void signals() {
        try {
            if (Files.deleteIfExists(dir.resolve("browse"))) browse();
            if (Files.deleteIfExists(dir.resolve("announce"))) {
                AgentConfig c = config;
                log("Announcing again");
                if (!names.isEmpty()) announce(names, TTL);
                if (c.enabled()) {
                    List<Rr> records = new ArrayList<>(serviceRecords(c.services(), c.hostFqdn(), SERVICE_TTL));
                    if ("PUBLISHED".equals(hostState) && c.hostFqdn() != null) records.addAll(hostRecords(c.hostFqdn(), TTL));
                    announceTwice(records);
                }
            }
        } catch (IOException ignored) {
            // retried on the next pass
        }
    }

    // ------------------------------------------------------------------ probing our hostname

    /**
     * RFC 6762 §8.1, simplified: ask for the name before claiming it. An answer means
     * another responder (Avahi or systemd-resolved on this host, or another machine)
     * owns it already; we only publish names nobody answers for.
     */
    private void startProbe(String host) {
        probeAnswers.clear();
        ownAddresses = currentOwnAddresses();
        probing = host;
        hostState = "PROBING";
        probeDeadline = System.currentTimeMillis() + 1500;
        byte[] q = queryMessage(List.of(new Question(host, TYPE_A, true)));
        send(q);
        log("Probing " + host);
    }

    private void finishProbe() {
        String host = probing;
        probing = null;
        if (host == null) return;
        if (probeAnswers.isEmpty()) {
            hostState = "PUBLISHED";
            log("Publishing " + host);
            announceTwice(hostRecords(host, TTL));
        } else if (ownAddresses.containsAll(probeAnswers) || probeAnswers.stream().anyMatch(ownAddresses::contains)) {
            hostState = "SYSTEM";
            log(host + " is already published by another responder on this host (for example Avahi); leaving it to that responder");
        } else {
            hostState = "CONFLICT";
            log(host + " is in use by another device on the network (" + probeAnswers + "); not publishing it");
        }
    }

    // ------------------------------------------------------------------ queries and responses

    private void handle(DatagramPacket p) throws IOException {
        Message m = Message.parse(p.getData(), p.getLength());
        if (m == null) return;
        if (m.response()) {
            observe(m);
            return;
        }
        List<Inet4Address> addresses = addressesFor(p.getAddress());
        if (addresses.isEmpty()) return;
        Reply r = answer(m.questions(), addresses);
        if (r.answers().isEmpty()) return;
        boolean legacy = p.getPort() != PORT; // a plain DNS resolver asking port 5353 directly: unicast, echo the question
        byte[] reply = legacy
                ? message(m.id(), r.echo(), r.answers().stream().map(x -> x.withTtl(Math.min(x.ttl(), 10)).withFlush(false)).toList(), r.additionals())
                : message(0, List.of(), r.answers(), r.additionals());
        InetSocketAddress to = legacy ? new InetSocketAddress(p.getAddress(), p.getPort()) : new InetSocketAddress(GROUP, PORT);
        synchronized (this) {
            NetworkInterface iface = interfaceFor(p.getAddress());
            if (!legacy && iface != null) socket.setNetworkInterface(iface);
            socket.send(new DatagramPacket(reply, reply.length, to));
        }
    }

    record Reply(List<Question> echo, List<Rr> answers, List<Rr> additionals) {}

    /** The records answering these questions: application and server A records, DNS-SD PTR/SRV/TXT. */
    Reply answer(List<Question> questions, List<Inet4Address> addresses) {
        AgentConfig c = config;
        String host = c.enabled() && "PUBLISHED".equals(hostState) ? c.hostFqdn() : null;
        List<Service> services = c.enabled() ? c.services() : List.of();
        List<Question> echo = new ArrayList<>();
        LinkedHashSet<Rr> answers = new LinkedHashSet<>();
        LinkedHashSet<Rr> additionals = new LinkedHashSet<>();
        for (Question q : questions) {
            String name = q.name();
            boolean any = q.type() == TYPE_ANY;
            int before = answers.size();
            if ((q.type() == TYPE_A || any) && (names.contains(name) || name.equals(host))) {
                for (Inet4Address a : addresses) answers.add(Rr.a(name, a, TTL));
            }
            if ((q.type() == TYPE_PTR || any) && name.equals(SERVICES)) {
                services.stream().map(Service::typeName).distinct().forEach(t -> answers.add(Rr.ptr(SERVICES, t, SERVICE_TTL)));
            }
            for (Service s : services) {
                String full = s.fullName().toLowerCase(Locale.ROOT);
                String target = c.hostFqdn() == null ? null : c.hostFqdn();
                if ((q.type() == TYPE_PTR || any) && name.equals(s.typeName())) {
                    answers.add(Rr.ptr(s.typeName(), s.fullName(), SERVICE_TTL));
                    if (target != null) additionals.add(Rr.srv(s.fullName(), 0, 0, s.port(), target, SERVICE_TTL));
                    additionals.add(Rr.txt(s.fullName(), s.txt(), SERVICE_TTL));
                    if (target != null) for (Inet4Address a : addresses) additionals.add(Rr.a(target, a, TTL));
                }
                if (name.equals(full)) {
                    if ((q.type() == TYPE_SRV || any) && target != null) {
                        answers.add(Rr.srv(s.fullName(), 0, 0, s.port(), target, SERVICE_TTL));
                        for (Inet4Address a : addresses) additionals.add(Rr.a(target, a, TTL));
                    }
                    if (q.type() == TYPE_TXT || any) answers.add(Rr.txt(s.fullName(), s.txt(), SERVICE_TTL));
                }
            }
            if (answers.size() > before) echo.add(q);
        }
        additionals.removeAll(answers);
        return new Reply(echo, List.copyOf(answers), List.copyOf(additionals));
    }

    /** Learns from responses on the wire: browse results, host addresses, probe answers. */
    void observe(Message m) {
        long now = System.currentTimeMillis();
        List<String> browse = config.browse();
        // PTRs first, so SRV/TXT/A records in the same packet attach to the instance.
        for (Rr r : m.records()) {
            if (r.type() != TYPE_PTR) continue;
            String type = r.name().toLowerCase(Locale.ROOT);
            if (!browse.contains(type)) continue;
            String full = r.target();
            if (full == null) continue;
            String key = full.toLowerCase(Locale.ROOT);
            Discovered d = discovered.computeIfAbsent(key, k -> new Discovered(full, type));
            d.lastSeen = now;
            d.goodbye = r.ttl() == 0;
            discoveredDirty = true;
        }
        for (Rr r : m.records()) {
            String name = r.name().toLowerCase(Locale.ROOT);
            if (r.type() == TYPE_A && r.address() != null) {
                if (r.ttl() == 0) {
                    Set<String> set = hostAddresses.get(name);
                    if (set != null) set.remove(r.address());
                } else {
                    hostAddresses.computeIfAbsent(name, k -> ConcurrentHashMap.newKeySet()).add(r.address());
                }
                if (name.equals(probing)) probeAnswers.add(r.address());
                discoveredDirty = true;
                continue;
            }
            Discovered d = discovered.get(name);
            if (d == null) continue;
            if (r.type() == TYPE_SRV) {
                d.host = r.target() == null ? null : r.target().toLowerCase(Locale.ROOT);
                d.port = r.port();
                d.lastSeen = now;
                if (r.ttl() == 0) d.goodbye = true;
                discoveredDirty = true;
            } else if (r.type() == TYPE_TXT) {
                d.txt = r.strings();
                d.lastSeen = now;
                discoveredDirty = true;
            }
        }
    }

    /** Asks for every browsed service type (and, for known instances, their SRV/TXT and host address). */
    private void browse() {
        AgentConfig c = config;
        if (!c.enabled() || c.browse().isEmpty()) return;
        List<Question> qs = new ArrayList<>();
        for (String t : c.browse()) qs.add(new Question(t, TYPE_PTR, false));
        for (Discovered d : discovered.values()) {
            if (d.goodbye) continue;
            if (d.host == null || d.txt == null) {
                qs.add(new Question(d.fullName, TYPE_SRV, false));
                qs.add(new Question(d.fullName, TYPE_TXT, false));
            }
            if (d.host != null && !hostAddresses.containsKey(d.host)) qs.add(new Question(d.host, TYPE_A, false));
        }
        send(queryMessage(qs));
    }

    // ------------------------------------------------------------------ names

    private void reloadNames() {
        Set<String> next = readNames(dir.resolve("hostnames"));
        Set<String> previous = names;
        if (next.equals(previous)) return;
        Set<String> added = new TreeSet<>(next);
        added.removeAll(previous);
        Set<String> removed = new TreeSet<>(previous);
        removed.removeAll(next);
        names = next;
        if (!removed.isEmpty()) { log("Withdrawing " + removed); announce(removed, 0); }
        if (!added.isEmpty()) {
            log("Publishing " + added);
            announce(added, TTL);
            // RFC 6762 §8.3: announce at least twice, one second apart.
            Thread t = new Thread(() -> { sleep(1000); announce(added, TTL); }, "mdns-announce");
            t.setDaemon(true);
            t.start();
        }
    }

    /** One .local hostname per line; anything else is ignored. */
    static Set<String> readNames(Path file) {
        Set<String> out = new TreeSet<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String n = line.strip().toLowerCase(Locale.ROOT);
                if (n.endsWith(".local") && n.length() > ".local".length() && n.matches("[a-z0-9.-]+")) out.add(n);
            }
        } catch (IOException e) {
            // No file yet: nothing to publish.
        }
        return Collections.unmodifiableSet(out);
    }

    /** Unsolicited A records for application names on every interface, with that interface's own address. TTL 0 is a goodbye. */
    private synchronized void announce(Set<String> which, int ttl) {
        if (which.isEmpty() || socket == null) return;
        for (Map.Entry<NetworkInterface, Inet4Address> e : interfaceAddresses().entrySet()) {
            byte[] msg = response(0, List.of(), which, List.of(e.getValue()), ttl, true);
            sendOn(e.getKey(), msg);
        }
    }

    /** Unsolicited records on every interface; A records get that interface's address. */
    private synchronized void announceRecords(List<Rr> records) {
        if (records.isEmpty() || socket == null) return;
        for (Map.Entry<NetworkInterface, Inet4Address> e : interfaceAddresses().entrySet()) {
            List<Rr> withAddress = records.stream().map(r -> r.type() == TYPE_A ? Rr.a(r.name(), e.getValue(), r.ttl()) : r).toList();
            sendOn(e.getKey(), message(0, List.of(), withAddress, List.of()));
        }
    }

    private void announceTwice(List<Rr> records) {
        announceRecords(records);
        Thread t = new Thread(() -> { sleep(1000); announceRecords(records); }, "mdns-announce");
        t.setDaemon(true);
        t.start();
    }

    /** The server's A record; the address is filled in per interface. */
    private static List<Rr> hostRecords(String host, int ttl) {
        return List.of(new Rr(host, TYPE_A, true, ttl, new byte[4], null, null, 0, null));
    }

    static List<Rr> serviceRecords(List<Service> services, String host, int ttl) {
        List<Rr> out = new ArrayList<>();
        for (Service s : services) {
            out.add(Rr.ptr(SERVICES, s.typeName(), ttl));
            out.add(Rr.ptr(s.typeName(), s.fullName(), ttl));
            if (host != null) out.add(Rr.srv(s.fullName(), 0, 0, s.port(), host, ttl));
            out.add(Rr.txt(s.fullName(), s.txt(), ttl));
        }
        return out;
    }

    private void goodbyeAll() {
        announce(names, 0);
        AgentConfig c = config;
        announceRecords(serviceRecords(c.services(), c.hostFqdn(), 0));
        if ("PUBLISHED".equals(hostState) && c.hostFqdn() != null) announceRecords(hostRecords(c.hostFqdn(), 0));
    }

    private synchronized void send(byte[] msg) {
        if (socket == null) return;
        for (NetworkInterface iface : interfaceAddresses().keySet()) sendOn(iface, msg);
    }

    private void sendOn(NetworkInterface iface, byte[] msg) {
        try {
            socket.setNetworkInterface(iface);
            socket.send(new DatagramPacket(msg, msg.length, new InetSocketAddress(GROUP, PORT)));
        } catch (IOException ignored) {
            // Interface went away; it is dropped on the next scan.
        }
    }

    // ------------------------------------------------------------------ addresses and interfaces

    /** This server's address on the asking client's subnet; all LAN addresses if no subnet matches. */
    private List<Inet4Address> addressesFor(InetAddress client) {
        if (addressOverride != null) {
            try {
                return List.of((Inet4Address) InetAddress.getByName(addressOverride));
            } catch (IOException | ClassCastException e) {
                return List.of();
            }
        }
        Map<NetworkInterface, Inet4Address> all = interfaceAddresses();
        for (NetworkInterface iface : all.keySet()) {
            for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                if (ia.getAddress() instanceof Inet4Address a && sameSubnet(a, client, ia.getNetworkPrefixLength())) return List.of(a);
            }
        }
        return new ArrayList<>(new LinkedHashSet<>(all.values()));
    }

    private NetworkInterface interfaceFor(InetAddress client) {
        for (NetworkInterface iface : interfaceAddresses().keySet()) {
            for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                if (ia.getAddress() instanceof Inet4Address a && sameSubnet(a, client, ia.getNetworkPrefixLength())) return iface;
            }
        }
        return null;
    }

    private Set<String> currentOwnAddresses() {
        Set<String> out = new HashSet<>();
        try {
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(iface.getInetAddresses())) if (a instanceof Inet4Address) out.add(a.getHostAddress());
            }
        } catch (SocketException ignored) {
            // none readable
        }
        return out;
    }

    static boolean sameSubnet(Inet4Address a, InetAddress b, int prefix) {
        if (!(b instanceof Inet4Address) || prefix <= 0 || prefix > 32) return false;
        int x = toInt(a.getAddress());
        int y = toInt(b.getAddress());
        int mask = prefix == 32 ? -1 : ~(-1 >>> prefix);
        return (x & mask) == (y & mask);
    }

    /**
     * Interfaces mDNS runs on and their IPv4 address: the ones Shipyard selected, or
     * with none selected every up, multicast, non-loopback interface that is not a
     * Docker or VM bridge.
     */
    Map<NetworkInterface, Inet4Address> interfaceAddresses() {
        Set<String> selected = config.interfaces();
        Map<NetworkInterface, Inet4Address> out = new LinkedHashMap<>();
        try {
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp() || iface.isLoopback() || !iface.supportsMulticast()) continue;
                if (selected.isEmpty() ? (iface.isVirtual() || virtual(iface.getName())) : !selected.contains(iface.getName())) continue;
                for (InetAddress a : Collections.list(iface.getInetAddresses())) {
                    if (a instanceof Inet4Address v4 && !v4.isLinkLocalAddress()) {
                        out.put(iface, v4);
                        break;
                    }
                }
            }
        } catch (SocketException e) {
            // no interfaces readable
        }
        return out;
    }

    static boolean virtual(String name) {
        return name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth") || name.startsWith("virbr")
                || name.startsWith("cni") || name.startsWith("flannel") || name.startsWith("lxc");
    }

    /** Every interface of the host as Shipyard's NetworkInterfaceService reads it. */
    static List<Map<String, Object>> inventory(String defaultRoute) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", iface.getName());
                m.put("index", iface.getIndex());
                m.put("up", iface.isUp());
                m.put("loopback", iface.isLoopback());
                m.put("virtual", iface.isVirtual());
                m.put("multicast", iface.supportsMulticast());
                m.put("mac", mac(iface));
                List<String> v4 = new ArrayList<>();
                List<String> v6 = new ArrayList<>();
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address) v4.add(a.getHostAddress() + "/" + ia.getNetworkPrefixLength());
                    else if (a instanceof Inet6Address) v6.add(a.getHostAddress().replaceFirst("%.*$", "") + "/" + ia.getNetworkPrefixLength());
                }
                m.put("ipv4", v4);
                m.put("ipv6", v6);
                m.put("defaultRoute", iface.getName().equals(defaultRoute));
                out.add(m);
            }
        } catch (SocketException e) {
            // none readable
        }
        return out;
    }

    public static String mac(NetworkInterface iface) {
        try {
            byte[] hw = iface.getHardwareAddress();
            if (hw == null || hw.length == 0) return null;
            StringBuilder sb = new StringBuilder();
            for (byte b : hw) sb.append(sb.isEmpty() ? "" : ":").append(String.format("%02x", b));
            return sb.toString();
        } catch (SocketException e) {
            return null;
        }
    }

    /** The interface of the lowest-metric IPv4 default route, from /proc/net/route (this network namespace: the host's). */
    public static String defaultRouteInterface(Path procNetRoute) {
        try {
            String best = null;
            long bestMetric = Long.MAX_VALUE;
            for (String line : Files.readAllLines(procNetRoute)) {
                String[] f = line.trim().split("\\s+");
                if (f.length < 7 || f[0].equals("Iface")) continue;
                int flags = Integer.parseInt(f[3], 16);
                if (!f[1].equals("00000000") || (flags & 1) == 0) continue;
                long metric = Long.parseLong(f[6]);
                if (metric < bestMetric) { best = f[0]; bestMetric = metric; }
            }
            return best;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Sockets bound to UDP 5353 on this host besides ours: other mDNS responders such as avahi-daemon or systemd-resolved. */
    static int otherResponders() {
        int n = 0;
        for (String f : List.of("/proc/net/udp", "/proc/net/udp6")) {
            try {
                for (String line : Files.readAllLines(Path.of(f))) {
                    String[] cols = line.trim().split("\\s+");
                    if (cols.length > 1 && cols[1].toUpperCase(Locale.ROOT).endsWith(":14E9")) n++;
                }
            } catch (IOException | RuntimeException ignored) {
                // not Linux
            }
        }
        return Math.max(0, n - 1);
    }

    static String osHostname() {
        try {
            String h = Files.readString(Path.of("/proc/sys/kernel/hostname")).strip();
            if (!h.isEmpty()) return h;
        } catch (IOException ignored) {
            // not Linux
        }
        String env = System.getenv("HOSTNAME");
        if (env != null && !env.isBlank()) return env;
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            return null;
        }
    }

    private void joinInterfaces() {
        if (socket == null) return;
        Set<NetworkInterface> wanted = interfaceAddresses().keySet();
        for (NetworkInterface iface : new ArrayList<>(joined)) {
            if (wanted.contains(iface)) continue;
            try {
                socket.leaveGroup(new InetSocketAddress(GROUP, PORT), iface);
            } catch (IOException ignored) {
                // already gone
            }
            joined.remove(iface);
            log("Stopped listening on " + iface.getName());
        }
        for (NetworkInterface iface : wanted) {
            if (joined.contains(iface)) continue;
            try {
                socket.joinGroup(new InetSocketAddress(GROUP, PORT), iface);
                joined.add(iface);
                log("Listening on " + iface.getName());
            } catch (IOException e) {
                log("Could not join the mDNS group on " + iface.getName() + ": " + e.getMessage());
            }
        }
    }

    private void heartbeat() {
        try {
            AgentConfig c = config;
            String defaultRoute = defaultRouteInterface(Path.of("/proc/net/route"));
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("at", System.currentTimeMillis() / 1000);
            status.put("names", names.size());
            status.put("addresses", interfaceAddresses().entrySet().stream()
                    .map(e -> e.getKey().getName() + " " + e.getValue().getHostAddress()).toList());
            status.put("osHostname", osHostname());
            status.put("hostname", c.hostFqdn());
            status.put("hostnameState", hostState);
            status.put("services", c.enabled() ? c.services().stream().map(Service::fullName).toList() : List.of());
            status.put("otherResponders", otherResponders());
            status.put("defaultRoute", defaultRoute);
            status.put("interfaces", inventory(defaultRoute));
            writeAtomically("status", JSON.writeValueAsString(status) + "\n");
        } catch (IOException e) {
            // the UI shows the responder as not running
        }
    }

    private void writeDiscovered() {
        discoveredDirty = false;
        try {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Discovered d : discovered.values()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", d.fullName);
                m.put("instance", d.instance());
                m.put("type", d.type);
                m.put("host", d.host);
                m.put("port", d.port);
                m.put("txt", d.txt == null ? List.of() : d.txt);
                Set<String> addrs = d.host == null ? Set.of() : hostAddresses.getOrDefault(d.host, Set.of());
                m.put("addresses", new TreeSet<>(addrs));
                m.put("lastSeen", d.lastSeen / 1000);
                m.put("goodbye", d.goodbye);
                list.add(m);
            }
            writeAtomically("discovered.json", JSON.writeValueAsString(Map.of("at", System.currentTimeMillis() / 1000, "services", list)) + "\n");
        } catch (IOException e) {
            // retried with the next heartbeat
        }
    }

    private void writeAtomically(String file, String content) throws IOException {
        Path tmp = dir.resolve("." + file + ".tmp");
        Files.writeString(tmp, content);
        Files.move(tmp, dir.resolve(file), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** A browsed service instance. */
    static final class Discovered {
        final String fullName;
        final String type;
        volatile String host;
        volatile int port;
        volatile List<String> txt;
        volatile long lastSeen;
        volatile boolean goodbye;

        Discovered(String fullName, String type) {
            this.fullName = fullName;
            this.type = type;
        }

        String instance() {
            String suffix = "." + type;
            return fullName.toLowerCase(Locale.ROOT).endsWith(suffix) ? fullName.substring(0, fullName.length() - suffix.length()) : fullName;
        }
    }

    // ------------------------------------------------------------------ wire format

    record Question(String name, int type, boolean unicast) {}

    /** A resource record. Decoded fields (target, port, strings, address) are filled when parsed. */
    record Rr(String name, int type, boolean flush, int ttl, byte[] rdata, String target, String address, int port, List<String> strings) {
        static Rr a(String name, Inet4Address a, int ttl) {
            return new Rr(name, TYPE_A, true, ttl, a.getAddress(), null, a.getHostAddress(), 0, null);
        }

        static Rr ptr(String name, String target, int ttl) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeName(out, target);
            return new Rr(name, TYPE_PTR, false, ttl, out.toByteArray(), target, null, 0, null);
        }

        static Rr srv(String name, int priority, int weight, int port, String target, int ttl) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            u16(out, priority);
            u16(out, weight);
            u16(out, port);
            writeName(out, target);
            return new Rr(name, TYPE_SRV, true, ttl, out.toByteArray(), target, null, port, null);
        }

        static Rr txt(String name, List<String> strings, int ttl) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (strings.isEmpty()) out.write(0);
            for (String s : strings) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                int len = Math.min(b.length, 255);
                out.write(len);
                out.write(b, 0, len);
            }
            return new Rr(name, TYPE_TXT, true, ttl, out.toByteArray(), null, null, 0, strings);
        }

        Rr withTtl(int t) { return new Rr(name, type, flush, t, rdata, target, address, port, strings); }
        Rr withFlush(boolean f) { return new Rr(name, type, f, ttl, rdata, target, address, port, strings); }

        @Override
        public boolean equals(Object o) {
            return o instanceof Rr r && r.type == type && r.ttl == ttl && r.name.equalsIgnoreCase(name) && java.util.Arrays.equals(r.rdata, rdata);
        }

        @Override
        public int hashCode() {
            return name.toLowerCase(Locale.ROOT).hashCode() * 31 + type * 7 + java.util.Arrays.hashCode(rdata);
        }
    }

    record Query(int id, boolean response, List<Question> questions) {
        static Query parse(byte[] b, int len) {
            Message m = Message.parse(b, len);
            return m == null ? null : new Query(m.id(), m.response(), m.questions());
        }
    }

    /** A whole message: questions plus answer, authority and additional records. */
    record Message(int id, boolean response, List<Question> questions, List<Rr> records) {
        static Message parse(byte[] b, int len) {
            if (len < 12) return null;
            int id = r16(b, 0);
            int flags = r16(b, 2);
            int qd = r16(b, 4);
            int rrCount = r16(b, 6) + r16(b, 8) + r16(b, 10);
            int[] pos = {12};
            List<Question> qs = new ArrayList<>();
            for (int i = 0; i < qd && i < 64; i++) {
                String name = readName(b, len, pos);
                if (name == null || pos[0] + 4 > len) return null;
                int type = r16(b, pos[0]);
                int cls = r16(b, pos[0] + 2);
                pos[0] += 4;
                qs.add(new Question(name.toLowerCase(Locale.ROOT), type, (cls & 0x8000) != 0));
            }
            List<Rr> rrs = new ArrayList<>();
            for (int i = 0; i < rrCount && i < 256; i++) {
                String name = readName(b, len, pos);
                if (name == null || pos[0] + 10 > len) break;
                int type = r16(b, pos[0]);
                int cls = r16(b, pos[0] + 2);
                int ttl = (r16(b, pos[0] + 4) << 16) | r16(b, pos[0] + 6);
                int rdlen = r16(b, pos[0] + 8);
                int start = pos[0] + 10;
                if (start + rdlen > len) break;
                byte[] rdata = java.util.Arrays.copyOfRange(b, start, start + rdlen);
                String target = null;
                String address = null;
                int port = 0;
                List<String> strings = null;
                switch (type) {
                    case TYPE_A -> { if (rdlen == 4) address = (rdata[0] & 0xff) + "." + (rdata[1] & 0xff) + "." + (rdata[2] & 0xff) + "." + (rdata[3] & 0xff); }
                    case TYPE_PTR -> target = readName(b, len, new int[] {start});
                    case TYPE_SRV -> {
                        if (rdlen >= 7) {
                            port = r16(b, start + 4);
                            target = readName(b, len, new int[] {start + 6});
                        }
                    }
                    case TYPE_TXT -> {
                        strings = new ArrayList<>();
                        int p = start;
                        while (p < start + rdlen) {
                            int l = b[p] & 0xff;
                            if (p + 1 + l > start + rdlen) break;
                            if (l > 0) strings.add(new String(b, p + 1, l, StandardCharsets.UTF_8));
                            p += 1 + l;
                        }
                    }
                    default -> { }
                }
                rrs.add(new Rr(name, type, (cls & 0x8000) != 0, ttl, rdata, target, address, port, strings));
                pos[0] = start + rdlen;
            }
            return new Message(id, (flags & 0x8000) != 0, qs, rrs);
        }
    }

    /** A response with an A record per name and address. cache-flush marks these records as unique (RFC 6762 §10.2). */
    static byte[] response(int id, List<Question> echo, Set<String> names, List<Inet4Address> addresses, int ttl, boolean cacheFlush) {
        List<Rr> answers = new ArrayList<>();
        for (String n : names) for (Inet4Address a : addresses) answers.add(Rr.a(n, a, ttl).withFlush(cacheFlush));
        return message(id, echo, answers, List.of());
    }

    static byte[] message(int id, List<Question> echo, List<Rr> answers, List<Rr> additionals) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u16(out, id);
        u16(out, 0x8400); // QR (response) + AA (authoritative)
        u16(out, echo.size());
        u16(out, answers.size());
        u16(out, 0);
        u16(out, additionals.size());
        for (Question q : echo) {
            writeName(out, q.name());
            u16(out, q.type());
            u16(out, CLASS_IN);
        }
        for (Rr r : answers) writeRr(out, r);
        for (Rr r : additionals) writeRr(out, r);
        return out.toByteArray();
    }

    static byte[] queryMessage(List<Question> questions) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u16(out, 0);
        u16(out, 0);
        u16(out, questions.size());
        u16(out, 0);
        u16(out, 0);
        u16(out, 0);
        for (Question q : questions) {
            writeName(out, q.name());
            u16(out, q.type());
            u16(out, CLASS_IN | (q.unicast() ? 0x8000 : 0));
        }
        return out.toByteArray();
    }

    private static void writeRr(ByteArrayOutputStream out, Rr r) {
        writeName(out, r.name());
        u16(out, r.type());
        u16(out, CLASS_IN | (r.flush() ? 0x8000 : 0));
        u32(out, r.ttl());
        u16(out, r.rdata().length);
        out.writeBytes(r.rdata());
    }

    /** Reads a (possibly compressed) name at pos[0], advancing it past the name. */
    static String readName(byte[] b, int len, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int p = pos[0];
        boolean jumped = false;
        for (int hops = 0; hops < 64; hops++) {
            if (p >= len) return null;
            int l = b[p] & 0xff;
            if (l == 0) {
                if (!jumped) pos[0] = p + 1;
                return sb.toString();
            }
            if ((l & 0xc0) == 0xc0) {
                if (p + 1 >= len) return null;
                if (!jumped) pos[0] = p + 2;
                p = ((l & 0x3f) << 8) | (b[p + 1] & 0xff);
                jumped = true;
                continue;
            }
            if (p + 1 + l > len) return null;
            if (!sb.isEmpty()) sb.append('.');
            sb.append(new String(b, p + 1, l, StandardCharsets.UTF_8));
            p += 1 + l;
        }
        return null;
    }

    private static void writeName(ByteArrayOutputStream out, String name) {
        for (String label : name.split("\\.")) {
            if (label.isEmpty()) continue;
            byte[] l = label.getBytes(StandardCharsets.UTF_8);
            int len = Math.min(l.length, 63);
            out.write(len);
            out.write(l, 0, len);
        }
        out.write(0);
    }

    private static void u16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xff);
        out.write(v & 0xff);
    }

    private static void u32(ByteArrayOutputStream out, int v) {
        u16(out, (v >> 16) & 0xffff);
        u16(out, v & 0xffff);
    }

    static int r16(byte[] b, int i) {
        return ((b[i] & 0xff) << 8) | (b[i + 1] & 0xff);
    }

    private static int toInt(byte[] a) {
        return ((a[0] & 0xff) << 24) | ((a[1] & 0xff) << 16) | ((a[2] & 0xff) << 8) | (a[3] & 0xff);
    }

    private static InetAddress group() {
        try {
            return InetAddress.getByName("224.0.0.251");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void log(String msg) {
        System.out.println("[mdns] " + msg);
    }

    /** For tests: set the state that queries are answered from. */
    void configure(AgentConfig c, Set<String> appNames, String state) {
        this.config = c;
        this.names = appNames;
        this.hostState = state;
    }

    Map<String, Discovered> discovered() {
        return discovered;
    }

    Map<String, Set<String>> hostAddresses() {
        return hostAddresses;
    }
}
