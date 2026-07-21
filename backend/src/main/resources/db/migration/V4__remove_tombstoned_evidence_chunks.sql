-- Deleted source documents remain as tombstones for deterministic connector
-- reconciliation, but their evidence vectors must not occupy the live indexes.
DELETE FROM chunks AS chunk
USING documents AS document
WHERE chunk.document_id = document.id
  AND document.deleted_at IS NOT NULL;

DELETE FROM code_chunks AS chunk
USING documents AS document
WHERE chunk.document_id = document.id
  AND document.deleted_at IS NOT NULL;
