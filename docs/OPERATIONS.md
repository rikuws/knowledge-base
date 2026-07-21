# Operations

## Runtime requirements

The complete local stack is:

- PostgreSQL 17 with pgvector on port 5432;
- the Ktor service on port 8080;
- the internal host-native Granite embedding and CocoIndex semantic-search service on loopback port 8091;
- the Vite development server on port 5173.

Repository code indexing does not travel through the HTTP service. Ktor starts a bounded one-shot CocoIndex CLI process for each repository run. The HTTP process serves the required PostgreSQL prose-embedding provider and the code-semantic query channel from the same pinned local Granite artifact.

Use JDK 25, an even-numbered Node.js release (20, 22, or 24+), and Python 3.11+. PostgreSQL mode is the durable operating mode; memory mode is an ephemeral development fallback.

## Configuration

Copy `.env.example` to `.env`, set it to owner-only permissions (`chmod 600
.env`), and replace local placeholders. The unified local
launcher reads this file as dotenv data without shell evaluation. Existing
exported values, including explicitly empty values, take precedence:

```sh
npm run dev
```

On POSIX systems, the launcher rejects a `.env` owned by another user or with
any group/world permission bits set.

Ktor, Vite, and CocoIndex do not parse `.env` themselves. When running a
component manually, export the file in that component's shell. A process manager
or container platform should inject the same settings directly in deployed
environments. The launcher gives Docker, CocoIndex, Ktor, and Vite separate
environment allowlists; only Ktor receives backend connector/chat-model credentials
and explicitly named connector secret values, while the Python worker/service receive
only their database, sidecar-auth, pinned-model-download, and cache settings. `KNOWLEDGE_DEV_STARTUP_TIMEOUT_SECONDS`
controls one absolute deadline across every startup phase and accepts 10–3600
seconds (default 600).

The local Granite embedding boundary has these settings:

| Setting | Default | Purpose |
| --- | --- | --- |
| `GRANITE_EMBED_MODEL` | `ibm-granite/granite-embedding-311m-multilingual-r2` | Hugging Face artifact used by both Python entry points. |
| `GRANITE_EMBED_REVISION` | `44399559930365213510b1ee2eb15ded83374f0e` | Immutable 40-character artifact commit. Mutable revisions are rejected. |
| `GRANITE_EMBED_DEVICE` | auto | Sentence Transformers device selection; set `cpu`, `mps`, or a deployment-specific CUDA device only after verifying support. |
| `GRANITE_EMBED_BATCH_SIZE` | `8` | Resident HTTP inference batch size, bounded to 1–64; CocoIndex controls one-shot code batching separately. |
| `KNOWLEDGE_EMBEDDING_BASE_URL` | none | Dedicated Ktor prose provider; PostgreSQL mode requires it. Local development uses `http://127.0.0.1:8091/v1`. |
| `KNOWLEDGE_EMBEDDING_API_KEY` | none | Bearer token for a non-loopback embedding provider. It may be omitted on exact loopback. |
| `KNOWLEDGE_EMBEDDING_MODEL` | pinned Granite model | Provider identity expected by Ktor. |
| `KNOWLEDGE_EMBEDDING_REVISION` | pinned commit above | Provider revision expected by Ktor. |
| `KNOWLEDGE_EMBEDDING_DIMENSIONS` | `768` | Native prose output width. Code remains a separate 384-dimensional projection. |
| `KNOWLEDGE_EMBEDDING_GENERATION` | pinned `...:prose:768` ID | Exact prose vector-space identity registered by Flyway. |
| `KNOWLEDGE_EMBEDDING_DOCUMENT_INPUT_CONTRACT` | `granite-retrieval-document-v1` | Immutable effective document-input/role contract. |
| `KNOWLEDGE_EMBEDDING_QUERY_INPUT_CONTRACT` | `granite-retrieval-query-v1` | Query role contract that must match provider health/responses. |
| `KNOWLEDGE_EMBEDDING_DOCUMENT_TIMEOUT_SECONDS` | `120` | Per-batch ingestion/backfill embedding deadline. |
| `KNOWLEDGE_EMBEDDING_QUERY_TIMEOUT_SECONDS` | `30` | Interactive query-embedding deadline. |
| `KNOWLEDGE_EMBEDDING_HEALTH_TIMEOUT_SECONDS` | `10` | Provider readiness-check deadline. |

The model artifact is downloaded once into the configured Hugging Face cache on
first service/worker use and then loaded locally. `HF_TOKEN` or
`HUGGING_FACE_HUB_TOKEN` is optional for registry authentication or a controlled
mirror; it authorizes artifact download only and never receives source content.
Keep the model ID, revision, generation, dimensions, and input contracts aligned.
Changing any one requires a new immutable schema generation and complete rebuild.
The three embedding timeouts are independent, accept 1–600 seconds, and fail
startup on malformed or out-of-range values. Keep document batches tolerant of
local accelerator/CPU latency without giving interactive queries the same long
deadline.

The demo-only Copilot CLI inference mode has these settings:

| Setting | Default | Purpose |
| --- | --- | --- |
| `KNOWLEDGE_BIND_HOST` | `127.0.0.1` | Shared Ktor/Vite bind host; Copilot mode requires this exact loopback address. |
| `KNOWLEDGE_COPILOT_CLI_ENABLED` | `false` | Enables Copilot CLI for answer synthesis and Slack thread distillation. A local demo `.env` may set it to `true`. |
| `KNOWLEDGE_COPILOT_COMMAND` | `copilot` | Local sanctioned Copilot CLI executable. |
| `KNOWLEDGE_COPILOT_MODEL` | `gpt-5.5` | Model requested from GitHub Copilot. |
| `KNOWLEDGE_COPILOT_REASONING_EFFORT` | `xhigh` | Requested reasoning effort. |
| `KNOWLEDGE_COPILOT_TIMEOUT_SECONDS` | `300` | Maximum synthesis-process runtime. |

Enable this only for a loopback, single-user demonstration with `KNOWLEDGE_BIND_HOST=127.0.0.1`, `KNOWLEDGE_REQUIRE_PRINCIPAL=false`, and a blank `KNOWLEDGE_AI_API_KEY`. Startup rejects any other bind or a simultaneously configured generic hosted chat provider. Requests may omit identity headers or use the exact fixed `X-Knowledge-Principal: local-user`; service, group, role, and alternate-user selection is rejected. Malformed enable/timeout values fail startup instead of silently changing provider behavior. Install and authenticate the sanctioned CLI as the backend OS user before startup. This is not a production API integration.

Two database URL formats are intentional:

- Ktor/Flyway use `DATABASE_URL=jdbc:postgresql://...` plus `DATABASE_USER` and `DATABASE_PASSWORD`;
- Python/asyncpg use `POSTGRES_URL=postgresql://user:password@host/database`.

`KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS` is an operating-system path-separator-delimited allowlist. On macOS/Linux, separate multiple roots with `:`. Do not set it to `/`.

Set `KNOWLEDGE_INDEXER_DIRECTORY` to the absolute `indexer/` directory used by the backend's one-shot worker. This removes process-working-directory ambiguity under Gradle, packaged services, and process supervisors. Startup rejects a configured path that is not a directory without logging its value.

`KNOWLEDGE_COCOINDEX_PROCESS_TIMEOUT_SECONDS` bounds only that one-shot child process (default 2,700 seconds, allowed range 60–86,400). Startup requires it to be strictly shorter than `KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS`; leave at least 300 seconds of outer-run headroom because repository discovery and Markdown ingestion happen before the child, while cleanup, staged-receipt validation, atomic promotion, and checkpoint persistence happen around or after it. This setting does not control the HTTP `/v1/search` sidecar, prose embedding calls, the overall source run, or the development startup deadline. Changing it neither changes an embedding generation nor requires a reindex.

Repository Markdown ingestion additionally needs a filesystem provider with Java `SecureDirectoryStream` support. JDK 25 supplies it through the default macOS and Linux providers, and the backend test suite verifies macOS traversal in CI. On an unsupported custom provider, Markdown is safely skipped with a run warning and the prior Markdown checkpoint is retained while CocoIndex code indexing continues.

The Markdown walker has repository-wide file, byte, directory, depth, and visited-entry limits in addition to its 2 MiB per-file default. A limit breach fails that Markdown snapshot without advancing its checkpoint. This is an operator-visible sync failure, not a partial success; reduce the repository scope or exclusions before retrying rather than raising limits reflexively.

## Start and stop locally

First-time setup:

```sh
npm run web:setup
npm run indexer:setup
npm run db:up
```

Start the durable local stack:

```sh
npm run dev
```

This starts or reuses PostgreSQL, starts and monitors the Granite/CocoIndex
service, Ktor, and Vite, and reports ready only after the pinned model loads,
Ktor verifies the provider identity/contracts, and a real semantic code query
against PostgreSQL succeeds. The probes use the configured bearer token without
printing it. A first start can take several minutes while the model artifact is
downloaded and initialized. An application-process
exit stops the other managed application processes. Ctrl-C does the same;
PostgreSQL remains running so its named volume and local state are preserved.

For component-level diagnosis, export `.env` and start one process per shell:

```sh
set -a
. ./.env
set +a
npm run indexer:serve
npm run backend:dev
npm run web:dev
```

Stop PostgreSQL while keeping its named volume:

```sh
npm run db:down
```

Inspect the database container with:

```sh
docker compose ps
docker compose logs postgres
```

Flyway migrations run synchronously during backend startup. A migration or database connection failure prevents readiness.

## Health checks

```sh
curl http://localhost:8080/health/live
curl http://localhost:8080/health/ready
curl http://127.0.0.1:8091/health
```

`/health/live` confirms that Ktor can answer. `/health/ready` performs a
repository read and validates the configured prose provider's model, pinned
revision, generation, dimensions, and document/query input contracts. PostgreSQL
or embedding-provider failures therefore surface there. The private service
loads and validates Granite before it starts accepting traffic; `/health`
reports `ready`, `model`, `revision`, `device`, supported widths, input contracts,
and both generation IDs. It performs no database query, so the launcher follows
it with a minimal authenticated `/v1/search` probe after Ktor migrations finish.
The response contains runtime metadata only, but the endpoint should remain on
the private service network.

The web application falls back to a truthful empty, read-only state when Ktor is unreachable. It never substitutes sample documents or general model knowledge.

### Web branding

The web shell reads deployment branding from
`apps/web/public/brand-config.json`. Vite copies this file into the built web
root without bundling it, so a deployment can replace the file after
`npm run build` without recompiling React. The TypeScript entry point fetches
and validates the JSON before rendering; an unavailable or invalid file falls
back to the checked-in Fintraffic identity. The checked-in configuration uses
the Fintraffic title, official mark, and published brand, interaction, neutral,
and semantic color scales.

`title`, `documentTitle`, `logoSrc`, `faviconSrc`, and `showWorkspaceName`
control the visible identity. The `colors` object maps company colors onto
semantic UI roles such as `canvas`, `action`, `link`, `success`, `warning`, and
`danger`; omitted or invalid entries retain the checked-in defaults. Keep logo
and favicon assets local to the deployed web root when possible. Branding does
not replace the API-owned workspace name or affect permission-bearing data.

## Repository source operations

Registering a repository creates a stable source ID from its canonical path and queues an incremental synchronization. Configure the intended readers explicitly; project membership and the `knowledge-admin` role do not grant evidence `READ`:

```sh
curl --request POST http://localhost:8080/api/sources/repository \
  --header 'Content-Type: application/json' \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin' \
  --data '{"name":"Product repository","root":"/absolute/path/to/repository","projectIds":["all-knowledge"],"access":{"groups":["engineering"]}}'
```

The response is `202 Accepted` and contains the source plus a persisted run whose initial status is `queued`. Poll the returned run ID until it reaches `succeeded`, `failed`, or `cancelled`:

```sh
curl http://localhost:8080/api/sync-runs/SYNC_RUN_ID \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin'
```

List bounded history for the source:

```sh
curl 'http://localhost:8080/api/sources/SOURCE_ID/sync-runs?limit=25' \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin'
```

Queue another incremental run later:

```sh
curl --request POST http://localhost:8080/api/sources/SOURCE_ID/sync \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin'
```

The caller must have `MANAGE` permission on the source or the `knowledge-admin` source-configuration role, and any matching explicit `MANAGE` denial still wins. Source administration does not imply evidence `READ`. Status and history reads enforce the same management boundary.

PostgreSQL persists every state transition in `sync_runs`. A succeeded run's `documentsSeen` is the discovered evidence count, including delegated code documents; `chunksWritten` is the committed prose-chunk count plus promoted code chunks. Queued/running values are zero because no completion report exists, and failed/cancelled runs do not claim partial counts. Warnings are bounded and API failure text is deliberately generic. Validated `failureStage` and `failureCode` fields provide content-free diagnosis in run history and source views. On backend startup, previously queued or running rows become failed with an interruption classification and their sources become degraded. They are not resumed automatically.

The background runner is an in-process scheduler, not a distributed queue. Duplicate requests for a queued/running source coalesce to the existing run. At most `KNOWLEDGE_SYNC_CONCURRENCY` distinct sources execute at once (default two, allowed range 1–32), and each run is stopped after `KNOWLEDGE_SYNC_RUN_TIMEOUT_SECONDS` (default 3,600, allowed range 60–86,400). A one-shot worker watchdog firing first is reported as `cocoindex_process` / `worker_timeout`; an overall source-run deadline is reported as `sync_runner` / `sync.run.timeout`. It has no cross-replica lock, durable job payload, automatic run replay, or periodic trigger. Operate one active backend source-sync scheduler. If reads are scaled separately, route all source creation/access/sync operations to that single active instance. An external authenticated scheduler may call the narrow sync endpoint for periodic refresh and must poll the returned run; same-process overlap coalesces, while multiple schedulers remain unsupported.

For Slack, create a dedicated internal app with a bot token. Grant only the read scopes needed for the selected public/private channel types (`channels:read`, `channels:history`, `groups:read`, `groups:history`, and `reactions:read` for the supported set), then invite that bot to each channel before source creation. Do not use a personal user token, request posting/DM/file scopes, or configure an app-level token. Shared and externally shared Slack Connect channels are rejected. The current implementation is a bounded pull/full-reconciliation demo and never opens Socket Mode.

Do not put a real Slack credential in a request, source record, repository file, or chat transcript. Provision it only in the backend's secret environment, allowlist its variable name, and create explicit Slack channel sources using that reference:

```sh
curl --request POST http://localhost:8080/api/sources/slack \
  --header 'Content-Type: application/json' \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin' \
  --data '{"workspaceId":"T123","workspaceName":"Acme","channelIds":["C123"],"tokenSecretReference":"SLACK_BOT_TOKEN","projectIds":["all-knowledge"],"workspaceBaseUrl":"https://acme.slack.com","access":{"groups":["engineering"]}}'
```

Create explicit Confluence space sources the same way; the request names environment variables, never credential values:

```sh
curl --request POST http://localhost:8080/api/sources/confluence \
  --header 'Content-Type: application/json' \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin' \
  --data '{"siteId":"acme","siteName":"Acme","baseUrl":"https://acme.atlassian.net","spaceKeys":["ENG"],"usernameSecretReference":"ATLASSIAN_EMAIL","apiTokenSecretReference":"ATLASSIAN_API_TOKEN","projectIds":["all-knowledge"],"access":{"groups":["engineering"]}}'
```

Create explicit Jira project sources with the same Atlassian secret references. Project keys select the initial projects, while the persisted source identity uses each project's immutable numeric Jira ID:

```sh
curl --request POST http://localhost:8080/api/sources/jira \
  --header 'Content-Type: application/json' \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin' \
  --data '{"siteId":"acme","siteName":"Acme","baseUrl":"https://acme.atlassian.net","projectKeys":["ENG"],"usernameSecretReference":"ATLASSIAN_EMAIL","apiTokenSecretReference":"ATLASSIAN_API_TOKEN","projectIds":["all-knowledge"],"access":{"groups":["engineering"]}}'
```

The external routes verify the complete selected allowlist before creating anything, create one source per channel, space, or project, queue one initial run per source, and return `202 Accepted` with `{"sources":[{"source":...,"syncRun":...}]}`. Poll each run independently. Later refreshes use the normal `/api/sources/{id}/sync` route and reconstruct the transport from persisted non-secret metadata.

Before either Atlassian route can run, list `ATLASSIAN_EMAIL` and `ATLASSIAN_API_TOKEN` in `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES`, set their credential values only in the backend environment, and add the exact site hostname to the product-specific allowlist (`KNOWLEDGE_ALLOWED_CONFLUENCE_HOSTS` and/or `KNOWLEDGE_ALLOWED_JIRA_HOSTS`). The built-in Basic-auth flow is intended for an operator-managed internal deployment. A product-facing multi-user installation should replace it with Atlassian OAuth 2.0 (3LO) behind the same secret-provider boundary.

Confluence pages with effective read restrictions, Jira issues with issue security, and Jira comments with visibility restrictions or Jira Service Management internal visibility are skipped rather than widened to source readers. Keep each source's explicit reader mapping no broader than the uniformly readable upstream population; connector-account visibility alone is not an authorization mapping.

## CocoIndex operation

Repository synchronization uses only the CLI process configured by `KNOWLEDGE_COCOINDEX_COMMAND`. It starts from the explicit `KNOWLEDGE_INDEXER_DIRECTORY` when configured and reads one non-secret request from standard input. It must inherit a valid `POSTGRES_URL`. Configure `COCOINDEX_DB` as an absolute path that the backend's child-process sandbox can write. The supplied local example keeps it under the ignored `indexer/.cocoindex/` directory; deployed environments should place it on persistent storage and back it up with the rest of the indexing state. If unset, CocoIndex falls back to `$XDG_STATE_HOME/knowledge-base/cocoindex.db` or `~/.local/state/knowledge-base/cocoindex.db`, which may be outside a workspace-only sandbox.

Both Python entry points require the same `GRANITE_EMBED_MODEL` and pinned
`GRANITE_EMBED_REVISION`. The supplied artifact is public. If deployment policy
requires registry authentication, set `HF_TOKEN` (or the compatibility name
`HUGGING_FACE_HUB_TOKEN`) in the protected runtime environment. The unified
launcher scopes that credential to Ktor's one-shot worker path and the private
Granite/CocoIndex service; it does not reach Docker or Vite. Never use a mutable
branch/tag or change the artifact without a new schema generation and full
rebuild.

The CLI reconciles source-specific staging tables and returns a fingerprinted receipt. Standard output is a strict one-receipt JSON protocol; nested CocoIndex/native progress output is discarded before it can enter process plumbing. The worker never writes `documents` or `code_chunks`. Kotlin locks and validates the staging tables, then promotes the exact revision within the ingestion transaction. If the CLI, receipt validation, promotion, or checkpoint write fails, the run fails; a failed promotion leaves the previous stable reader projection intact.

CocoIndex records its staging-table lifecycle in `COCOINDEX_DB`. Relocating or restoring that state can leave an existing worker-owned staging table without the corresponding local lifecycle record; resetting PostgreSQL alone can create the inverse mismatch. Same-source worker processes acquire a PostgreSQL advisory lock before touching CocoIndex state or staging tables. On PostgreSQL's typed duplicate-table or missing-table error, the worker clears only the affected CocoIndex app, drops only that source's deterministic `coco_code_*` and `coco_document_*` staging pair, and performs one complete rebuild. It never resets stable `documents` or `code_chunks`, retries recovery only once, and reports `StagingRecoveryExhaustedError` if the repaired relation state collides again. Any unrelated database error still fails closed. Use `knowledge-code-indexer --version` to verify the fixed, content-free worker build identifier before diagnosing a long-running installation.

The private HTTP process serves both prose embeddings and semantic code
retrieval. Start `npm run indexer:serve` and set:

```sh
KNOWLEDGE_COCOINDEX_URL=http://127.0.0.1:8091
KNOWLEDGE_EMBEDDING_BASE_URL=http://127.0.0.1:8091/v1
```

PostgreSQL-mode Ktor startup/readiness requires the prose provider. If the
service later becomes unavailable, affected embedding and code-semantic channels
fail closed while lexical retrieval continues from the stable tables and the
response reports degraded coverage. Connector synchronization that needs new
prose embeddings fails without committing its checkpoint.

The service exposes only `GET /health`, `POST /v1/embeddings`, and
`POST /v1/search`; there is no HTTP indexing endpoint. Exact-loopback development
may leave `KNOWLEDGE_COCOINDEX_TOKEN` and `KNOWLEDGE_EMBEDDING_API_KEY` blank.
For non-loopback deployment, set the same strong token for Ktor and the service,
keep it private, and provide HTTPS at both URLs Ktor calls. If both URLs address
the same origin, Ktor rejects conflicting token values and can inherit
`KNOWLEDGE_COCOINDEX_TOKEN` when the embedding key is omitted. The one-shot CLI
does not inherit the sidecar token.

The first service start or indexing run may take longer while the pinned local
Granite model initializes. Code vectors use the explicit `document` role and a
normalized 384-dimensional Matryoshka projection in a code-only generation;
they are never compared with 768-dimensional prose vectors or the legacy code
projection.

## Embedding generation rollout

Flyway registers the pinned Granite prose and code generations as `building` while leaving the legacy prose and code generations `active`. Backfill processes may safely upsert the shadow relations by `(generation_id, chunk_id)` and resume after interruption. Each row records a lowercase SHA-256 `input_hash` of the exact effective document-embedding input; a matching hash may be skipped, while a mismatch must be recomputed.

In PostgreSQL mode, Ktor starts a nonblocking prose backfill automatically after
it has initialized the repository and validated the configured Granite identity.
It requests at most 64 document-role embeddings per batch, writes only rows whose
content hash still matches, and persists progress entirely in the shadow table.
A concurrent connector edit is therefore discarded and picked up again rather
than publishing a stale vector. Provider/database failures retry with bounded
exponential delay, and a normal shutdown cancels the worker cleanly. Restarting
Ktor resumes from the rows still missing; it does not restart the corpus from
zero.

Ktor readiness verifies PostgreSQL and the exact embedding-provider contract but
does not wait for the corpus backfill. This keeps lexical search and connector
operations available during a long rebuild. `/health/ready` and
principal-facing bootstrap data expose only the non-sensitive phase as
`proseEmbeddingState`; they do not disclose global corpus counts or failure
details. Phases are `starting`, `running`, `waiting_retry`, `activating`,
`complete`, and `stopped`. Use the operator-only database view below for exact
progress. Until `complete`, the configured prose-semantic channel returns no
mixed-generation results and adds a rebuilding warning; lexical retrieval
remains available.

Inspect rollout progress without changing state:

```sql
SELECT generation_id, corpus, status, eligible_chunks, embedded_chunks, missing_chunks, ready
FROM embedding_generation_coverage
ORDER BY corpus, generation_id;
```

Do not activate a partially covered model. The automatic runner invokes the same
database function shown below. `try_activate_embedding_generation` takes
write-conflicting locks, repeats the coverage check, and returns `false` until it
can atomically retire the old corpus generation and activate the new one:

```sql
SELECT try_activate_embedding_generation(
  'ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:prose:768'
);
```

Use `activate_embedding_generation` only when an incomplete rollout should be an operator error. Prose and code activate independently. Never update `embedding_generations.status` directly.

Code rebuilding is connector-driven rather than a Ktor corpus backfill. Queue a
normal sync for every repository source after the upgrade; the changed pinned
model/generation contract invalidates CocoIndex's incremental embedding state and
recomputes all code chunks for that source:

```sh
curl --request POST http://localhost:8080/api/sources/REPOSITORY_SOURCE_ID/sync \
  --header 'X-Knowledge-Principal: operator-id' \
  --header 'X-Knowledge-Roles: knowledge-admin'
```

Poll each returned run to `succeeded`, then use
`embedding_generation_coverage` to confirm the code generation covers the total
stable corpus. Source promotion writes only to the Granite shadow generation;
the last promotion that closes total coverage atomically activates it. Until
then, lexical code retrieval remains available and code-semantic search reports
degraded coverage.

A rollback uses the same activation function and succeeds only when the target
generation still covers every current chunk. The migration retains the legacy
storage rather than mixing Granite vectors into it, but new or changed evidence
can make its coverage incomplete:

```sql
SELECT try_activate_embedding_generation(
  'legacy-prose-untracked@legacy-unpinned:prose:3072'
);
SELECT try_activate_embedding_generation(
  'sentence-transformers/all-MiniLM-L6-v2@legacy-unpinned:code:384'
);
```

If either call returns `false`, do not force status changes. Restore/rebuild the
target generation's complete coverage first. After changing an active
generation, restart or reconfigure every application/sidecar instance to use a
matching query model before serving semantic requests; activation alone does not
change an already running model process.

## Answer synthesis, Slack distillation, and AI provider behavior

The system is fully runnable without external AI variables: the pinned Granite
runtime handles embeddings locally, reranking falls back to heuristics, answers
are extractive, and Slack thread projections use deterministic extraction unless
Copilot CLI inference is enabled. If the optional OpenAI-compatible
chat/reranking endpoint becomes unavailable after it has been configured:

- model reranking falls back to heuristic scores;
- model answer synthesis falls back to extractive synthesis when Copilot CLI synthesis is disabled; enabled Copilot synthesis is independent of this endpoint;
- these fallbacks appear as answer/search warnings.

The optional chat endpoint never receives ingestion embeddings. A local Granite
service failure is a different condition: new prose ingestion/backfill cannot
commit its missing vectors, and prose/code semantic channels report degraded
coverage while lexical retrieval remains available. Restarting the service and
backend resumes the shadow prose backfill from persisted rows.

When enabled, the Copilot CLI supplies answer synthesis and structured Slack
thread distillation. Startup rejects a simultaneously configured
OpenAI-compatible chat provider, so reranking remains heuristic and Copilot is
the only remote inference path. Granite embedding is independent and remains
local. Ask and Page creation share the answer-synthesis path.

For each synthesis, the backend writes the permission-filtered question and expanded evidence to the CLI's standard input. The bounded invocation runs from a private empty temporary directory, requests the configured model and reasoning effort, and disables CLI tools, custom instructions, built-in MCP, remote export, and auto-update. Although the executable runs locally, it calls remote GitHub Copilot inference, and the CLI retains session data locally under the backend OS user's Copilot account. The normal citation validator rejects unsupported output, and a CLI failure, timeout, overlap with an active completion, or invalid citation output falls back to deterministic extractive synthesis with a warning. Cancellation and timeout terminate the process tree with bounded cleanup.

For Slack distillation, the same CLI receives a bounded thread from the one explicitly allowlisted channel and must return only the validated question, summary, resolution, systems, and code-reference schema. The canonical transcript remains the lexical and cited source; only the structured projection and qualifying consecutive-author bursts enter prose-semantic indexing. Invalid output, timeout, or CLI unavailability selects the deterministic extractive distiller and records a content-free run warning. This disclosure happens during source synchronization, not during a later user's Ask request, so approve the Copilot account's remote data handling for every selected channel before the first real sync.

## Build and package

Run all JVM/web tests and build artifacts:

```sh
npm test
npm run indexer:test
npm run build
```

Build the standalone Ktor jar explicitly:

```sh
./gradlew :backend:buildFatJar
```

The configured artifact is `backend/build/libs/knowledge-base.jar`. Build the web UI before launching it so Ktor can serve `apps/web/dist`; when the process working directory differs from the repository root, set `KNOWLEDGE_WEB_DIST` to the absolute dist directory.

```sh
java -jar backend/build/libs/knowledge-base.jar
```

Production deployments should run Ktor, PostgreSQL, and the CocoIndex service on a private network and put only the authenticated web/API ingress in front of users. Until distributed sync coordination exists, keep one active Ktor scheduler for source mutations and sync work.

## Backup and reset

The source systems remain canonical, so documents and chunks can be rebuilt. Answers, Pages, feedback, project/source configuration, ACLs, connector checkpoints, audit events, and sync-run history are local state and require PostgreSQL backups if they must survive a loss. Restoring a Page does not restore access to its citations; every open still applies current authorization and may return a redacted insufficient-evidence view.

For a local logical backup:

```sh
docker compose exec -T postgres pg_dump -U knowledge -d knowledge --format=custom > knowledge.dump
```

Test restores into a separate database/container. Do not treat a successful backup command as proof until a restore has been verified.

To destroy the disposable local database, first stop Ktor and both CocoIndex entry points, then remove the PostgreSQL volume:

```sh
docker compose down --volumes
```

This permanently deletes the Compose volume, but it does not remove the separately configured `COCOINDEX_DB`. Delete exactly that configured local state path as part of the same stopped reset; never reset PostgreSQL or CocoIndex state independently. Restart PostgreSQL and Ktor to recreate the schema, then register sources again. Backups and restores must likewise treat PostgreSQL and `COCOINDEX_DB` as one coupled indexing-state generation.

## Current observability boundary

Ktor emits request logs and exposes liveness/readiness. The non-sensitive prose
backfill phase is visible in readiness/bootstrap data; exact global generation
coverage remains an operator database query. Search and answer responses carry
degraded-channel warnings, and source views carry the latest generic error plus
safe failure classification. Classified API and MCP calls receive a request ID
and produce content-free operational audit events; PostgreSQL mode stores them
in `audit_events`. Persisted sync runs provide per-run status, timestamps,
completion counts, warnings, generic errors, and safe stage/code fields, but
there is no aggregate metrics endpoint or exporter. Tracing, dashboards,
alerting, upstream-wide request pacing, run-level automatic retries/schedules,
audit export/retention, and automated evidence retention are not yet wired.
Confluence and Jira perform bounded transient HTTP retries within the current
run. Add the broader facilities before a shared production rollout, following
[Security](SECURITY.md).

Failed synchronization logs expose only an opaque run identifier, the exception class, a bounded code-ownership stage such as `cocoindex_process` or `repository_connector`, and a validated content-free failure code. For CocoIndex worker exits, the failure code is only the deepest bounded Python exception class emitted by the controlled CLI boundary. Exception messages, causes, source identifiers, filesystem paths, filenames, connector payloads, stderr, and source content are deliberately excluded. A worker launch failure is classified separately as `CocoIndexLaunchException`, so operators can repair process configuration without weakening that privacy boundary.

## Current operational caveats

- Source work is queued in one Ktor process. PostgreSQL persists run state, not resumable job payloads; interrupted work is failed on restart.
- Same-source exclusion is process-local. Multiple active schedulers can overlap and are unsupported until distributed leasing is added.
- There is no built-in periodic schedule or failed-run replay. Confluence and Jira bounded transient HTTP retries occur only inside the current run; external callers must authenticate, poll terminal state, and decide any run-level retry policy.
- Connector creation still performs request validation and bounded Slack/Confluence/Jira discovery before returning `202`; only ingestion is background, so slow upstream discovery can delay the creation response.
- Sync counts are completion fields, not live counters. Zero on a non-succeeded run does not prove that no upstream or staging work occurred.
- Evidence publication commits before the connector checkpoint advances. If checkpoint persistence fails, a run can be marked failed after evidence was published; the deterministic next run replays and converges rather than treating the failed status as proof that nothing changed.
- PostgreSQL sync-run history has no automatic pruning or retention policy; size and archive it as operational data.
- The CocoIndex CLI requires direct PostgreSQL access and local access to the canonical repository path. The HTTP service serves embeddings and semantic search only—never indexing—and must remain private and token-protected outside loopback.
- PostgreSQL mode is required for code indexing, durable sync history, durable answers/Pages/checkpoints, and durable audit events. Memory mode loses all state on restart; repository sources index Markdown but do not delegate code indexing, while external connector evidence and checkpoints remain ephemeral.
- Slack, Confluence, and Jira are inert until exact channel/space/project, secret-reference, host, identity, Knowledge project, and source-reader mappings are configured. Slack currently performs bounded pull/full reconciliation and is not a Socket Mode or real-time integration. Restricted Confluence pages, Jira issues, and Jira comments fail closed; broader upstream membership translation is not automatic.
- External inference is optional. The OpenAI-compatible provider receives only permission-filtered candidates/evidence for configured reranking or synthesis; Granite embeddings stay local. The demo-only Copilot CLI sends the permission-filtered question/evidence for synthesis and, during Slack synchronization, bounded content from the explicit channel allowlist for search-only distillation. It must not be used as a shared or production integration.
- Per-run status/history and request logs are not production monitoring. Aggregate metrics, tracing, alerting, rate limiting, audit retention/export, and restore automation remain operator work.
