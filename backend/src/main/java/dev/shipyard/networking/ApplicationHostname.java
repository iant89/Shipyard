package dev.shipyard.networking;

/**
 * An application's LAN hostname.
 *
 * @param custom true when the user chose it: it is never regenerated (e.g. when the server is renamed)
 * @param state  PENDING, READY, DEGRADED or DISABLED; detail explains DEGRADED
 */
public record ApplicationHostname(String applicationId, String hostname, boolean custom, boolean enabled, String state, String detail,
                                  String createdAt, String updatedAt) {}
