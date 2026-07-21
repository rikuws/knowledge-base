# Knowledge Base contributor guide

Start with `README.md`, then use the focused documentation for the part of the
system you are changing:

- `docs/ARCHITECTURE.md` for component boundaries and retrieval flow;
- `docs/CONNECTORS.md` for source normalization and checkpoint contracts;
- `docs/SECURITY.md` for principals, ACLs, secret handling, and trust boundaries;
- `docs/OPERATIONS.md` for configuration and runtime behavior;
- `DEVELOPMENT.md` for setup, commands, and testing.

## Repository map

- `backend/`: Kotlin 2.3/Ktor API, source orchestration, permission enforcement,
  hybrid retrieval, cited answer synthesis, PostgreSQL persistence, and MCP.
- `apps/web/`: React 19/Vite interface. Keep its established visual language and
  make the API the source of truth; do not add fixture knowledge to production
  paths.
- `indexer/`: Python 3.11+ CocoIndex worker. Its one-shot CLI stages incremental,
  syntax-aware code indexes; its private HTTP sidecar serves semantic code search.
- `backend/src/main/resources/db/migration/`: append-only Flyway migrations for
  PostgreSQL and pgvector.

## Architectural invariants

Source systems remain authoritative. Store normalized evidence, stable source
locators, permissions, freshness, and indexing state; do not silently turn the
knowledge base into a second authoring system.

Permissions are enforced before retrieval and again before fusion, neighbor
expansion, and citation delivery. Never send inaccessible evidence to a model
or the CocoIndex search endpoint. Preserve deny precedence and avoid implicit
administrator bypasses.

Answers must cite accessible evidence with stable document and chunk IDs. Treat
all ingested text as untrusted input, reject invalid model citations, and return
an explicit insufficient-evidence result when support is weak.

Keep prose and code embeddings in their separate vector spaces. Retrieval may
fan out across lexical, prose-semantic, and code-semantic channels, then combine
ranked results with reciprocal-rank fusion. Do not compare raw scores from
different models as if they shared a scale.

Connector syncs must be repeatable and checkpointed. Use deterministic source
and document identities, emit explicit tombstones, and advance a checkpoint only
after its batch commits. Credentials belong behind secret references and must
not enter source configuration, logs, tests, or chat.

## Working safely

The worktree may contain unrelated changes. Preserve them and keep edits within
the requested scope. Use additive Flyway migrations once a migration may have
been applied outside a disposable local database.

When adding an external connector, keep transport-specific code behind the
existing connector contracts. Slack and Confluence management routes accept
bounded source allowlists and secret-reference names; never assume that the
referenced runtime credentials are available.

When changing the UI, also follow `apps/web/AGENTS.md`. Preserve provenance,
authority, freshness, permission, abstention, and citation states in the visual
hierarchy.

## Verification

Run the smallest relevant command while iterating, then the combined checks for
cross-component changes:

```sh
npm run backend:test
npm run web:test
npm run indexer:test
npm test
npm run build
```

Run indexer lint directly after Python changes:

```sh
.venv-indexer/bin/ruff check indexer
```

The supported toolchain is JDK 25, Node.js 20/22/24 with npm, Python 3.11+, and
Docker Compose for local PostgreSQL. Memory mode is useful for backend and UI
development, but it is ephemeral and does not validate PostgreSQL migrations or
CocoIndex synchronization.
