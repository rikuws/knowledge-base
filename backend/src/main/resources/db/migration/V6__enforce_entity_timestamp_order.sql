UPDATE projects
SET updated_at = created_at
WHERE updated_at < created_at;

ALTER TABLE projects
    ADD CONSTRAINT projects_updated_at_not_before_created_at
    CHECK (updated_at >= created_at);

UPDATE sources
SET updated_at = created_at
WHERE updated_at < created_at;

ALTER TABLE sources
    ADD CONSTRAINT sources_updated_at_not_before_created_at
    CHECK (updated_at >= created_at);
