package dev.shipyard.networking;

/** A component's health with a human-readable explanation, as the UI shows it. */
public record ComponentStatus(ComponentHealth health, String message, String checkedAt) {
    public static ComponentStatus of(ComponentHealth health, String message) {
        return new ComponentStatus(health, message, dev.shipyard.common.Time.now());
    }
}
