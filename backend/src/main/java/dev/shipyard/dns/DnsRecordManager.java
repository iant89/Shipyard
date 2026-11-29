package dev.shipyard.dns;

import dev.shipyard.common.Ids;
import dev.shipyard.common.Time;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import dev.shipyard.networking.ComponentHealth;
import dev.shipyard.networking.ComponentStatus;
import dev.shipyard.networking.NetworkSettingsService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Owns Shipyard's DNS records. The database is the source of truth for which records
 * Shipyard owns and where they should point; the provider holds the actual state.
 *
 * <p>Ownership rules:
 * <ul>
 *   <li>A record is only created when the provider has nothing for that name.</li>
 *   <li>A record is only updated or deleted when the provider's value is the one Shipyard wrote.</li>
 *   <li>A provider record Shipyard did not write is never changed or deleted: a different value is a
 *       CONFLICT; the same value is tracked as not managed ({@code managedByShipyard=false}).</li>
 * </ul>
 * The provider's records are cached for a minute so UI requests never hit the provider.
 */
@Service
public class DnsRecordManager {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(DnsRecordManager.class);
    private static final long CACHE_MS = 60_000;

    /** What Shipyard wants: hostname → value. {@code applicationId} is null for server records. */
    public record Desired(String hostname, String type, String value, String applicationId) {
        public Desired {
            hostname = hostname.toLowerCase(Locale.ROOT);
            type = type == null ? "A" : type;
        }
    }

    /**
     * Result of ensuring one record.
     *
     * @param status ACTIVE, MANUAL, EXTERNAL (exists, not ours, points where we want), DISABLED (automatic DNS off),
     *               CONFLICT, ERROR, UNAVAILABLE (no LAN address)
     * @param created true when this call created the record (for rollback)
     */
    public record Outcome(String hostname, String status, String detail, boolean created) {
        public boolean ok() {
            return status.equals("ACTIVE") || status.equals("MANUAL") || status.equals("EXTERNAL") || status.equals("DISABLED");
        }
    }

    public record ReconcileResult(int created, int updated, int deleted, int conflicts, int errors, List<Outcome> outcomes) {}

    private final DnsRecordRepository repo;
    private final DnsProviders providers;
    private final NetworkSettingsService settings;
    private final EventBus events;
    private volatile List<DnsProvider.Record> cache;
    private volatile long cacheAt;
    private volatile String cacheProvider;
    private volatile ComponentStatus status = ComponentStatus.of(ComponentHealth.DEGRADED, "Not checked yet");
    private volatile Boolean connected;

    public DnsRecordManager(DnsRecordRepository repo, DnsProviders providers, NetworkSettingsService settings, EventBus events) {
        this.repo = repo;
        this.providers = providers;
        this.settings = settings;
        this.events = events;
    }

    // ------------------------------------------------------------------ queries

    public List<DnsRecord> records() {
        return repo.findAll();
    }

    public List<DnsRecord> recordsFor(String applicationId) {
        return repo.findByApplication(applicationId);
    }

    public ComponentStatus status() {
        if (!settings.get().automaticDns()) return ComponentStatus.of(ComponentHealth.DISABLED, "Automatic DNS is off");
        return status;
    }

    public DnsProvider provider() {
        return providers.current();
    }

    public DnsProvider.ConnectionResult testConnection() {
        DnsProvider p = providers.current();
        DnsProvider.ConnectionResult r;
        try {
            r = p.testConnection();
        } catch (RuntimeException e) {
            r = new DnsProvider.ConnectionResult(false, e.getMessage());
        }
        markConnected(p, r.ok(), r.message());
        invalidate();
        return r;
    }

    /** What the provider holds for a name (cached), to verify resolution. */
    public Optional<String> resolve(String hostname) {
        try {
            return actual(false).stream().filter(r -> r.hostname().equals(hostname.toLowerCase(Locale.ROOT)) && r.type().equals("A"))
                    .map(DnsProvider.Record::value).findFirst();
        } catch (DnsProviderException e) {
            return Optional.empty();
        }
    }

    /** A provider record for this name that Shipyard does not own (for hostname conflict checks), if any. */
    public Optional<DnsProvider.Record> foreignRecord(String hostname) {
        String h = hostname.toLowerCase(Locale.ROOT);
        Optional<DnsRecord> ours = repo.find(h, "A").filter(DnsRecord::managedByShipyard);
        try {
            return actual(false).stream()
                    .filter(r -> r.hostname().equals(h))
                    .filter(r -> ours.isEmpty() || !r.value().equals(ours.get().value()))
                    .findFirst();
        } catch (DnsProviderException e) {
            return Optional.empty();
        }
    }

    public void invalidate() {
        cache = null;
    }

    // ------------------------------------------------------------------ changes

    /** Ensures one record exists and points to {@code desired.value()}. Never throws. */
    public Outcome ensure(Desired d) {
        lock.lock();
        try {
            if (!settings.get().automaticDns()) return new Outcome(d.hostname(), "DISABLED", "Automatic DNS is off", false);
            if (d.value() == null) {
                Outcome o = new Outcome(d.hostname(), "UNAVAILABLE", "The server's LAN address is unknown", false);
                remember(d, null, "ERROR", o.detail());
                return o;
            }
            DnsProvider p = providers.current();
            try {
                return ensure(d, p, actual(false));
            } catch (DnsProviderException e) {
                markConnected(p, false, e.getMessage());
                log.warn("[DNS] Could not ensure {}: {}", d.hostname(), e.getMessage());
                remember(d, p.name(), "ERROR", e.getMessage());
                return new Outcome(d.hostname(), "ERROR", e.getMessage(), false);
            }
        } finally {
            lock.unlock();
        }
    }

    private Outcome ensure(Desired d, DnsProvider p, List<DnsProvider.Record> actual) {
        Optional<DnsRecord> dbOpt = repo.find(d.hostname(), d.type());
        DnsRecord db = dbOpt.orElse(null);
        List<DnsProvider.Record> ext = actual.stream().filter(r -> r.hostname().equals(d.hostname()) && r.type().equals(d.type())).toList();
        String okStatus = p.authoritative() ? "ACTIVE" : "MANUAL";
        String now = Time.now();

        if (db != null && !db.managedByShipyard()) {
            // Tracked, not ours: never touched. Fine while it points where we want.
            boolean same = ext.stream().anyMatch(r -> r.value().equals(d.value()));
            if (ext.isEmpty()) {
                repo.delete(db.id()); // the foreign record is gone: we may create ours
                return ensure(d, p, actual);
            }
            repo.update(db.with(ext.get(0).value(), p.name(), same ? "ACTIVE" : "CONFLICT",
                    same ? "Existing record, not managed by Shipyard" : "Existing record points to " + ext.get(0).value() + "; not changed", now));
            return same ? new Outcome(d.hostname(), "EXTERNAL", "Existing record, not managed by Shipyard", false)
                    : new Outcome(d.hostname(), "CONFLICT", d.hostname() + " already points to " + ext.get(0).value() + " (not managed by Shipyard)", false);
        }

        if (ext.isEmpty()) {
            p.createRecord(new DnsProvider.Record(d.hostname(), d.type(), d.value(), 300));
            noteWrite(p);
            boolean isNew = db == null || !d.value().equals(db.value()) || !okStatus.equals(db.status());
            DnsRecord saved = upsert(db, d, p.name(), okStatus, p.authoritative() ? null : "Add this record to your DNS server");
            if (isNew) {
                log.info("[DNS] Record created: hostname={} address={} provider={}", d.hostname(), d.value(), p.name());
                publish(EventTypes.DNS_RECORD_CREATED, saved);
            }
            return new Outcome(d.hostname(), okStatus, null, true);
        }

        boolean onlyDesired = ext.stream().allMatch(r -> r.value().equals(d.value()));
        if (onlyDesired) {
            if (db == null) {
                // Someone else created exactly this record: track it, but it is not ours to change or delete.
                DnsRecord tracked = new DnsRecord(Ids.uuid(), d.hostname(), d.type(), d.value(), 300, d.applicationId(), null, false, p.name(),
                        "ACTIVE", "Existing record, not managed by Shipyard", now, now);
                repo.insert(tracked);
                return new Outcome(d.hostname(), "EXTERNAL", tracked.detail(), false);
            }
            if (!d.value().equals(db.value()) || !okStatus.equals(db.status()) || !Objects.equals(d.applicationId(), db.applicationId())) {
                upsert(db, d, p.name(), okStatus, null);
            }
            return new Outcome(d.hostname(), okStatus, null, false);
        }

        // The provider has other values. Only replace them if every one is a value Shipyard wrote.
        boolean ours = db != null && ext.stream().allMatch(r -> r.value().equals(db.value()) || r.value().equals(d.value()));
        if (ours) {
            DnsProvider.Record old = ext.stream().filter(r -> r.value().equals(db.value())).findFirst().orElseThrow();
            p.updateRecord(old, new DnsProvider.Record(d.hostname(), d.type(), d.value(), 300));
            noteWrite(p);
            DnsRecord saved = upsert(db, d, p.name(), okStatus, null);
            log.info("[DNS] Record updated: hostname={} old={} new={}", d.hostname(), db.value(), d.value());
            publish(EventTypes.DNS_RECORD_UPDATED, saved);
            return new Outcome(d.hostname(), okStatus, null, false);
        }
        String other = ext.stream().map(DnsProvider.Record::value).filter(v -> !v.equals(d.value())).findFirst().orElse("?");
        String detail = d.hostname() + " already points to " + other + " in " + p.displayName() + " (not managed by Shipyard); not changed";
        upsert(db, d, p.name(), "CONFLICT", detail);
        log.warn("[DNS] Conflict: hostname={} existing={} wanted={}", d.hostname(), other, d.value());
        return new Outcome(d.hostname(), "CONFLICT", detail, false);
    }

    /** Removes a Shipyard-owned record. Records Shipyard does not own are only forgotten, never deleted. */
    public boolean remove(String hostname, String type) {
        lock.lock();
        try {
            Optional<DnsRecord> db = repo.find(hostname.toLowerCase(Locale.ROOT), type == null ? "A" : type);
            return db.map(this::remove).orElse(false);
        } finally {
            lock.unlock();
        }
    }

    public void removeForApplication(String applicationId) {
        lock.lock();
        try {
            for (DnsRecord r : repo.findByApplication(applicationId)) remove(r);
        } finally {
            lock.unlock();
        }
    }

    private boolean remove(DnsRecord r) {
        if (!r.managedByShipyard()) {
            repo.delete(r.id());
            return true;
        }
        DnsProvider p = r.provider() == null ? providers.current() : providers.forName(r.provider());
        if (p == null) p = providers.current();
        try {
            List<DnsProvider.Record> actual = actual(false, p);
            // Only delete what we wrote: same name, same value.
            Optional<DnsProvider.Record> mine = actual.stream()
                    .filter(x -> x.hostname().equals(r.hostname()) && x.type().equals(r.recordType()) && x.value().equals(r.value())).findFirst();
            // Only rows whose record Shipyard actually wrote (ACTIVE or MANUAL); a failed or conflicting attempt owns nothing.
            if (mine.isPresent() && written(r)) {
                p.deleteRecord(mine.get());
                noteWrite(p);
            }
            repo.delete(r.id());
            log.info("[DNS] Record deleted: hostname={} address={} provider={}", r.hostname(), r.value(), p.name());
            publish(EventTypes.DNS_RECORD_DELETED, r);
            return true;
        } catch (DnsProviderException e) {
            markConnected(p, false, e.getMessage());
            repo.update(r.with(r.value(), r.provider(), r.status(), "Could not delete: " + e.getMessage(), Time.now()));
            log.warn("[DNS] Could not delete {}: {}", r.hostname(), e.getMessage());
            return false;
        }
    }

    /**
     * Makes the provider match {@code desired}: creates and updates those records and deletes
     * Shipyard-owned records nobody wants any more (orphans). Idempotent: with nothing to change
     * it only reads the (cached) provider records.
     */
    public ReconcileResult reconcile(List<Desired> desired, boolean force) {
        lock.lock();
        try {
            if (!settings.get().automaticDns()) return new ReconcileResult(0, 0, 0, 0, 0, List.of());
            DnsProvider p = providers.current();
            List<Outcome> outcomes = new ArrayList<>();
            int created = 0, updated = 0, deleted = 0, conflicts = 0, errors = 0;
            Map<String, DnsRecord> before = new LinkedHashMap<>();
            for (DnsRecord r : repo.findAll()) before.put(r.hostname() + "/" + r.recordType(), r);
            Set<String> wanted = new HashSet<>();
            try {
                List<DnsProvider.Record> actual = actual(force);
                markConnected(p, true, "Connected");
                // Records left in a provider that is no longer selected: clean them up there.
                for (DnsRecord r : before.values()) {
                    if (r.managedByShipyard() && r.provider() != null && !r.provider().equals(p.name())) {
                        if (remove(r)) deleted++;
                    }
                }
                for (Desired d : desired) {
                    wanted.add(d.hostname() + "/" + d.type());
                    Outcome o;
                    if (d.value() == null) {
                        o = new Outcome(d.hostname(), "UNAVAILABLE", "The server's LAN address is unknown", false);
                    } else {
                        DnsRecord prev = before.get(d.hostname() + "/" + d.type());
                        o = ensure(d, p, actual(false));
                        if (o.created()) created++;
                        else if (prev != null && prev.managedByShipyard() && !d.value().equals(prev.value()) && o.ok()) updated++;
                    }
                    if (o.status().equals("CONFLICT")) conflicts++;
                    if (o.status().equals("ERROR") || o.status().equals("UNAVAILABLE")) errors++;
                    outcomes.add(o);
                }
                for (DnsRecord r : repo.findAll()) {
                    if (wanted.contains(r.hostname() + "/" + r.recordType())) continue;
                    if (remove(r) && r.managedByShipyard()) deleted++;
                }
                String msg = p.authoritative() ? "Connected to " + p.displayName() : "Manual mode: add the listed records to your DNS server";
                if (errors > 0) msg = errors + " record(s) could not be written";
                else if (conflicts > 0) msg = conflicts + " hostname(s) conflict with records Shipyard does not own";
                status = ComponentStatus.of(errors > 0 ? ComponentHealth.DEGRADED : conflicts > 0 ? ComponentHealth.DEGRADED : ComponentHealth.HEALTHY, msg);
            } catch (DnsProviderException e) {
                markConnected(p, false, e.getMessage());
                log.warn("[DNS] Reconciliation failed: {}", e.getMessage());
                errors++;
            }
            if (created + updated + deleted > 0) {
                log.info("[DNS] Reconciled: created={} updated={} deleted={} conflicts={} errors={}", created, updated, deleted, conflicts, errors);
            }
            return new ReconcileResult(created, updated, deleted, conflicts, errors, outcomes);
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ internals

    private List<DnsProvider.Record> actual(boolean force) {
        return actual(force, providers.current());
    }

    private List<DnsProvider.Record> actual(boolean force, DnsProvider p) {
        if (p != providers.current()) return p.listRecords();
        List<DnsProvider.Record> c = cache;
        if (!force && c != null && p.name().equals(cacheProvider) && System.currentTimeMillis() - cacheAt < CACHE_MS) return c;
        List<DnsProvider.Record> fresh = List.copyOf(p.listRecords());
        cache = fresh;
        cacheAt = System.currentTimeMillis();
        cacheProvider = p.name();
        return fresh;
    }

    /** After a write, re-read the provider on next use so the cache never hides our own change. */
    private void noteWrite(DnsProvider p) {
        if (p == providers.current()) cache = null;
    }

    private DnsRecord upsert(DnsRecord db, Desired d, String provider, String status, String detail) {
        String now = Time.now();
        if (db == null) {
            DnsRecord r = new DnsRecord(Ids.uuid(), d.hostname(), d.type(), d.value(), 300, d.applicationId(), null, true, provider, status, detail, now, now);
            repo.insert(r);
            return r;
        }
        DnsRecord r = new DnsRecord(db.id(), db.hostname(), db.recordType(), d.value(), db.ttl(), d.applicationId(), db.serverId(), true,
                provider, status, detail, db.createdAt(), now);
        repo.update(r);
        return r;
    }

    /** Records a failed attempt so the UI shows it and the reconciler retries; never claims ownership of a provider record. */
    private void remember(Desired d, String provider, String status, String detail) {
        Optional<DnsRecord> db = repo.find(d.hostname(), d.type());
        if (db.isPresent()) {
            DnsRecord r = db.get();
            if (!r.managedByShipyard()) return;
            // A record we wrote stays ACTIVE (it is most likely still served); the failure goes in the detail.
            String keep = written(r) ? r.status() : status;
            repo.update(r.with(r.value(), provider == null ? r.provider() : provider, keep, (written(r) ? "Last check failed: " : "") + detail, Time.now()));
            return;
        }
        String now = Time.now();
        repo.insert(new DnsRecord(Ids.uuid(), d.hostname(), d.type(), d.value() == null ? "" : d.value(), 300, d.applicationId(), null, true,
                provider, status, detail, now, now));
    }

    private static boolean written(DnsRecord r) {
        return "ACTIVE".equals(r.status()) || "MANUAL".equals(r.status());
    }

    private void markConnected(DnsProvider p, boolean ok, String message) {
        Boolean was = connected;
        connected = ok;
        if (!ok) status = ComponentStatus.of(ComponentHealth.UNAVAILABLE, message);
        if (was == null || was != ok) {
            if (ok) log.info("[DNS] Provider connected: {}", p.displayName());
            else log.warn("[DNS] Provider unavailable: {}: {}", p.displayName(), message);
            events.publish(ok ? EventTypes.DNS_PROVIDER_CONNECTED : EventTypes.DNS_PROVIDER_DISCONNECTED, null, null,
                    Map.of("provider", p.name(), "message", message == null ? "" : message));
        }
    }

    private void publish(String type, DnsRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hostname", r.hostname());
        m.put("type", r.recordType());
        m.put("value", r.value());
        m.put("applicationId", r.applicationId());
        m.put("managed", r.managedByShipyard());
        events.publish(type, r.applicationId(), null, m);
    }
}
