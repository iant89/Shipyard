package dev.shipyard.networking;

/** State of one networking component (mDNS, DNS, reverse proxy, …). A component in trouble never stops Shipyard. */
public enum ComponentHealth {
    HEALTHY,
    /** Works partly, or works with a fallback (e.g. no host view of the network). */
    DEGRADED,
    /** Configured but not reachable. */
    UNAVAILABLE,
    /** Turned off in the networking settings. */
    DISABLED;

    /** The worse of two states (DISABLED counts as fine). */
    public ComponentHealth worst(ComponentHealth other) {
        return rank(other) > rank(this) ? other : this;
    }

    private static int rank(ComponentHealth h) {
        return switch (h) {
            case DISABLED -> 0;
            case HEALTHY -> 1;
            case DEGRADED -> 2;
            case UNAVAILABLE -> 3;
        };
    }
}
