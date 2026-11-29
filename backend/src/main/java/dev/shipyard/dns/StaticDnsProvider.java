package dev.shipyard.dns;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manual mode: Shipyard keeps the records it wants and shows them in the UI, and the
 * user adds them to their own DNS (router, hosts file, wildcard record). Nothing external
 * is written, so records are MANUAL rather than ACTIVE.
 */
public class StaticDnsProvider implements DnsProvider {
    private final Map<String, Record> records = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return "manual";
    }

    @Override
    public String displayName() {
        return "Manual (static)";
    }

    @Override
    public boolean authoritative() {
        return false;
    }

    @Override
    public Record createRecord(Record record) {
        records.put(key(record), record);
        return record;
    }

    @Override
    public Record updateRecord(Record existing, Record replacement) {
        records.remove(key(existing));
        records.put(key(replacement), replacement);
        return replacement;
    }

    @Override
    public void deleteRecord(Record record) {
        records.remove(key(record));
    }

    @Override
    public List<Record> listRecords() {
        return new ArrayList<>(records.values());
    }

    @Override
    public ConnectionResult testConnection() {
        return new ConnectionResult(true, "Manual mode: add the records Shipyard lists to your DNS server yourself");
    }

    private static String key(Record r) {
        return r.hostname() + "/" + r.type();
    }
}
