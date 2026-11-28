-- Cache bypass is per queued build and must survive a platform restart.
ALTER TABLE deployment_queue ADD COLUMN no_cache INTEGER NOT NULL DEFAULT 0;
