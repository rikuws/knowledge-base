# Development

## Repository layout

| Path | Responsibility |
| --- | --- |
| `backend/` | Kotlin/Ktor API, ingestion orchestration, ACLs, retrieval, answer synthesis, PostgreSQL persistence, and MCP |
| `apps/web/` | React/Vite user interface and API client |
| `indexer/` | Python worker: one-shot CocoIndex staging CLI plus the private Granite embedding/code-search service |
| `backend/src/main/resources/db/migration/` | Flyway-managed PostgreSQL schema |
| `docker-compose.yml` | Local pgvector-enabled PostgreSQL |

JDK 25, an even-numbered Node.js release (20, 22, or 24+), Python 3.11+, and Docker are the supported local toolchain. JDK 25 is required so the default macOS filesystem provider exposes race-resistant `SecureDirectoryStream` traversal for repository Markdown. The Gradle wrapper pins Gradle 9.6.1; Kotlin and Ktor versions are pinned in the Gradle build files.

## First setup

```sh
cp .env.example .env
chmod 600 .env
npm run web:setup
npm run indexer:setup
npm run db:up
```

Edit `.env`, especially `KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS` and the absolute
`KNOWLEDGE_INDEXER_DIRECTORY`. The unified launcher loads this file without
shell evaluation; an environment value already exported in the invoking shell
wins over the file:

```sh
npm run dev
```

`.env` is ignored by Git and should remain readable only by its owner (`chmod 600 .env`). Never put credentials in source configuration, JSON requests, Gradle properties, or command-line arguments. The launcher never prints environment values. It gives each child an explicit environment allowlist: connector and chat-model credentials reach Ktor only, configured connector secret values require an explicitly allowed name, and the Python processes receive only their database, sidecar-auth, pinned-model-download, and cache settings.

## Development processes

`npm run dev` is the default durable development loop. It:

1. starts the Compose PostgreSQL service and waits for its container health check;
2. starts and monitors the host-native Granite/CocoIndex service, Ktor, and Vite;
3. waits for the pinned Granite service, Ktor `/health/ready`, and Vite; Ktor
   readiness validates the model identity and input contracts;
4. sends an authenticated, content-free semantic-search probe to verify the
   code generation and PostgreSQL query path; and
5. stops every managed application process if one exits or the launcher receives
   `SIGINT`, `SIGTERM`, or `SIGHUP`.

The launcher leaves the PostgreSQL container running to preserve data. Use
`npm run db:down` when you want to stop it. Override the ten-minute readiness
deadline with `KNOWLEDGE_DEV_STARTUP_TIMEOUT_SECONDS` (10–3600 seconds).
This is one absolute budget shared by Compose startup, service readiness, and
the final semantic probe; later phases receive only the time left by earlier phases.

For isolated component work, first export `.env`, then use separate shells:

```sh
set -a
. ./.env
set +a
npm run indexer:serve
npm run backend:dev
npm run web:dev
```

The endpoints are:

- web UI: <http://localhost:5173>;
- Ktor API and MCP: <http://localhost:8080>;
- Granite/CocoIndex internal service: <http://127.0.0.1:8091>;
- PostgreSQL: `localhost:5432`, database `knowledge`.

Vite proxies backend paths during development. It targets `http://127.0.0.1:8080` by default; set `KNOWLEDGE_API_PROXY_TARGET` when a test backend runs elsewhere. A production web build can instead be served by Ktor from `apps/web/dist`, or from the directory named by `KNOWLEDGE_WEB_DIST`.

## Local Granite embeddings

PostgreSQL mode requires the dedicated generation-aware embedding provider. The
checked-in local configuration points Ktor at the private host-native endpoint
`http://127.0.0.1:8091/v1` and pins
`ibm-granite/granite-embedding-311m-multilingual-r2` to commit
`44399559930365213510b1ee2eb15ded83374f0e`. The same artifact produces native
768-dimensional prose vectors and normalized, Matryoshka-truncated
384-dimensional code vectors, but the two corpora retain independent generation
IDs, tables, indexes, and activation state.

The first `npm run dev` downloads the public model artifact into the local
Hugging Face cache and validates its native width before the service becomes
healthy. Later starts use that cache; evidence text and queries are embedded on
the host. `GRANITE_EMBED_DEVICE` may be left blank for automatic selection or
set to a supported value such as `cpu`, `mps`, or `cuda:0`.

These values form one compatibility contract and must change together only with
a new schema generation and full rebuild:

```sh
GRANITE_EMBED_MODEL=ibm-granite/granite-embedding-311m-multilingual-r2
GRANITE_EMBED_REVISION=44399559930365213510b1ee2eb15ded83374f0e
KNOWLEDGE_EMBEDDING_DIMENSIONS=768
KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT=granite-retrieval-document-v1
KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT=granite-retrieval-query-v1
```

`KNOWLEDGE_AI_BASE_URL` and `KNOWLEDGE_AI_API_KEY` configure chat/reranking
only. They never select or receive embeddings. Inspect the exact loaded identity
and both generation IDs with `curl http://127.0.0.1:8091/health`; Ktor's
`/health/ready` additionally checks that its configured prose identity and input
contracts match the provider.

The document, query, and health timeout settings are operational rather than
generation identity. They are deliberately separate and each accepts 1–600
seconds. Document batches may need a longer deadline on CPU; interactive query
and readiness calls should fail faster:

```sh
KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS=120
KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS=30
KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS=10
```

## Demo-only Copilot synthesis

For the single-user demo, install and authenticate the sanctioned Copilot CLI as the same OS user that runs Ktor, then set these local `.env` values:

```sh
KNOWLEDGE_BIND_HOST=127.0.0.1
KNOWLEDGE_REQUIRE_PRINCIPAL=false
KNOWLEDGE_COPILOT_CLI_ENABLED=true
KNOWLEDGE_COPILOT_COMMAND=copilot
KNOWLEDGE_COPILOT_MODEL=gpt-5.5
KNOWLEDGE_COPILOT_REASONING_EFFORT=xhigh
KNOWLEDGE_COPILOT_TIMEOUT_SECONDS=300
```

The backend refuses to enable this mode unless `KNOWLEDGE_BIND_HOST=127.0.0.1` and `KNOWLEDGE_REQUIRE_PRINCIPAL=false`; Vite uses the same bind setting. Requests may omit identity headers or send only the exact `X-Knowledge-Principal: local-user` used by the curl examples; service, group, role, and alternate-user selection is rejected. This demo path sends the permission-filtered question and evidence over standard input to the local executable, which calls remote GitHub Copilot inference and retains session data locally under the backend OS user's Copilot account. The backend runs the CLI from a private empty temporary directory and disables CLI tools, custom instructions, built-in MCP, remote export, and auto-update. Citation validation and deterministic synthesis fallback remain active, and the answer UI displays a warning if deterministic fallback was needed. Only one CLI completion runs at a time; an overlapping request falls back immediately instead of forming an unbounded queue.

This is not a production API integration. It overrides answer synthesis for both Ask and Page creation and performs bounded Slack thread distillation. Granite embeddings remain local and reranking stays heuristic; startup rejects a simultaneously configured OpenAI-compatible chat provider. Leave `KNOWLEDGE_COPILOT_CLI_ENABLED=false` for shared or production environments.

## Fast memory-mode loop

Memory mode requires neither PostgreSQL nor CocoIndex:

```sh
KNOWLEDGE_STORAGE=memory npm run backend:dev
npm run web:dev
```

It is useful for API, retrieval, and UI work. State and deterministic fallback embeddings are process-local, repository code indexing is disabled, and repository sync imports Markdown only. Set `KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS` if testing repository registration.

Source creation and synchronization return `202 Accepted` with a persisted run record. Tests and local tools should poll `GET /api/sync-runs/{id}` instead of assuming that a successful enqueue means ingestion has finished. In memory mode the run history is process-local along with the rest of the repository.

Background source work executes at `KNOWLEDGE_SYNC_CONCURRENCY=2` by default and has a one-hour `KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS=3600` deadline. Same-source requests made while a run is queued or running return that existing run ID. Keep these bounds low enough for upstream quotas; increasing concurrency does not increase an upstream system's allowance.

## Tests and builds

Run a focused suite while iterating:

```sh
npm run dev-stack:test
npm run backend:test
npm run web:typecheck
npm run web:test
npm run indexer:test
```

Run the launcher, JVM, and web suites together:

```sh
npm test
```

Build the backend and production frontend:

```sh
npm run build
```

The equivalent component commands are:

```sh
./gradlew :backend:test
./gradlew :backend:build
npm --prefix apps/web run typecheck
npm --prefix apps/web test
npm --prefix apps/web run test:coverage
npm --prefix apps/web run test:e2e
npm --prefix apps/web run build
.venv-indexer/bin/python -m pytest indexer/tests
```

The web application and its tests are strict TypeScript. Type checking also
rejects JavaScript-family source files under `apps/web/src` and
`apps/web/public`, as well as a legacy `vite.config.mjs`, so CI cannot silently
reintroduce an unchecked application path. Coverage runs enforce the checked-in
thresholds in `apps/web/vite.config.ts`. Browser smoke tests build and serve the
production bundle, mock API responses only at the browser network boundary, and
cover navigation, insufficient evidence, offline behavior, and the responsive
navigation drawer.

## PostgreSQL schema changes

Flyway runs on backend startup in PostgreSQL mode. Add a new migration under `backend/src/main/resources/db/migration/`; do not edit a migration that has already been applied outside disposable local environments.

The generation-aware schema keeps legacy rollback projections beside the pinned Granite R2 spaces:

- legacy prose: `halfvec(3072)` in `chunks.embedding`;
- Granite prose: `vector(768)` in a generation partition of `prose_chunk_embeddings`;
- legacy code: `vector(384)` in `code_chunks.embedding`;
- Granite code: `vector(384)` in a separate generation partition of `code_chunk_embeddings`.

Vector width alone never identifies a compatible space. A new model revision, output projection, document/query role contract, or effective embedding-input contract requires an immutable `embedding_generations` row, a dedicated partition and HNSW index, and a complete resumable backfill/reindex. Keep the new generation `building` until `embedding_generation_coverage` reports no missing chunks. `try_activate_embedding_generation` returns `false` while coverage is incomplete and atomically swaps the corpus generation only when it is complete; `activate_embedding_generation` is the strict operator wrapper. Do not update generation status directly.

CocoIndex never publishes directly to reader-facing tables. The `sync` CLI reconciles source-specific staging tables and emits a receipt; Kotlin locks and validates those tables and promotes the exact staged revision inside the same PostgreSQL transaction as source, prose-document, tombstone, and project-mapping changes. Keep that ownership split when changing the indexer.

## Adding a connector

Implement `SourceConnector` with deterministic source/document IDs and connector-owned checkpoints. Return only changed documents plus explicit tombstones; the coordinator persists the checkpoint only after the batch commit succeeds. Put authentication behind `SecretReference` and `SecretProvider`.

Creation requests must supply the intended user, group, role, and service readers explicitly through `access`. Do not infer source visibility from project membership or from the `knowledge-admin` role: administrators receive source `MANAGE`, not implicit evidence `READ`.

See [Connector contracts](docs/CONNECTORS.md) before wiring a transport. Repository, Slack-channel, Confluence-space, and Jira-project lifecycle routes are available through HTTP. External connector activation still requires approved upstream scopes, exact hosts, explicit readers, and environment secrets named by the creation request.

## Retrieval changes

Preserve these invariants:

1. Resolve the request principal and source/document/chunk permissions before ranking.
2. Apply the same filters again when combining channel results and expanding neighbors.
3. Keep cited evidence stable by document and chunk ID.
4. Treat evidence as untrusted prompt input.
5. Abstain when the accessible evidence is insufficient or model citations are invalid.
6. Create a Page only from a sufficient cited answer; never insert Page text into
   evidence tables or retrieval channels.
7. Keep Pages owner-scoped and recheck current access to every citation whenever
   one is opened.

Relevant tests live under `backend/src/test/kotlin/io/knowledgebase/` and cover ACL evaluation, chunking, hybrid ranking, answer synthesis, connectors, ingestion, and MCP.

When changing Markdown rendering, preserve the non-fetching boundary: external image URLs render as text and repository-relative image references render as contextual controls, never automatic browser image requests.
