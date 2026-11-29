package dev.shipyard.events;

/** Names of events streamed to clients (see spec sections 57 and 68). */
public final class EventTypes {
    private EventTypes() {}

    public static final String WEBHOOK_RECEIVED = "WebhookReceived";
    public static final String WEBHOOK_PROCESSED = "WebhookProcessed";
    public static final String DEPLOYMENT_DELETED = "DeploymentDeleted";
    public static final String DEPLOYMENT_REQUESTED = "DeploymentRequested";
    public static final String DEPLOYMENT_STATUS = "DeploymentStatusChanged";
    public static final String BUILD_STARTED = "BuildStarted";
    public static final String BUILD_LOG = "BuildLog";
    public static final String BUILD_COMPLETED = "BuildCompleted";
    public static final String DEPLOYMENT_STARTED = "DeploymentStarted";
    public static final String DEPLOYMENT_LOG = "DeploymentLog";
    public static final String DEPLOYMENT_HEALTHY = "DeploymentHealthy";
    public static final String DEPLOYMENT_FAILED = "DeploymentFailed";
    public static final String DEPLOYMENT_ROLLED_BACK = "DeploymentRolledBack";
    public static final String APPLICATION_STARTED = "ApplicationStarted";
    public static final String APPLICATION_STOPPED = "ApplicationStopped";
    public static final String APPLICATION_CRASHED = "ApplicationCrashed";
    public static final String APPLICATION_UPDATED = "ApplicationUpdated";
    public static final String METRICS_UPDATED = "MetricsUpdated";
    /** A line of the Add Application wizard's detection log (data: logId, line). */
    public static final String DETECTION_LOG = "DetectionLog";
    /** The wizard's detection phase (clone, inspect) and the clone's percentage (data: logId, phase, percent). */
    public static final String DETECTION_PROGRESS = "DetectionProgress";

    // Networking (see dev.shipyard.networking). Dotted names are the SSE event names.
    public static final String SERVER_IDENTITY_CHANGED = "network.server.changed";
    public static final String NETWORK_INTERFACE_CHANGED = "network.interface.changed";
    public static final String IP_ADDRESS_CHANGED = "network.ip.changed";
    public static final String MDNS_STARTED = "network.mdns.started";
    public static final String MDNS_STOPPED = "network.mdns.stopped";
    public static final String MDNS_SERVICE_ADDED = "network.mdns.service.added";
    public static final String MDNS_SERVICE_REMOVED = "network.mdns.service.removed";
    public static final String DNS_PROVIDER_CONNECTED = "network.dns.provider.connected";
    public static final String DNS_PROVIDER_DISCONNECTED = "network.dns.provider.disconnected";
    public static final String DNS_RECORD_CREATED = "network.dns.record.created";
    public static final String DNS_RECORD_UPDATED = "network.dns.record.updated";
    public static final String DNS_RECORD_DELETED = "network.dns.record.deleted";
    public static final String PROXY_ROUTE_CREATED = "network.proxy.route.created";
    public static final String PROXY_ROUTE_UPDATED = "network.proxy.route.updated";
    public static final String PROXY_ROUTE_DELETED = "network.proxy.route.removed";
    public static final String PROXY_CONFIGURATION_RELOADED = "network.proxy.reloaded";
    /** Any change to the networking status snapshot (component health, settings). */
    public static final String NETWORK_STATUS_CHANGED = "network.status.changed";
}
