package dev.shipyard.dns;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * dnsmasq (and anything that reads hosts files): records live in a hosts-format file
 * that dnsmasq loads with {@code hostsdir=<dir>} (re-read automatically on change) or
 * {@code addn-hosts=<file>} (re-read on SIGHUP). Shipyard only writes between its
 * {@code # BEGIN shipyard} / {@code # END shipyard} markers; every other line in the
 * file is kept as it is and counts as a record Shipyard does not own.
 */
public class DnsmasqDnsProvider implements DnsProvider {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    static final String BEGIN = "# BEGIN shipyard (managed by Shipyard: edits inside this block are overwritten)";
    static final String END = "# END shipyard";

    private final Path file;

    public DnsmasqDnsProvider(Path file) {
        this.file = file;
    }

    @Override
    public String name() {
        return "dnsmasq";
    }

    @Override
    public String displayName() {
        return "dnsmasq hosts file";
    }

    @Override
    public Record createRecord(Record r) {
        lock.lock();
        try {
            Parsed p = read();
            p.managed.removeIf(x -> x.sameName(r) && x.value().equals(r.value()));
            p.managed.add(r);
            write(p);
            return r;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Record updateRecord(Record existing, Record replacement) {
        lock.lock();
        try {
            Parsed p = read();
            p.managed.removeIf(x -> x.sameName(existing) && x.value().equals(existing.value()));
            p.managed.add(replacement);
            write(p);
            return replacement;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteRecord(Record r) {
        lock.lock();
        try {
            Parsed p = read();
            if (p.managed.removeIf(x -> x.sameName(r) && x.value().equals(r.value()))) write(p);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<Record> listRecords() {
        lock.lock();
        try {
            Parsed p = read();
            List<Record> all = new ArrayList<>(p.managed);
            all.addAll(p.foreign);
            return all;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public ConnectionResult testConnection() {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Parsed p = read();
            write(p);
            return new ConnectionResult(true, "Writing " + file + " (" + p.managed.size() + " Shipyard records). Point dnsmasq at it with hostsdir="
                    + file.toAbsolutePath().getParent() + " or addn-hosts=" + file);
        } catch (IOException | DnsProviderException e) {
            return new ConnectionResult(false, "Cannot write " + file + ": " + e.getMessage());
        }
    }

    private record Parsed(List<String> before, List<Record> managed, List<String> after, List<Record> foreign) {}

    private Parsed read() {
        List<String> before = new ArrayList<>();
        List<Record> managed = new ArrayList<>();
        List<String> after = new ArrayList<>();
        List<Record> foreign = new ArrayList<>();
        if (!Files.exists(file)) return new Parsed(before, managed, after, foreign);
        try {
            int section = 0; // 0 before, 1 inside, 2 after
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (section == 0 && t.startsWith("# BEGIN shipyard")) { section = 1; continue; }
                if (section == 1 && t.startsWith(END)) { section = 2; continue; }
                if (section == 1) {
                    managed.addAll(parse(t));
                } else {
                    (section == 0 ? before : after).add(line);
                    foreign.addAll(parse(t));
                }
            }
            return new Parsed(before, managed, after, foreign);
        } catch (IOException e) {
            throw new DnsProviderException("Cannot read " + file + ": " + e.getMessage());
        }
    }

    private static List<Record> parse(String line) {
        List<Record> out = new ArrayList<>();
        int hash = line.indexOf('#');
        String t = (hash >= 0 ? line.substring(0, hash) : line).strip();
        if (t.isEmpty()) return out;
        String[] f = t.split("\\s+");
        for (int i = 1; i < f.length; i++) out.add(new Record(f[i], f[0].contains(":") ? "AAAA" : "A", f[0], 0));
        return out;
    }

    private void write(Parsed p) {
        StringBuilder sb = new StringBuilder();
        p.before.forEach(l -> sb.append(l).append('\n'));
        sb.append(BEGIN).append('\n');
        p.managed.stream().sorted(java.util.Comparator.comparing(Record::hostname))
                .forEach(r -> sb.append(r.value()).append(' ').append(r.hostname()).append('\n'));
        sb.append(END).append('\n');
        p.after.forEach(l -> sb.append(l).append('\n'));
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling("." + file.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new DnsProviderException("Cannot write " + file + ": " + e.getMessage());
        }
    }
}
