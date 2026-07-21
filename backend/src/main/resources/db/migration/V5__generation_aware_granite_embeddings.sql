-- Granite is introduced beside the existing embeddings so a failed rollout can
-- return to the previous application without rewriting or dropping its vectors.
-- A generation is an immutable vector-space identity: model revision, corpus,
-- output width, and distance metric must all agree before vectors can be stored.
CREATE TABLE embedding_generations (
    id TEXT PRIMARY KEY CHECK (char_length(id) BETWEEN 1 AND 512),
    corpus TEXT NOT NULL CHECK (corpus IN ('prose', 'code')),
    provider TEXT NOT NULL CHECK (char_length(provider) BETWEEN 1 AND 128),
    model TEXT NOT NULL CHECK (char_length(model) BETWEEN 1 AND 256),
    revision TEXT NOT NULL CHECK (char_length(revision) BETWEEN 1 AND 128),
    revision_pinned BOOLEAN NOT NULL DEFAULT true,
    dimensions INTEGER NOT NULL CHECK (dimensions BETWEEN 1 AND 4096),
    distance_metric TEXT NOT NULL DEFAULT 'cosine' CHECK (distance_metric = 'cosine'),
    input_contract TEXT NOT NULL CHECK (char_length(input_contract) BETWEEN 1 AND 128),
    storage_projection TEXT NOT NULL CHECK (
        storage_projection IN (
            'chunks.embedding',
            'code_chunks.embedding',
            'prose_chunk_embeddings',
            'code_chunk_embeddings'
        )
    ),
    status TEXT NOT NULL DEFAULT 'building'
        CHECK (status IN ('building', 'active', 'retired', 'failed')),
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    activated_at TIMESTAMPTZ,
    retired_at TIMESTAMPTZ,
    UNIQUE (id, corpus, dimensions),
    UNIQUE (model, revision, corpus, dimensions, input_contract),
    CHECK (position(revision IN id) > 0),
    CHECK (NOT revision_pinned OR revision ~ '^[0-9a-f]{40}$'),
    CHECK (retired_at IS NULL OR activated_at IS NOT NULL),
    CHECK (activated_at IS NULL OR activated_at >= created_at),
    CHECK (retired_at IS NULL OR retired_at >= activated_at)
);

COMMENT ON TABLE embedding_generations IS
    'Immutable model-space definitions. Vectors from different generations are never ranked together.';
COMMENT ON COLUMN embedding_generations.status IS
    'Building generations accept resumable writes. Only an active generation is eligible for semantic retrieval.';

CREATE UNIQUE INDEX embedding_generations_one_active_corpus_idx
    ON embedding_generations (corpus)
    WHERE status = 'active';

CREATE OR REPLACE FUNCTION prevent_embedding_generation_identity_change()
RETURNS trigger AS $$
BEGIN
    IF ROW(
        OLD.id,
        OLD.corpus,
        OLD.provider,
        OLD.model,
        OLD.revision,
        OLD.revision_pinned,
        OLD.dimensions,
        OLD.distance_metric,
        OLD.input_contract,
        OLD.storage_projection
    ) IS DISTINCT FROM ROW(
        NEW.id,
        NEW.corpus,
        NEW.provider,
        NEW.model,
        NEW.revision,
        NEW.revision_pinned,
        NEW.dimensions,
        NEW.distance_metric,
        NEW.input_contract,
        NEW.storage_projection
    ) THEN
        RAISE EXCEPTION 'embedding generation identity is immutable';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER embedding_generations_immutable_identity
    BEFORE UPDATE ON embedding_generations
    FOR EACH ROW EXECUTE FUNCTION prevent_embedding_generation_identity_change();

INSERT INTO embedding_generations (
    id,
    corpus,
    provider,
    model,
    revision,
    revision_pinned,
    dimensions,
    distance_metric,
    input_contract,
    storage_projection,
    status
) VALUES
    (
        'legacy-prose-untracked@legacy-unpinned:prose:3072',
        'prose',
        'legacy-untracked',
        'legacy-prose-untracked',
        'legacy-unpinned',
        false,
        3072,
        'cosine',
        'legacy-untracked-document-v1',
        'chunks.embedding',
        'active'
    ),
    (
        'sentence-transformers/all-MiniLM-L6-v2@legacy-unpinned:code:384',
        'code',
        'legacy-hugging-face',
        'sentence-transformers/all-MiniLM-L6-v2',
        'legacy-unpinned',
        false,
        384,
        'cosine',
        'sentence-transformers-document-v1',
        'code_chunks.embedding',
        'active'
    ),
    (
        'ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768',
        'prose',
        'hugging-face',
        'ibm-granite/granite-embedding-311m-multilingual-r2',
        '44399559930365213510b1ee2eb15ded83374f0e',
        true,
        768,
        'cosine',
        'granite-retrieval-document-v1',
        'prose_chunk_embeddings',
        'building'
    ),
    (
        'ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384',
        'code',
        'hugging-face',
        'ibm-granite/granite-embedding-311m-multilingual-r2',
        '44399559930365213510b1ee2eb15ded83374f0e',
        true,
        384,
        'cosine',
        'granite-retrieval-document-v1',
        'code_chunk_embeddings',
        'building'
    );

UPDATE embedding_generations
SET activated_at = created_at
WHERE status = 'active';

-- The generation key is also the partition key. Each vector space therefore
-- gets its own physical HNSW graph; a global graph must never contain vectors
-- produced by different model revisions, even when a SQL filter is present.
CREATE TABLE prose_chunk_embeddings (
    generation_id TEXT NOT NULL,
    chunk_id TEXT NOT NULL REFERENCES chunks(id) ON DELETE CASCADE,
    corpus TEXT NOT NULL DEFAULT 'prose' CHECK (corpus = 'prose'),
    dimensions INTEGER NOT NULL DEFAULT 768 CHECK (dimensions = 768),
    input_hash TEXT NOT NULL CHECK (input_hash ~ '^[0-9a-f]{64}$'),
    embedding vector(768) NOT NULL,
    embedded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (generation_id, chunk_id),
    FOREIGN KEY (generation_id, corpus, dimensions)
        REFERENCES embedding_generations(id, corpus, dimensions)
) PARTITION BY LIST (generation_id);

CREATE TABLE prose_chunk_embeddings_granite_r2_v1
    PARTITION OF prose_chunk_embeddings
    FOR VALUES IN (
        'ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768'
    );

CREATE INDEX prose_chunk_embeddings_chunk_idx
    ON prose_chunk_embeddings (chunk_id, generation_id);
CREATE INDEX prose_chunk_embeddings_granite_r2_v1_hnsw_idx
    ON prose_chunk_embeddings_granite_r2_v1
    USING hnsw (embedding vector_cosine_ops);

CREATE TABLE code_chunk_embeddings (
    generation_id TEXT NOT NULL,
    code_chunk_id TEXT NOT NULL REFERENCES code_chunks(id) ON DELETE CASCADE,
    corpus TEXT NOT NULL DEFAULT 'code' CHECK (corpus = 'code'),
    dimensions INTEGER NOT NULL DEFAULT 384 CHECK (dimensions = 384),
    input_hash TEXT NOT NULL CHECK (input_hash ~ '^[0-9a-f]{64}$'),
    embedding vector(384) NOT NULL,
    embedded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (generation_id, code_chunk_id),
    FOREIGN KEY (generation_id, corpus, dimensions)
        REFERENCES embedding_generations(id, corpus, dimensions)
) PARTITION BY LIST (generation_id);

CREATE TABLE code_chunk_embeddings_granite_r2_v1
    PARTITION OF code_chunk_embeddings
    FOR VALUES IN (
        'ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384'
    );

CREATE INDEX code_chunk_embeddings_chunk_idx
    ON code_chunk_embeddings (code_chunk_id, generation_id);
CREATE INDEX code_chunk_embeddings_granite_r2_v1_hnsw_idx
    ON code_chunk_embeddings_granite_r2_v1
    USING hnsw (embedding vector_cosine_ops);

COMMENT ON TABLE prose_chunk_embeddings IS
    'Generation-scoped prose vectors. input_hash is SHA-256 of the exact effective document-embedding input.';
COMMENT ON TABLE code_chunk_embeddings IS
    'Generation-scoped code vectors. input_hash is SHA-256 of the exact effective document-embedding input.';

-- Updating the text that was embedded invalidates every generation for that
-- chunk. Normal ingestion replaces rows, but these triggers also make direct
-- maintenance updates fail closed instead of leaving stale vectors searchable.
CREATE OR REPLACE FUNCTION invalidate_prose_chunk_embeddings()
RETURNS trigger AS $$
BEGIN
    IF OLD.contextual_content IS DISTINCT FROM NEW.contextual_content THEN
        DELETE FROM prose_chunk_embeddings WHERE chunk_id = OLD.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER chunks_invalidate_generation_embeddings
    BEFORE UPDATE OF contextual_content ON chunks
    FOR EACH ROW EXECUTE FUNCTION invalidate_prose_chunk_embeddings();

CREATE OR REPLACE FUNCTION invalidate_code_chunk_embeddings()
RETURNS trigger AS $$
BEGIN
    IF ROW(OLD.filename, OLD.language, OLD.content)
        IS DISTINCT FROM ROW(NEW.filename, NEW.language, NEW.content) THEN
        DELETE FROM code_chunk_embeddings WHERE code_chunk_id = OLD.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER code_chunks_invalidate_generation_embeddings
    BEFORE UPDATE OF filename, language, content ON code_chunks
    FOR EACH ROW EXECUTE FUNCTION invalidate_code_chunk_embeddings();

-- Once a shadow generation is active, every chunk mutation must dual-write its
-- vector in the same transaction. Deferred constraint triggers permit the base
-- row to be inserted first while preventing direct/maintenance writes from
-- silently committing a partially searchable corpus.
CREATE OR REPLACE FUNCTION require_active_prose_chunk_embedding()
RETURNS trigger AS $$
DECLARE
    active_generation_id TEXT;
BEGIN
    SELECT id INTO active_generation_id
    FROM embedding_generations
    WHERE corpus = 'prose'
      AND status = 'active'
      AND storage_projection = 'prose_chunk_embeddings';

    IF active_generation_id IS NOT NULL AND NOT EXISTS (
        SELECT 1
        FROM prose_chunk_embeddings AS embedding
        WHERE embedding.generation_id = active_generation_id
          AND embedding.chunk_id = NEW.id
    ) THEN
        RAISE EXCEPTION 'active prose embedding generation coverage would be incomplete';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER chunks_require_active_generation_embedding
    AFTER INSERT OR UPDATE ON chunks
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_active_prose_chunk_embedding();

CREATE OR REPLACE FUNCTION require_active_code_chunk_embedding()
RETURNS trigger AS $$
DECLARE
    active_generation_id TEXT;
BEGIN
    SELECT id INTO active_generation_id
    FROM embedding_generations
    WHERE corpus = 'code'
      AND status = 'active'
      AND storage_projection = 'code_chunk_embeddings';

    IF active_generation_id IS NOT NULL AND NOT EXISTS (
        SELECT 1
        FROM code_chunk_embeddings AS embedding
        WHERE embedding.generation_id = active_generation_id
          AND embedding.code_chunk_id = NEW.id
    ) THEN
        RAISE EXCEPTION 'active code embedding generation coverage would be incomplete';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER code_chunks_require_active_generation_embedding
    AFTER INSERT OR UPDATE ON code_chunks
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION require_active_code_chunk_embedding();

CREATE OR REPLACE FUNCTION prevent_active_prose_embedding_removal()
RETURNS trigger AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM embedding_generations AS generation
        WHERE generation.id = OLD.generation_id
          AND generation.status = 'active'
    ) AND EXISTS (
        SELECT 1 FROM chunks WHERE id = OLD.chunk_id
    ) AND NOT EXISTS (
        SELECT 1
        FROM prose_chunk_embeddings AS embedding
        WHERE embedding.generation_id = OLD.generation_id
          AND embedding.chunk_id = OLD.chunk_id
    ) THEN
        RAISE EXCEPTION 'active prose embedding generation coverage would be incomplete';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER prose_embeddings_preserve_active_coverage
    AFTER DELETE ON prose_chunk_embeddings_granite_r2_v1
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION prevent_active_prose_embedding_removal();

CREATE OR REPLACE FUNCTION prevent_active_code_embedding_removal()
RETURNS trigger AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM embedding_generations AS generation
        WHERE generation.id = OLD.generation_id
          AND generation.status = 'active'
    ) AND EXISTS (
        SELECT 1 FROM code_chunks WHERE id = OLD.code_chunk_id
    ) AND NOT EXISTS (
        SELECT 1
        FROM code_chunk_embeddings AS embedding
        WHERE embedding.generation_id = OLD.generation_id
          AND embedding.code_chunk_id = OLD.code_chunk_id
    ) THEN
        RAISE EXCEPTION 'active code embedding generation coverage would be incomplete';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER code_embeddings_preserve_active_coverage
    AFTER DELETE ON code_chunk_embeddings_granite_r2_v1
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION prevent_active_code_embedding_removal();

-- Coverage is intentionally computed over stable, reader-facing chunk tables.
-- Backfills may UPSERT by (generation_id, chunk_id) and resume safely; activation
-- is the only operation that exposes the new space to semantic retrieval.
CREATE OR REPLACE FUNCTION embedding_generation_eligible_chunks(target_generation_id TEXT)
RETURNS BIGINT AS $$
DECLARE
    target_corpus TEXT;
BEGIN
    SELECT corpus INTO target_corpus
    FROM embedding_generations
    WHERE id = target_generation_id;

    IF NOT FOUND THEN
        RETURN NULL;
    ELSIF target_corpus = 'prose' THEN
        RETURN (SELECT count(*) FROM chunks);
    ELSIF target_corpus = 'code' THEN
        RETURN (SELECT count(*) FROM code_chunks);
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql STABLE;

CREATE OR REPLACE FUNCTION embedding_generation_missing_chunks(target_generation_id TEXT)
RETURNS BIGINT AS $$
DECLARE
    target embedding_generations%ROWTYPE;
BEGIN
    SELECT * INTO target
    FROM embedding_generations
    WHERE id = target_generation_id;

    IF NOT FOUND THEN
        RETURN NULL;
    ELSIF target.storage_projection = 'chunks.embedding' THEN
        RETURN (SELECT count(*) FROM chunks WHERE embedding IS NULL);
    ELSIF target.storage_projection = 'code_chunks.embedding' THEN
        RETURN (SELECT count(*) FROM code_chunks WHERE embedding IS NULL);
    ELSIF target.storage_projection = 'prose_chunk_embeddings' THEN
        RETURN (
            SELECT count(*)
            FROM chunks AS chunk
            LEFT JOIN prose_chunk_embeddings AS embedding
              ON embedding.chunk_id = chunk.id
             AND embedding.generation_id = target.id
            WHERE embedding.chunk_id IS NULL
        );
    ELSIF target.storage_projection = 'code_chunk_embeddings' THEN
        RETURN (
            SELECT count(*)
            FROM code_chunks AS chunk
            LEFT JOIN code_chunk_embeddings AS embedding
              ON embedding.code_chunk_id = chunk.id
             AND embedding.generation_id = target.id
            WHERE embedding.code_chunk_id IS NULL
        );
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql STABLE;

CREATE OR REPLACE FUNCTION embedding_generation_ready(target_generation_id TEXT)
RETURNS BOOLEAN AS $$
    SELECT COALESCE(embedding_generation_missing_chunks(target_generation_id) = 0, false);
$$ LANGUAGE sql STABLE;

CREATE OR REPLACE FUNCTION require_complete_embedding_generation_activation()
RETURNS trigger AS $$
BEGIN
    IF NEW.status = 'active'
        AND OLD.status IS DISTINCT FROM 'active'
        AND NOT embedding_generation_ready(NEW.id) THEN
        RAISE EXCEPTION 'incomplete embedding generation cannot be activated';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER embedding_generations_require_complete_activation
    BEFORE UPDATE OF status ON embedding_generations
    FOR EACH ROW EXECUTE FUNCTION require_complete_embedding_generation_activation();

CREATE VIEW embedding_generation_coverage AS
SELECT
    generation.id AS generation_id,
    generation.corpus,
    generation.status,
    embedding_generation_eligible_chunks(generation.id) AS eligible_chunks,
    embedding_generation_eligible_chunks(generation.id)
        - embedding_generation_missing_chunks(generation.id) AS embedded_chunks,
    embedding_generation_missing_chunks(generation.id) AS missing_chunks,
    embedding_generation_ready(generation.id) AS ready
FROM embedding_generations AS generation;

CREATE OR REPLACE FUNCTION try_activate_embedding_generation(target_generation_id TEXT)
RETURNS BOOLEAN AS $$
DECLARE
    target embedding_generations%ROWTYPE;
    missing_chunks BIGINT;
    activation_time TIMESTAMPTZ := clock_timestamp();
BEGIN
    -- Serialize corpus activation and prevent generation identity/status races.
    LOCK TABLE embedding_generations IN SHARE ROW EXCLUSIVE MODE;

    SELECT *
    INTO target
    FROM embedding_generations
    WHERE id = target_generation_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'unknown embedding generation';
    END IF;
    IF target.status = 'failed' THEN
        RETURN false;
    END IF;

    -- These locks give the coverage check and status swap one stable view.
    -- SHARE conflicts with the ROW EXCLUSIVE locks taken by ingestion writes.
    IF target.corpus = 'prose' THEN
        LOCK TABLE chunks IN SHARE MODE;
        IF target.storage_projection = 'prose_chunk_embeddings' THEN
            LOCK TABLE prose_chunk_embeddings IN SHARE MODE;
        END IF;
    ELSIF target.corpus = 'code' THEN
        LOCK TABLE code_chunks IN SHARE MODE;
        IF target.storage_projection = 'code_chunk_embeddings' THEN
            LOCK TABLE code_chunk_embeddings IN SHARE MODE;
        END IF;
    ELSE
        RAISE EXCEPTION 'unsupported embedding corpus';
    END IF;

    missing_chunks := embedding_generation_missing_chunks(target.id);
    IF missing_chunks IS NULL OR missing_chunks <> 0 THEN
        RETURN false;
    END IF;

    UPDATE embedding_generations
    SET status = 'retired',
        retired_at = activation_time
    WHERE corpus = target.corpus
      AND status = 'active'
      AND id <> target.id;

    UPDATE embedding_generations
    SET status = 'active',
        activated_at = COALESCE(activated_at, activation_time),
        retired_at = NULL
    WHERE id = target.id;
    RETURN true;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION activate_embedding_generation(target_generation_id TEXT)
RETURNS void AS $$
BEGIN
    IF NOT try_activate_embedding_generation(target_generation_id) THEN
        RAISE EXCEPTION 'embedding generation is not ready';
    END IF;
END;
$$ LANGUAGE plpgsql;

COMMENT ON FUNCTION embedding_generation_ready(TEXT) IS
    'Non-locking readiness hint. Activation repeats the coverage check while holding write-conflicting locks.';
COMMENT ON FUNCTION try_activate_embedding_generation(TEXT) IS
    'Returns false for incomplete/failed generations; otherwise atomically swaps the active corpus generation.';
COMMENT ON FUNCTION activate_embedding_generation(TEXT) IS
    'Strict wrapper that raises unless the generation can be atomically activated.';
