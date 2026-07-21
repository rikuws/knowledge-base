# Architecture

This design follows the operating model described in Cerebras's [How we built our knowledge base](https://www.cerebras.ai/blog/how-we-built-our-knowledge-base): knowledge stays in its authoring system, ingestion creates retrievable evidence rather than a replacement wiki, code and prose use appropriate indexes, and answers remain grounded in inspectable sources. Kotlin owns the application and security boundary here; CocoIndex is deliberately isolated as the code-indexing engine.

## Design goal

The system is an evidence retrieval layer, not a second authoring system. Repositories, Slack, Confluence, and Jira remain the places where people create and update knowledge. Connectors normalize their current state into a shared, permission-bearing evidence model so the web application and agents can retrieve from the same facts and cite the original location.

## Runtime topology

```mermaid
flowchart LR
    Sources[Repositories, Slack, Confluence, Jira] --> Ingest[Kotlin connector coordinator]
    Ingest --> CLI[One-shot CocoIndex sync CLI]
    CLI --> Granite[Host-native pinned Granite runtime]
    CLI --> Stage[(Per-source staging tables)]
    Stage --> Promote[Kotlin validation and atomic promotion]
    Ingest --> Promote
    Promote --> PG[(PostgreSQL + pgvector)]
    Web[React web UI] --> API[Kotlin / Ktor API]
    MCP[MCP clients] --> API
    API --> PG
    API --> Embed[Private Granite /v1/embeddings]
    Embed --> Granite
    API --> Search[Code semantic-search sidecar]
    Search --> Granite
    Search --> PG
    API --> Model[Optional chat/reranking provider]
    API --> DemoCLI[Demo-only local Copilot CLI]
    DemoCLI --> Copilot[Remote GitHub Copilot inference]
```

Kotlin is the control plane. It owns source configuration, ingestion orchestration, principal handling, permissions, retrieval planning, answer synthesis, stable-table persistence, the HTTP API, and MCP. Python is isolated to the CocoIndex worker because code indexing benefits from CocoIndex's incremental graph, language detection, Tree-sitter-aware splitting, and embedding integration. The same Python package owns the pinned local Granite runtime. Indexing is CLI-only; the HTTP sidecar exposes health, bounded prose/query embeddings, and semantic code search, not an indexing route.

The React application is an API client. It does not own a private knowledge model or rank evidence in the browser. If the API is unavailable it renders an empty, read-only state and abstains from answering.

## Normalized evidence model

PostgreSQL is the durable shared index:

- `projects` and `project_sources` define reusable retrieval scopes;
- `sources` hold non-secret connector configuration, health, cursor metadata, and authority;
- `documents` retain stable external IDs, source locators, raw content, freshness, metadata, and tombstones;
- `chunks` hold contextual prose chunks, positions, a generated text-search vector, and the legacy 3,072-dimensional rollback projection;
- `code_chunks` hold CocoIndex-produced syntax-aware chunks, line spans, a text-search vector, and the legacy 384-dimensional rollback projection;
- `embedding_generations` records immutable model revision, corpus, width, storage projection, and activation state;
- `prose_chunk_embeddings` and `code_chunk_embeddings` hold generation-scoped Granite vectors in separately indexed partitions;
- ACL tables attach allow/deny rules to projects, sources, and documents;
- `sync_runs` persist queued, running, succeeded, failed, and cancelled source-run state, terminal counts, warnings, and safe errors;
- `answers`, `answer_citations`, and `answer_feedback` preserve the user-visible result and its evidence;
- `pages` link an owner-scoped stable page identity and title to an existing cited answer without copying it into the evidence model.

The schema installs `vector` and `pgcrypto`, uses GIN indexes for lexical fields, and gives every embedding generation its own HNSW graph. The pinned `ibm-granite/granite-embedding-311m-multilingual-r2` revision `44399559930365213510b1ee2eb15ded83374f0e` produces native `vector(768)` prose embeddings and a separately normalized Matryoshka-truncated `vector(384)` code projection. The prior `chunks.embedding halfvec(3072)` and `code_chunks.embedding vector(384)` columns remain as legacy storage rather than being rewritten with incompatible Granite vectors. Returning to either legacy generation is still coverage-checked because evidence changed after the migration may not have a legacy vector. Equal vector widths do not make two generations compatible, and document/query role contracts are part of the identity.

In PostgreSQL mode, lexical retrieval (prose and code) and prose-vector retrieval execute as bounded, ordered GIN/pgvector queries with source, document, project-scope, generation, and metadata filters applied before `LIMIT`; Kotlin then rehydrates only those candidate IDs and repeats authorization. Only the exact active prose generation is eligible. Memory mode implements the same bounded repository contract for development. CocoIndex code-semantic search runs in the separately active code generation and applies the encoded request principal plus requested scopes before ranking; Kotlin rechecks every returned ID before fusion.

Search-only derived prose, such as a Slack thread distillation, is stored as an explicitly marked projection with a validated same-document raw-evidence anchor. Its vector may determine semantic rank, but the repository returns the raw anchor ID and content before fusion. Derived projections are excluded from lexical search, direct hydration, neighbor expansion, reranking, answer context, and citations. This lets lexical and semantic ranks for one Slack passage fuse on the same stable evidence ID without presenting model-created text as authored source material.

## Ingestion lifecycle

Every connector implements two operations:

1. discover independently synchronizable logical sources;
2. ingest one source relative to an opaque connector checkpoint.

An ingestion batch contains only changed documents, explicit tombstones, the complete next checkpoint, and delegated-index receipts. The coordinator commits the batch before advancing its checkpoint, making a failed run retryable.

For prose, Kotlin converts connector-neutral documents into the core model, creates structure-aware chunks from Markdown or plain text, prepends document context, and calls the private Granite `/v1/embeddings` endpoint with the explicit `document` role. It validates model, pinned revision, generation, dimensions, and input contract before upserting documents/chunks and their generation-scoped vectors. Deleted upstream objects retain a deterministic document tombstone, while their obsolete prose and code chunks are removed atomically so inactive vectors do not remain in the retrieval indexes.

An existing corpus moves between embedding spaces through shadow generations.
The prose backfill runs independently of connector sync, upserts bounded batches
by `(generation_id, chunk_id)`, and guards each write with a SHA-256 hash of the
exact effective embedding input. Restarting the backend resumes from the missing
rows. Lexical retrieval remains available, and legacy storage remains available
for a coverage-checked rollback, while the configured semantic channel waits for a locked
coverage check to atomically activate the complete shadow generation. Code
follows the same publication rule, but its rebuild is driven by a full
resynchronization of every repository source.

Repository ingestion is split deliberately:

- Kotlin imports authored Markdown and tracks its content hashes;
- the bounded CocoIndex CLI discovers code, detects its language, recursively splits it on syntax-aware boundaries, embeds it, and incrementally reconciles source-specific chunk and full-document staging tables;
- the worker fingerprints that staged state and returns only a receipt; it never writes the stable reader tables;
- Kotlin locks the deterministic staging tables, verifies paths, hashes, counts, embedding model/revision/generation/role/input-contract/width, tombstones, and the full target revision, then atomically promotes the exact revision into `documents`, `code_chunks`, and the generation-scoped code vectors with source, prose, tombstone, ACL, and project-mapping changes;
- the connector checkpoint advances only after that commit succeeds, so an invalid or changing stage leaves the prior readable revision intact and can be retried.

See [Connector contracts](CONNECTORS.md) for source-specific behavior.

## Background synchronization

Repository, Slack, Confluence, and Jira creation and `POST /api/sources/{id}/sync` return `202 Accepted` after persisting a `queued` run. Work then executes in the Ktor process. Runs transition through `queued` and `running` to `succeeded`, `failed`, or `cancelled`; `GET /api/sync-runs/{id}` supports status polling and `GET /api/sources/{id}/sync-runs` returns bounded source history. Both reads require `MANAGE` access to the source.

A succeeded run's `documentsSeen` and `chunksWritten` values come from the committed ingestion report. Queued, running, failed, and cancelled runs report zero because they have no final completion report, so callers must not present those values as proof that no upstream or staging work occurred. PostgreSQL persists history across ordinary restarts; memory mode does not. Startup marks runs interrupted by a prior process exit as failed and marks their sources degraded rather than claiming that work resumed.

The scheduler is intentionally process-local. It coalesces duplicate nonterminal requests for one source and caps total concurrent runs (`KNOWLEDGE_SYNC_CONCURRENCY`, default two); excess distinct sources remain queued. Every run has a hard deadline (`KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS`, default one hour). A timeout fails the run without advancing an uncommitted checkpoint. The scheduler still has no distributed lease, durable job payload, retry daemon, or multi-replica coordination. Until that exists, operate exactly one active Ktor source-sync scheduler; a PostgreSQL run row records status and history but is not itself a resumable queue.

## Retrieval and answer pipeline

An Ask request follows this sequence:

1. Ktor resolves a `RequestPrincipal` from trusted upstream headers.
2. The requested project/source/document scope is validated. Unreadable project scopes fail closed.
3. The repository returns only evidence allowed by the source, document, and chunk policies. Retrieval channels and neighbor expansion repeat the ACL checks as defense in depth.
4. Lexical and semantic channels fan out concurrently. The optional code-semantic channel runs only for repository sources and receives repository source IDs already authorized by Kotlin plus encoded principal subjects; its SQL applies source, document, and requested-project allow/deny rules before vector ranking, and every hit is then re-resolved through the authorized Kotlin repository. Atlassian-only searches do not call the code sidecar or inherit its availability warning.
5. Channel ranks are merged with reciprocal-rank fusion using `k = 60`. Native lexical and semantic scores are normalized, then combined with RRF, authority, and exponential recency signals.
6. Near-duplicate passages are removed. A configured model reranks at most the top 20 candidates; deterministic heuristic reranking is the fallback. Source/document repeat penalties improve evidence diversity.
7. The final passages are expanded with adjacent chunks from the same authorized document. Ask uses a neighbor radius of one.
8. Synthesis uses only the expanded evidence. Model output must cite each factual paragraph with valid supplied citation numbers; invalid output falls back to deterministic extractive synthesis. The demo-only Copilot CLI is an alternative synthesis boundary, not another retrieval or reranking channel.
9. A sufficiency policy checks relevance before synthesis. Weak accessible evidence produces an explicit `insufficient_evidence` answer with no citations.
10. The answer, citation snapshot, confidence/warnings, and optional feedback are stored for the requesting principal.

Ask and Page creation accept a bounded `detail` value of `brief`, `balanced`,
`detailed`, or `page`. Ask defaults to `balanced`; Page creation defaults to
`page`. The Page presentation produces a wiki-style Markdown body with a cited
introduction and titled sections. Detail changes only final-answer composition,
the model output-token allowance, and the number and structure of deterministic
fallback statements. It does not change retrieval breadth, configured model
reasoning effort, evidence sufficiency, permission enforcement, or citation
validation.

External inference is optional. PostgreSQL mode always uses its dedicated generation-aware embedding provider, which the local stack supplies with the pinned host-native Granite service. `KNOWLEDGE_AI_BASE_URL` and `KNOWLEDGE_AI_API_KEY` affect chat and reranking only; without them, reranking is heuristic and answers are extractive unless the demo-only Copilot CLI synthesis path is enabled. Memory mode retains deterministic feature-hash embeddings so backend/UI development does not require PostgreSQL or Python.

When `KNOWLEDGE_COPILOT_CLI_ENABLED=true`, the backend sends the permission-filtered question and expanded evidence over standard input to the local `copilot` executable. The default invocation runs from a private empty temporary directory, selects `gpt-5.5` with `xhigh` reasoning, and disables CLI tools, custom instructions, built-in MCP, remote export, and auto-update. The executable calls remote GitHub Copilot inference, while the backend retains normal citation validation and deterministic fallback. The same model performs bounded Slack thread distillation. Granite embeddings remain local, reranking stays heuristic, and startup rejects a simultaneously configured OpenAI-compatible chat provider. One CLI completion may run at a time; overlap fails to deterministic synthesis or distillation rather than queuing. The CLI branch is restricted in configuration and request-principal resolution to a loopback, synthetic-`local-user` demonstration and is not a production API integration.

Page creation is a persistence operation over this same pipeline, not another
retrieval or ingestion path. `POST /api/pages` runs Ask for the caller and scope;
if the result is insufficient, it returns `422 Unprocessable Entity` and creates
no Page. Otherwise, it stores an owner-scoped `pages` row linked to that answer.
Page text is never inserted into `documents`, `chunks`, or `code_chunks`, so it
cannot be retrieved recursively or gain authority merely by being saved.

Opening a Page resolves its linked answer as the current principal and rechecks
access to every cited document. If any citation is no longer readable, the API
returns a redacted insufficient-evidence Page rather than the stored body or
citation snapshots. The upstream documents remain the authority throughout the
Page lifecycle.

## Interfaces

The web API exposes bootstrap data, projects, documents, search, Ask/answer history, owner-scoped Pages, feedback, explicit source read ACLs, connector creation, background source synchronization, and sync-run polling/history. `POST /api/ask` and `POST /api/pages` accept `{question, scope, detail}`. The optional `detail` defaults to `balanced` for Ask and `page` for Page creation. Page creation returns `201 Created`, `GET /api/pages` lists the caller's Pages, and `GET /api/pages/{id}` opens one after citation authorization is revalidated. Health probes are available at `/health/live` and `/health/ready`.

Bootstrap includes an opaque `principalContextRevision`: a SHA-256 digest of the complete request-time user/service identity and sorted group/role memberships. The browser uses revision changes to abort in-flight permission-bearing work, clear and remount its workspace state, and refetch through the API. The digest is a cache partition signal, not an authentication token or authorization decision.

The `/mcp` JSON-RPC endpoint exposes raw permission-aware retrieval primitives:

- `search`;
- `search_code`;
- `get_document`;
- `who_knows`.

MCP deliberately exposes evidence operations rather than a second answer planner. The Ktor application remains responsible for retrieval composition and cited answer synthesis.

## Deployment modes

### PostgreSQL mode

This is the complete mode. Flyway initializes the normalized schema; answers, Pages, checkpoints, and sync-run history survive restarts; repository code staging is delegated to the CocoIndex CLI and promoted by Kotlin. Ktor requires a dedicated embedding provider; the local stack uses the private Granite/CocoIndex HTTP service at `KNOWLEDGE_EMBEDDING_BASE_URL` for prose embeddings and `KNOWLEDGE_COCOINDEX_URL` for code semantic search. Code indexing still runs through the one-shot CLI rather than HTTP.

### Memory mode

This is a developer fallback. Projects, sources, evidence, checkpoints, answers, Pages, and feedback live only in the backend process. Repository Markdown can be synchronized, but code indexing is disabled because the CocoIndex projection requires PostgreSQL. Restarting the backend clears all state.

## Deliberate boundaries

- The service trusts an upstream identity layer; it does not implement login or token verification itself.
- Repository, bounded Slack-channel, bounded Confluence-space, and bounded Jira-project lifecycle are wired to HTTP. External connectors remain inert until an operator supplies an explicit upstream allowlist, host allowlist, reader mapping, and valid environment-secret references.
- New sources require explicit reader mappings. Project membership and source-administrator status do not grant evidence access.
- Pages are non-authoritative, owner-scoped saved answer views. They are never indexed, exposed through MCP as evidence, or eligible as input to Search or Ask.
- Untrusted Markdown never causes an automatic remote image request in the web application. External image URLs become text; repository-relative image references remain non-fetching contextual controls.
- API and MCP operations emit content-free audit events. PostgreSQL mode persists them in `audit_events`; memory mode keeps them only for the life of the process. Audit retention/export, aggregate operational metrics, tracing, rate limiting, automated scheduling, and alerting remain deployment work.
