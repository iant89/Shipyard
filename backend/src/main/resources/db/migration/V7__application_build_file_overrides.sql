-- Small, explicitly scoped local overrides for application build and boot files.
-- Contents are applied to the checked-out repository only in Shipyard's build context;
-- they are never pushed to the application's Git remote.
CREATE TABLE application_file_overrides (
    application_id TEXT NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
    path           TEXT NOT NULL,
    content        TEXT NOT NULL,
    updated_at     TEXT NOT NULL,
    PRIMARY KEY (application_id, path)
);
