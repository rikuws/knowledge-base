-- Raw source representations may remain available to lexical retrieval without
-- entering an embedding model. Missing metadata preserves the historical
-- behavior, so every existing chunk remains semantic-indexable.
ALTER TABLE chunks
    ADD COLUMN semantic_indexable BOOLEAN GENERATED ALWAYS AS (
        (metadata ->> 'semanticIndexable') IS DISTINCT FROM 'false'
    ) STORED;

COMMENT ON COLUMN chunks.semantic_indexable IS
    'Derived from metadata.semanticIndexable. False keeps the chunk lexical-only and excludes it from prose embeddings.';

-- Active generation-scoped prose models require vectors only for chunks that
-- participate in semantic retrieval.
CREATE OR REPLACE FUNCTION require_active_prose_chunk_embedding()
RETURNS trigger AS $$
DECLARE
    active_generation_id TEXT;
BEGIN
    IF NOT NEW.semantic_indexable THEN
        RETURN NULL;
    END IF;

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

-- Deleting an active vector is coverage-breaking only while its chunk remains
-- eligible for semantic retrieval.
CREATE OR REPLACE FUNCTION prevent_active_prose_embedding_removal()
RETURNS trigger AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM embedding_generations AS generation
        WHERE generation.id = OLD.generation_id
          AND generation.status = 'active'
    ) AND EXISTS (
        SELECT 1
        FROM chunks
        WHERE id = OLD.chunk_id
          AND semantic_indexable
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

-- Coverage drives readiness and activation. Lexical-only prose chunks must not
-- prevent a generation from becoming ready.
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
        RETURN (SELECT count(*) FROM chunks WHERE semantic_indexable);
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
        RETURN (
            SELECT count(*)
            FROM chunks
            WHERE semantic_indexable
              AND embedding IS NULL
        );
    ELSIF target.storage_projection = 'code_chunks.embedding' THEN
        RETURN (SELECT count(*) FROM code_chunks WHERE embedding IS NULL);
    ELSIF target.storage_projection = 'prose_chunk_embeddings' THEN
        RETURN (
            SELECT count(*)
            FROM chunks AS chunk
            LEFT JOIN prose_chunk_embeddings AS embedding
              ON embedding.chunk_id = chunk.id
             AND embedding.generation_id = target.id
            WHERE chunk.semantic_indexable
              AND embedding.chunk_id IS NULL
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
