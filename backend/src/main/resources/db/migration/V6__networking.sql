-- Networking: persistent server identity, application LAN hostnames, Shipyard-owned
-- DNS records and reverse-proxy routes. Shipyard owns this desired state; DNS providers
-- and Caddy hold the actual state the NetworkingReconciler corrects.

-- Exactly one row: this server. Its id never changes, whatever its address or hostname.
CREATE TABLE server_identity (
    id              TEXT PRIMARY KEY,
    hostname        TEXT,                -- configured hostname; NULL = the operating system's
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);

-- One LAN hostname per application, e.g. grafana.saturn.home.arpa.
CREATE TABLE application_hostnames (
    application_id  TEXT PRIMARY KEY REFERENCES applications(id) ON DELETE CASCADE,
    hostname        TEXT NOT NULL UNIQUE,
    custom          INTEGER NOT NULL DEFAULT 0,   -- 1 = set by the user, never regenerated
    enabled         INTEGER NOT NULL DEFAULT 1,
    state           TEXT NOT NULL DEFAULT 'PENDING', -- PENDING | READY | DEGRADED | DISABLED
    detail          TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);

-- DNS records Shipyard manages (managed_by_shipyard = 1) or has seen and must never touch (0).
CREATE TABLE dns_records (
    id                  TEXT PRIMARY KEY,
    hostname            TEXT NOT NULL,
    record_type         TEXT NOT NULL DEFAULT 'A',
    value               TEXT NOT NULL,
    ttl                 INTEGER NOT NULL DEFAULT 300,
    application_id      TEXT REFERENCES applications(id) ON DELETE SET NULL,
    server_id           TEXT,
    managed_by_shipyard INTEGER NOT NULL DEFAULT 1,
    provider            TEXT,
    status              TEXT NOT NULL DEFAULT 'PENDING', -- PENDING | ACTIVE | CONFLICT | ERROR | MANUAL
    detail              TEXT,
    created_at          TEXT NOT NULL,
    updated_at          TEXT NOT NULL,
    UNIQUE (hostname, record_type)
);

-- Reverse-proxy routes for application LAN hostnames.
CREATE TABLE proxy_routes (
    id              TEXT PRIMARY KEY,
    hostname        TEXT NOT NULL UNIQUE,
    upstream_host   TEXT,                -- container name (never its IP); NULL for static sites
    upstream_port   INTEGER,
    protocol        TEXT NOT NULL DEFAULT 'http',  -- http | static
    application_id  TEXT NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
    server_id       TEXT,
    enabled         INTEGER NOT NULL DEFAULT 1,
    tls_enabled     INTEGER NOT NULL DEFAULT 0,
    status          TEXT NOT NULL DEFAULT 'PENDING', -- PENDING | ACTIVE | ERROR | DISABLED
    detail          TEXT,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);
CREATE INDEX idx_proxy_routes_app ON proxy_routes(application_id);
