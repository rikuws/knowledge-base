CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE projects (
    id TEXT PRIMARY KEY,
    slug TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE project_acl (
    project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    principal_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'read' CHECK (permission IN ('read', 'manage')),
    effect TEXT NOT NULL DEFAULT 'allow' CHECK (effect IN ('allow', 'deny')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- The same principal may have both an allow and a deny. Keeping the
    -- effect in the key preserves deny-precedence instead of turning that
    -- valid policy into a uniqueness violation during persistence.
    PRIMARY KEY (project_id, principal_id, permission, effect)
);

CREATE INDEX project_acl_principal_idx ON project_acl (principal_id, project_id);

CREATE TABLE sources (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('repository', 'slack', 'confluence')),
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    authority TEXT NOT NULL DEFAULT 'official' CHECK (authority IN ('authoritative', 'official', 'community', 'unverified')),
    status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'syncing', 'ready', 'degraded', 'disabled')),
    config JSONB NOT NULL DEFAULT '{}'::jsonb,
    last_sync_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON COLUMN sources.config IS 'Non-secret connector configuration only. It may contain approved secret-reference names, never credential values.';

CREATE TABLE project_sources (
    project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, source_id)
);

CREATE TABLE source_acl (
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    principal_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'read' CHECK (permission IN ('read', 'manage')),
    effect TEXT NOT NULL DEFAULT 'allow' CHECK (effect IN ('allow', 'deny')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (source_id, principal_id, permission, effect)
);

CREATE INDEX source_acl_principal_idx ON source_acl (principal_id, source_id);

CREATE TABLE sync_runs (
    id TEXT PRIMARY KEY,
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    status TEXT NOT NULL CHECK (status IN ('queued', 'running', 'succeeded', 'failed', 'cancelled')),
    mode TEXT NOT NULL DEFAULT 'incremental' CHECK (mode IN ('incremental', 'full', 'live')),
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    documents_seen INTEGER NOT NULL DEFAULT 0,
    chunks_written INTEGER NOT NULL DEFAULT 0,
    error TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX sync_runs_source_created_idx ON sync_runs (source_id, created_at DESC);

CREATE TABLE connector_checkpoints (
    source_id TEXT PRIMARY KEY REFERENCES sources(id) ON DELETE CASCADE,
    checkpoint JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE documents (
    id TEXT PRIMARY KEY,
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    external_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    title TEXT NOT NULL,
    locator TEXT NOT NULL,
    mime_type TEXT,
    language TEXT,
    authority TEXT NOT NULL DEFAULT 'official' CHECK (authority IN ('authoritative', 'official', 'community', 'unverified')),
    raw_content TEXT NOT NULL DEFAULT '',
    content_hash TEXT NOT NULL,
    source_created_at TIMESTAMPTZ,
    source_updated_at TIMESTAMPTZ,
    captured_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    deleted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (source_id, external_id)
);

CREATE INDEX documents_source_idx ON documents (source_id) WHERE deleted_at IS NULL;
CREATE INDEX documents_kind_idx ON documents (kind) WHERE deleted_at IS NULL;
CREATE INDEX documents_metadata_gin_idx ON documents USING GIN (metadata);

CREATE TABLE document_projects (
    document_id TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
    project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    PRIMARY KEY (document_id, project_id)
);

CREATE INDEX document_projects_project_idx ON document_projects (project_id, document_id);

CREATE TABLE document_acl (
    document_id TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
    principal_id TEXT NOT NULL,
    permission TEXT NOT NULL DEFAULT 'read' CHECK (permission IN ('read', 'manage')),
    effect TEXT NOT NULL DEFAULT 'allow' CHECK (effect IN ('allow', 'deny')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (document_id, principal_id, permission, effect)
);

CREATE INDEX document_acl_principal_idx ON document_acl (principal_id, document_id);

CREATE TABLE chunks (
    id TEXT PRIMARY KEY,
    document_id TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
    ordinal INTEGER NOT NULL,
    heading TEXT,
    heading_path TEXT[] NOT NULL DEFAULT ARRAY[]::text[],
    content TEXT NOT NULL,
    contextual_content TEXT NOT NULL,
    line_start INTEGER,
    line_end INTEGER,
    char_start INTEGER NOT NULL DEFAULT 0,
    char_end INTEGER NOT NULL DEFAULT 0,
    token_count INTEGER NOT NULL DEFAULT 0,
    -- halfvec keeps 3,072-dimensional embeddings indexable by pgvector HNSW
    -- (the vector type's HNSW limit is 2,000 dimensions).
    embedding halfvec(3072),
    source_updated_at TIMESTAMPTZ,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    search_vector TSVECTOR GENERATED ALWAYS AS (
        setweight(to_tsvector('english', coalesce(heading, '')), 'A') ||
        setweight(to_tsvector('english', contextual_content), 'B') ||
        setweight(to_tsvector('english', content), 'C')
    ) STORED,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (document_id, ordinal)
);

CREATE INDEX chunks_document_ordinal_idx ON chunks (document_id, ordinal);
CREATE INDEX chunks_search_gin_idx ON chunks USING GIN (search_vector);
CREATE INDEX chunks_embedding_hnsw_idx ON chunks USING hnsw (embedding halfvec_cosine_ops) WHERE embedding IS NOT NULL;

-- CocoIndex owns incremental computation and per-source staging tables. The
-- Kotlin ingestion transaction validates and promotes a staged receipt here.
CREATE TABLE code_chunks (
    id TEXT PRIMARY KEY,
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    document_id TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
    filename TEXT NOT NULL,
    language TEXT,
    content TEXT NOT NULL,
    start_line INTEGER NOT NULL CHECK (start_line > 0),
    end_line INTEGER NOT NULL CHECK (end_line >= start_line),
    content_hash TEXT NOT NULL,
    embedding vector(384),
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    search_vector TSVECTOR GENERATED ALWAYS AS (
        setweight(to_tsvector('simple', filename), 'A') ||
        setweight(to_tsvector('simple', content), 'B')
    ) STORED,
    indexed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX code_chunks_source_idx ON code_chunks (source_id);
CREATE INDEX code_chunks_document_lines_idx ON code_chunks (document_id, start_line);
CREATE INDEX code_chunks_search_gin_idx ON code_chunks USING GIN (search_vector);
CREATE INDEX code_chunks_embedding_hnsw_idx ON code_chunks USING hnsw (embedding vector_cosine_ops) WHERE embedding IS NOT NULL;

CREATE TABLE answers (
    id TEXT PRIMARY KEY,
    principal_id TEXT NOT NULL,
    question TEXT NOT NULL,
    answer_markdown TEXT NOT NULL,
    insufficient_evidence BOOLEAN NOT NULL DEFAULT false,
    scope_type TEXT NOT NULL,
    scope_id TEXT,
    scope_label TEXT NOT NULL DEFAULT 'All knowledge',
    follow_ups TEXT[] NOT NULL DEFAULT ARRAY[]::text[],
    retrieval_trace JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE answer_citations (
    answer_id TEXT NOT NULL REFERENCES answers(id) ON DELETE CASCADE,
    ordinal INTEGER NOT NULL,
    chunk_id TEXT,
    code_chunk_id TEXT,
    document_id TEXT NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
    source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
    title TEXT NOT NULL,
    excerpt TEXT NOT NULL,
    locator TEXT NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    PRIMARY KEY (answer_id, ordinal),
    CHECK ((chunk_id IS NULL) <> (code_chunk_id IS NULL))
);

CREATE TABLE answer_feedback (
    answer_id TEXT NOT NULL REFERENCES answers(id) ON DELETE CASCADE,
    principal_id TEXT NOT NULL,
    rating TEXT NOT NULL CHECK (rating IN ('helpful', 'not_helpful')),
    note TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (answer_id, principal_id)
);

CREATE TABLE audit_events (
    id BIGSERIAL PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    principal_id TEXT NOT NULL,
    action TEXT NOT NULL,
    resource_type TEXT NOT NULL,
    resource_id TEXT,
    outcome TEXT NOT NULL,
    request_id TEXT,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX audit_events_principal_time_idx ON audit_events (principal_id, occurred_at DESC);
CREATE INDEX audit_events_resource_time_idx ON audit_events (resource_type, resource_id, occurred_at DESC);

CREATE OR REPLACE FUNCTION set_updated_at() RETURNS trigger AS $$
BEGIN
    NEW.updated_at = now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER projects_updated_at BEFORE UPDATE ON projects
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();
CREATE TRIGGER sources_updated_at BEFORE UPDATE ON sources
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();
CREATE TRIGGER documents_updated_at BEFORE UPDATE ON documents
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();
CREATE TRIGGER chunks_updated_at BEFORE UPDATE ON chunks
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();
