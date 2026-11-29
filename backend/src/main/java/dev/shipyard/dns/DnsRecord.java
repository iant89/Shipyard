package dev.shipyard.dns;

/**
 * A DNS record in Shipyard's database. {@code managedByShipyard=false} records were found in the
 * provider and are only tracked: Shipyard never changes or deletes them.
 *
 * @param status PENDING, ACTIVE, MANUAL (add it to your DNS yourself), CONFLICT, ERROR
 */
public record DnsRecord(String id, String hostname, String recordType, String value, int ttl, String applicationId, String serverId,
                        boolean managedByShipyard, String provider, String status, String detail, String createdAt, String updatedAt) {

    public DnsRecord with(String value, String provider, String status, String detail, String updatedAt) {
        return new DnsRecord(id, hostname, recordType, value, ttl, applicationId, serverId, managedByShipyard, provider, status, detail,
                createdAt, updatedAt);
    }
}
