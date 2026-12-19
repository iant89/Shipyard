-- Dockerfile to build with, relative to the repository root (NULL = <root directory>/Dockerfile).
-- It may live outside the root directory, which stays the build context.
ALTER TABLE application_services ADD COLUMN dockerfile_path TEXT;
