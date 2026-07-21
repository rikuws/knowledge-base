CREATE TABLE pages (
    id TEXT PRIMARY KEY,
    answer_id TEXT NOT NULL UNIQUE REFERENCES answers(id) ON DELETE CASCADE,
    principal_id TEXT NOT NULL,
    title TEXT NOT NULL CHECK (char_length(title) BETWEEN 1 AND 160),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX pages_principal_created_idx ON pages (principal_id, created_at DESC, id DESC);

COMMENT ON TABLE pages IS
    'Owner-scoped durable views of saved grounded answers. Pages are presentation records, not retrieval evidence.';
