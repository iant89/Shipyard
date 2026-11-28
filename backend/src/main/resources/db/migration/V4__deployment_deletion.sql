-- Keep deployment numbers (also used in artifact paths and image tags) unique
-- over an application's lifetime, even when its newest deployment is deleted.
ALTER TABLE applications ADD COLUMN last_deployment_number INTEGER NOT NULL DEFAULT 0;
UPDATE applications SET last_deployment_number = COALESCE(
    (SELECT MAX(number) FROM deployments WHERE application_id = applications.id), 0);

-- The branch poller must not rebuild a commit just because its history was deleted.
CREATE TABLE deleted_deployment_commits (
    application_id TEXT NOT NULL REFERENCES applications(id) ON DELETE CASCADE,
    commit_sha TEXT NOT NULL,
    PRIMARY KEY (application_id, commit_sha)
);
