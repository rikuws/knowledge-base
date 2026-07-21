# CocoIndex code worker

This is the only Python component in the product. Kotlin remains the application
backend and control plane; this sidecar exists because CocoIndex is the code-indexing
engine.

It follows the official CocoIndex code pipeline: enumerate an approved repository root
without following symlinks, detect the language, split on Tree-sitter syntax boundaries,
embed each chunk, and let CocoIndex incrementally reconcile source-specific Postgres
staging targets. One target stores chunks and another safely captured full-file content.
The worker validates and fingerprints that revision but never writes reader tables.
Kotlin verifies the receipt and atomically promotes it into `documents` and `code_chunks`
with the source, prose-document, and tombstone updates.

The worker has two deliberately narrow entry points:

- `knowledge-code-indexer sync` reads one non-secret JSON request from stdin and exits.
- `knowledge-code-indexer serve` exposes internal `/health`, `/v1/embeddings`, and
  `/v1/search` routes. There is no HTTP indexing route.
- Incremental CocoIndex state uses `COCOINDEX_DB`, falling back to `$XDG_STATE_HOME/knowledge-base/cocoindex.db` or `~/.local/state/knowledge-base/cocoindex.db`.

The Kotlin launcher clears the child environment, then supplies `POSTGRES_URL` and a
small explicit runtime/cache allowlist. Connector, semantic-sidecar, and answer-model
credentials are not inherited. Values are never accepted in an index request or placed
on a process command line. Staging tables are not retrieval authority: only Kotlin may
validate and promote a receipt into stable reader tables, inside the ingestion
transaction.

The Kotlin service must resolve repository paths before invoking `sync`. Before calling
`/v1/search`, Kotlin narrows the request to readable source IDs and sends the encoded
request-principal subjects; the sidecar enforces source, document, and requested-project
allow/deny rows in PostgreSQL before vector ranking. Kotlin then rehydrates and checks
every hit again. The service binds to loopback by default. Loopback development may omit
authentication. Non-loopback serving and non-loopback Kotlin clients require the same
`KNOWLEDGE_COCOINDEX_TOKEN`; Kotlin also requires a non-loopback URL to use HTTPS.
Production deployments must still isolate the sidecar from untrusted networks and keep
PostgreSQL inaccessible to callers.

Code discovery accepts at most 100,000 matching files and 1 GiB of matching source content
by default. Each matching file may be at most 2 MiB. Kotlin sends those explicit limits as
`maximumFileCount`, `maximumTotalBytes`, and `maximumFileBytes`; both sides enforce hard
ceilings of 1,000,000 files, 16 GiB total, and 16 MiB per file. Descriptor metadata is checked
before file content is opened or read. Matching regular files above the per-file limit are
skipped, and the receipt reports only their aggregate count in one fixed warning—never their
names, paths, or sizes. Skipped matches still count toward the repository-wide file-count and
aggregate-byte bounds; breaching either fails the sync so Kotlin cannot publish a silently
truncated bounded corpus. Allow and deny glob lists are each limited to 128 relative patterns
of at most 512 characters.

Directory traversal is depth-first and opens children lazily, so descriptor use grows with
only the active path rather than the width of the tree. `maximumDirectoryCount` defaults to
100,000 with a 1,000,000 hard ceiling; `maximumTraversalDepth` defaults to 128 with a 512
hard ceiling. `maximumVisitedEntryCount` also counts nonmatching files, excluded directory
entries, and symbolic links; it defaults to 250,000 with a 2,000,000 hard ceiling. Crossing
any traversal bound fails with a path-free error and closes every active descriptor. The
completed file list is sorted before CocoIndex consumes it, independent of filesystem
iteration order.

Both prose and code use the pinned
`ibm-granite/granite-embedding-311m-multilingual-r2` model revision
`44399559930365213510b1ee2eb15ded83374f0e`. Prose keeps the native 768 dimensions.
Code uses the model's Matryoshka 384-dimensional prefix and L2-normalizes after
truncation. The spaces remain separate and have immutable generation IDs:

- `ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768`
- `ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384`

The model and full commit SHA are passed separately to SentenceTransformers; the worker
never resolves a mutable `main` revision. Configure the runtime with:

| Setting | Default | Purpose |
| --- | --- | --- |
| `GRANITE_EMBED_MODEL` | `ibm-granite/granite-embedding-311m-multilingual-r2` | Exact Hugging Face model ID. |
| `GRANITE_EMBED_REVISION` | `44399559930365213510b1ee2eb15ded83374f0e` | Required full commit pin. |
| `GRANITE_EMBED_DEVICE` | auto-detected | Host device such as `mps`, `cpu`, or `cuda:0`. |
| `GRANITE_EMBED_BATCH_SIZE` | `8` | Internal HTTP inference batch size, bounded to 1–64. |

`GRANITE_EMBED_BATCH_SIZE` applies to the resident HTTP runtime. CocoIndex owns
one-shot batching (up to 64, with smaller-batch retry on accelerator OOM), so one-shot
indexing does not use that setting.

`GET /health` becomes available only after the pinned model has downloaded, loaded, and
reported the expected native width. It reports the resolved device, revision, native and
supported dimensions, both generation IDs, and the document/query input contracts.

Kotlin obtains prose and query vectors from `POST /v1/embeddings` on the same private
sidecar. The OpenAI-shaped request is:

```json
{
  "model": "ibm-granite/granite-embedding-311m-multilingual-r2",
  "input": ["one or more texts"],
  "dimensions": 768,
  "input_type": "document",
  "encoding_format": "float"
}
```

`input` may be one string or 1–64 strings. Each text is limited to 131,072 characters,
the batch to 262,144 characters, and the HTTP request to 2 MiB. Body-bearing requests
without a valid `Content-Length` are rejected before parsing. Only dimensions 768 and 384
and roles `document` and `query` are accepted. An `encoding_format` value, when present,
must be `float`. A successful response contains ordered embedding entries plus `model`, `revision`,
`generation`, `dimensions`, `input_type`, `inputContract`,
`generationInputContract`, and token usage. Stored vectors use
`granite-retrieval-document-v1`; query calls report
`granite-retrieval-query-v1` while retaining the generation's document contract.

The service and CLI never log request or source content. Validation responses are
content-free. When `KNOWLEDGE_COCOINDEX_TOKEN` is configured, it is required for both
POST routes even on loopback; non-loopback serving still refuses to start without it.

The one-shot CLI runs in a separate bounded process by design. It loads one Granite model
for that process and reuses it across all code chunks, but it cannot share the resident
sidecar's in-memory model. Its receipt and every staging vector include the exact model,
revision, generation, document role, input contract, and width. Kotlin validates those
fields before promotion. A complete code reconcile populates the generation-partitioned
384-dimensional projection; activation remains an atomic backend/database operation and
must occur only after full live-chunk coverage. Until the Granite code generation is
active, this sidecar returns no code-semantic results for that generation and lexical code
retrieval remains available.

Operationally, the CLI requires the canonical repository path and direct PostgreSQL
access. A failed run can leave its deterministic staging tables for the next reconcile,
but it cannot partially replace `documents` or `code_chunks`. The HTTP service performs
local embedding and semantic search but never indexing; stopping it degrades neural prose
ingestion/retrieval and code-semantic search without disabling lexical search over the last
promoted code revision.
