package dev.shipyard.auth;

public record User(String id, String username, String passwordHash, String role, String createdAt, String lastLoginAt) {
    public static final String ADMINISTRATOR = "ADMINISTRATOR";
    /** Manages applications and deployments; cannot change platform settings, users or Shipyard itself. */
    public static final String DEVELOPER = "DEVELOPER";

    public static boolean isRole(String role) {
        return ADMINISTRATOR.equals(role) || DEVELOPER.equals(role);
    }
}
