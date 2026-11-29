package dev.shipyard.settings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.storage.DatabaseMigrator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runtime platform settings. Defaults come from {@link PlatformProperties}
 * (SHIPYARD_* environment variables); values saved from the UI are stored
 * as JSON in {@code platform_settings} under the record component's name
 * and win over the default. Resetting a setting deletes its row, so it
 * follows the environment again.
 */
@Service
public class SettingsService {
    private static final Logger log = LoggerFactory.getLogger(SettingsService.class);
    private static final String PREFIX = "setting.";

    /** The result of a change: what was saved and which keys actually changed value. */
    public record Change(PlatformSettings before, PlatformSettings after, List<String> changed) {
        public boolean changedAny(String... keys) {
            for (String k : keys) if (changed.contains(k)) return true;
            return false;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PlatformSettings defaults;
    private volatile PlatformSettings current;
    private volatile Map<String, Object> overrides = Map.of();

    /** Takes the migrator so the schema exists before the stored settings are read. */
    public SettingsService(JdbcTemplate jdbc, ObjectMapper mapper, PlatformProperties props, DatabaseMigrator migrator) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.defaults = defaultsFrom(props);
        reload();
    }

    /** Built-in defaults for settings the environment does not cover. */
    public static PlatformSettings defaultsFrom(PlatformProperties p) {
        return new PlatformSettings(p.baseDomain(), p.platformDomain(), p.acmeEmail(), p.mdns(),
                p.workerThreads(), p.retainDeployments(), p.crashRestartThreshold(), p.allowLocalRepositories(),
                true, false, true, true, true, "HTTP", 60, "unless-stopped", 1.0, 512,
                8.0, 8192);
    }

    public PlatformSettings current() {
        return current;
    }

    public PlatformSettings defaults() {
        return defaults;
    }

    /** Names of settings saved from the UI (differing from the environment default or not). */
    public List<String> overridden() {
        return List.copyOf(new TreeSet<>(overrides.keySet()));
    }

    /**
     * Applies a partial update: each key is a {@link PlatformSettings} component;
     * a value replaces it, {@code null} resets it to the default. The merged
     * result is validated as a whole before anything is written.
     */
    @Transactional
    public synchronized Change update(Map<String, Object> patch) {
        PlatformSettings before = current;
        PlatformSettings after = preview(patch);
        // Store the normalized value (e.g. a lowercased hostname), not the raw input.
        Map<String, Object> afterMap = toMap(after);
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            if (e.getValue() == null) {
                jdbc.update("DELETE FROM platform_settings WHERE key = ?", PREFIX + e.getKey());
            } else {
                jdbc.update("INSERT INTO platform_settings(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                        PREFIX + e.getKey(), json(afterMap.get(e.getKey())));
            }
        }
        Map<String, Object> beforeMap = toMap(before);
        List<String> changed = new ArrayList<>();
        for (String key : KEYS) if (!Objects.equals(beforeMap.get(key), afterMap.get(key))) changed.add(key);
        reload();
        log.info("Settings changed: {}", changed.isEmpty() ? "none" : changed);
        return new Change(before, current, changed);
    }

    /** What the settings would be with this patch applied; nothing is saved. */
    public PlatformSettings preview(Map<String, Object> patch) {
        Map<String, Object> next = new LinkedHashMap<>(overrides);
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            if (!KEYS.contains(e.getKey())) throw new BadRequestException("Unknown setting: " + e.getKey());
            if (e.getValue() == null) next.remove(e.getKey());
            else next.put(e.getKey(), e.getValue());
        }
        return merge(next).validate();
    }

    private synchronized void reload() {
        Map<String, Object> stored = new LinkedHashMap<>();
        jdbc.query("SELECT key, value FROM platform_settings WHERE key LIKE ?", rs -> {
            String key = rs.getString("key").substring(PREFIX.length());
            if (!KEYS.contains(key)) return;
            try {
                stored.put(key, mapper.readValue(rs.getString("value"), Object.class));
            } catch (JsonProcessingException e) {
                log.warn("Ignoring unreadable setting {}", key);
            }
        }, PREFIX + "%");
        PlatformSettings merged;
        try {
            merged = merge(stored).validate();
        } catch (RuntimeException e) {
            // A stored value that no longer validates (e.g. after an upgrade) must not stop the platform.
            log.warn("Stored settings are invalid ({}); using environment defaults", e.getMessage());
            merged = defaults;
            stored.clear();
        }
        overrides = Map.copyOf(stored);
        current = merged;
    }

    private PlatformSettings merge(Map<String, Object> values) {
        Map<String, Object> m = toMap(defaults);
        m.putAll(values);
        try {
            return mapper.convertValue(m, PlatformSettings.class);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid setting value: " + rootMessage(e));
        }
    }

    private Map<String, Object> toMap(PlatformSettings s) {
        return mapper.convertValue(s, new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        int nl = m == null ? -1 : m.indexOf('\n');
        return nl > 0 ? m.substring(0, nl) : String.valueOf(m);
    }

    static final List<String> KEYS = java.util.Arrays.stream(PlatformSettings.class.getRecordComponents())
            .map(java.lang.reflect.RecordComponent::getName).toList();
}
