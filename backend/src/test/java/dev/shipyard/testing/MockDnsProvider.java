package dev.shipyard.testing;

import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsProviderException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** In-memory DNS server for tests: records, call counters, and switchable failures. Also resolves names. */
public class MockDnsProvider implements DnsProvider {
    public final List<Record> records = new CopyOnWriteArrayList<>();
    public final AtomicInteger creates = new AtomicInteger();
    public final AtomicInteger updates = new AtomicInteger();
    public final AtomicInteger deletes = new AtomicInteger();
    public final AtomicInteger lists = new AtomicInteger();
    /** Every call fails as if the server were down. */
    public volatile boolean unavailable;
    /** createRecord fails (the server refuses writes). */
    public volatile boolean failWrites;

    @Override public String name() { return "mock"; }
    @Override public String displayName() { return "Mock DNS"; }

    @Override
    public Record createRecord(Record r) {
        check();
        if (failWrites) throw new DnsProviderException("Mock DNS refuses writes");
        creates.incrementAndGet();
        records.add(r);
        return r;
    }

    @Override
    public Record updateRecord(Record existing, Record replacement) {
        check();
        updates.incrementAndGet();
        records.removeIf(x -> x.sameName(existing) && x.value().equals(existing.value()));
        records.add(replacement);
        return replacement;
    }

    @Override
    public void deleteRecord(Record r) {
        check();
        deletes.incrementAndGet();
        records.removeIf(x -> x.sameName(r) && x.value().equals(r.value()));
    }

    @Override
    public List<Record> listRecords() {
        check();
        lists.incrementAndGet();
        return new ArrayList<>(records);
    }

    @Override
    public ConnectionResult testConnection() {
        return unavailable ? new ConnectionResult(false, "Mock DNS is down") : new ConnectionResult(true, "Mock DNS");
    }

    /** What a client would get when resolving {@code hostname}. */
    public Optional<String> resolve(String hostname) {
        return records.stream().filter(r -> r.hostname().equals(hostname) && r.type().equals("A")).map(Record::value).findFirst();
    }

    /** A record someone else created (Shipyard must never touch it). */
    public void foreign(String hostname, String value) {
        records.add(new Record(hostname, "A", value, 0));
    }

    private void check() {
        if (unavailable) throw new DnsProviderException("Mock DNS is down");
    }
}
