package dev.shipyard.audit;

public final class AuditActions {
    private AuditActions() {}

    public static final String USER_CREATED_APPLICATION = "USER_CREATED_APPLICATION";
    public static final String APPLICATION_UPDATED = "APPLICATION_UPDATED";
    public static final String APPLICATION_DELETED = "APPLICATION_DELETED";
    public static final String DEPLOYMENT_DELETED = "DEPLOYMENT_DELETED";
    public static final String DEPLOYMENT_STARTED = "DEPLOYMENT_STARTED";
    public static final String DEPLOYMENT_COMPLETED = "DEPLOYMENT_COMPLETED";
    public static final String DEPLOYMENT_FAILED = "DEPLOYMENT_FAILED";
    public static final String DEPLOYMENT_ROLLED_BACK = "DEPLOYMENT_ROLLED_BACK";
    public static final String WEBHOOK_CREATED = "WEBHOOK_CREATED";
    public static final String WEBHOOK_UPDATED = "WEBHOOK_UPDATED";
    public static final String WEBHOOK_TRIGGERED = "WEBHOOK_TRIGGERED";
    public static final String ENVIRONMENT_VARIABLE_CHANGED = "ENVIRONMENT_VARIABLE_CHANGED";
    public static final String APPLICATION_FILE_CHANGED = "APPLICATION_FILE_CHANGED";
    public static final String DOMAIN_CHANGED = "DOMAIN_CHANGED";
    public static final String USER_LOGGED_IN = "USER_LOGGED_IN";
    public static final String PASSKEY_REGISTERED = "PASSKEY_REGISTERED";
    public static final String PASSKEY_REMOVED = "PASSKEY_REMOVED";
    public static final String BUILD_CACHE_CLEARED = "BUILD_CACHE_CLEARED";
    public static final String CONTAINER_COMMAND = "CONTAINER_COMMAND";
    public static final String NETWORK_SETTINGS_CHANGED = "NETWORK_SETTINGS_CHANGED";
    public static final String SERVER_IDENTITY_CHANGED = "SERVER_IDENTITY_CHANGED";
    public static final String IP_ADDRESS_CHANGED = "IP_ADDRESS_CHANGED";
    public static final String APPLICATION_HOSTNAME_CHANGED = "APPLICATION_HOSTNAME_CHANGED";
    public static final String APPLICATION_PROXY_ROUTE_CHANGED = "APPLICATION_PROXY_ROUTE_CHANGED";
    public static final String DNS_RECORDS_RECONCILED = "DNS_RECORDS_RECONCILED";
}
