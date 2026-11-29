-- User management: last sign-in time, shown in Settings > Users.
-- Roles are ADMINISTRATOR (everything) and DEVELOPER (applications and deployments, not platform settings or users).
ALTER TABLE users ADD COLUMN last_login_at TEXT;
