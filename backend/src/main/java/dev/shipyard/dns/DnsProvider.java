package dev.shipyard.dns;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * A local DNS server Shipyard manages records in (Pi-hole, dnsmasq, …). Deployment
 * and application code never talk to a provider directly: they go through
 * {@link DnsRecordManager}, which owns the desired state and the ownership rules.
 */
public interface DnsProvider {

    /** A record as the provider holds it. */
    record Record(String hostname, String type, String value, int ttl) {
        public Record {
            hostname = hostname.toLowerCase(Locale.ROOT);
            type = type == null ? "A" : type.toUpperCase(Locale.ROOT);
        }

        public boolean sameName(Record o) {
            return hostname.equals(o.hostname) && type.equals(o.type);
        }
    }

    record ConnectionResult(boolean ok, String message) {}

    /** manual, pihole, dnsmasq, … */
    String name();

    String displayName();

    /**
     * False when records are not served by anything Shipyard writes to (manual mode):
     * the user adds them to their DNS, and their status is MANUAL.
     */
    default boolean authoritative() {
        return true;
    }

    Record createRecord(Record record);

    /** Replaces {@code existing} with {@code replacement} (same hostname and type). */
    Record updateRecord(Record existing, Record replacement);

    void deleteRecord(Record record);

    default Optional<Record> getRecord(String hostname, String type) {
        String h = hostname.toLowerCase(Locale.ROOT);
        return listRecords().stream().filter(r -> r.hostname().equals(h) && r.type().equalsIgnoreCase(type)).findFirst();
    }

    /** Every record the provider holds, including ones Shipyard does not own. */
    List<Record> listRecords();

    ConnectionResult testConnection();
}
