# Knowledge Base

An internal, permission-aware knowledge retrieval system for code, authored documents, and conversations. Source material remains in its system of record; this service keeps normalized evidence, searchable chunks, source metadata, permissions, citations, and owner-scoped saved Pages in PostgreSQL.

The product has three runtime components:

- a Kotlin 2.3/Ktor control plane and retrieval API under `backend/`;
- the React 19/Vite interface under `apps/web/`;
- a Python 3.11+ worker under `indexer/`: a one-shot CocoIndex CLI stages incremental, syntax-aware code indexes, while a private host-native service runs the shared local Granite embedding model and semantic code search.

PostgreSQL with pgvector is the durable store. A no-secret memory mode is available for backend and UI development, but it is ephemeral and intentionally skips code indexing.

## How answers are produced

The backend filters evidence by the request principal before it can enter retrieval. It then runs lexical and semantic channels, combines their ranked lists with reciprocal-rank fusion (`k = 60`), adds authority and recency signals, reranks, removes near-duplicates, expands neighboring chunks, and synthesizes an answer with source citations. If the accessible evidence is weak, it returns an explicit insufficient-evidence answer.

Ask and Page requests can select `brief`, `balanced`, `detailed`, or `page` answer detail. The `page` mode produces a wiki-style Markdown body with an introduction and titled sections. The selection changes final-answer composition and output allowance only; it does not reduce retrieval, model reasoning effort, permission checks, citation validation, or evidence sufficiency requirements. Ask defaults to `balanced`; Page creation defaults to `page`.

In durable PostgreSQL mode, prose and code are embedded locally with the pinned `ibm-granite/granite-embedding-311m-multilingual-r2` artifact at revision `44399559930365213510b1ee2eb15ded83374f0e`. Prose uses the native 768-dimensional output; code uses a normalized 384-dimensional Matryoshka projection in a separate vector generation. The model artifact is downloaded once into the local Hugging Face cache, then evidence and queries stay on the host. Memory mode keeps its deterministic embedding fallback. An optional OpenAI-compatible endpoint supplies chat and reranking only; it never replaces the Granite embedding boundary.

For a loopback, single-user demo only, `KNOWLEDGE_COPILOT_CLI_ENABLED=true` routes answer synthesis and Slack thread distillation through the authenticated `copilot` executable using `gpt-5.5` with `xhigh` reasoning by default. The executable is local, but inference is remote GitHub Copilot inference: permission-filtered Ask evidence and bounded threads from explicitly allowlisted Slack channels leave the machine, and the CLI retains session data locally under the backend OS user's Copilot account. Raw Slack transcripts remain the lexical/cited truth; only validated structured distillations and high-signal author bursts are embedded. Granite embeddings remain local, citation validation and deterministic fallbacks still apply, and reranking stays heuristic. Startup rejects combining this mode with a configured generic hosted chat provider. This is not a production API integration.

A Page is a durable presentation of one sufficiently supported cited answer. Creating one runs the same permission-aware retrieval and synthesis pipeline as Ask, then saves the result for its owner to reopen without regenerating it. Pages never enter the document or chunk indexes, never become authoritative evidence, and are never retrieved recursively as support for later answers. Every open rechecks the owner's current access to all cited evidence.

## Local quickstart

Prerequisites:

- JDK 25;
- an even-numbered Node.js release (20, 22, or 24+) and npm;
- Python 3.11 or newer;
- Docker with Compose.

Create local configuration, set `KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS` to the parent directory of repositories the service may read, and set `KNOWLEDGE_INDEXER_DIRECTORY` to this checkout's absolute `indexer/` directory:

```sh
cp .env.example .env
chmod 600 .env
npm run web:setup
npm run indexer:setup
npm run db:up
```

Start the complete durable development stack with one command:

```sh
npm run dev
```

The development launcher reads `.env` as data without evaluating shell syntax;
values already exported in the invoking shell take precedence. It starts or
reuses the Compose PostgreSQL container, starts the Granite/CocoIndex service,
Ktor, and Vite, then waits for the pinned embedding model and Ktor readiness and
verifies a real authenticated semantic code search against PostgreSQL before
reporting the stack ready. The first start can take longer while the roughly
311-million-parameter model is downloaded and initialized. If any application
process exits, or you press Ctrl-C, it stops the other application processes as
well. PostgreSQL remains running so local data is preserved.
On macOS and Linux, startup rejects a `.env` file owned by another user or
readable by the group or world.

To use the demo inference path, install and authenticate the sanctioned Copilot CLI as the same OS user that runs the backend, then set `KNOWLEDGE_COPILOT_CLI_ENABLED=true` in the local `.env`. Retain `KNOWLEDGE_BIND_HOST=127.0.0.1`, `KNOWLEDGE_REQUIRE_PRINCIPAL=false`, and a blank `KNOWLEDGE_AI_API_KEY`; startup rejects any other bind, a configured generic hosted chat provider, and identity selection beyond an absent or exact `local-user` header. Do not use this CLI mode in a shared environment.

For component-level troubleshooting, export `.env` and run the processes in
separate shells:

```sh
set -a
. ./.env
set +a
npm run indexer:serve  # separate shell
npm run backend:dev    # separate shell
npm run web:dev        # separate shell
```

Open <http://localhost:5173>. Vite proxies `/api`, `/health`, and `/mcp` to Ktor on port 8080. PostgreSQL migrations run automatically when the backend starts.

Confirm readiness and the exact model revision/generations:

```sh
curl http://localhost:8080/health/live
curl http://localhost:8080/health/ready
curl http://127.0.0.1:8091/health
```

The backend readiness response checks the configured embedding service identity.
The private service health response reports its pinned model, revision, device,
dimensions, and prose/code generation IDs without exposing evidence text.

Register an allowed repository and queue its initial synchronization:

```sh
curl --request POST http://localhost:8080/api/sources/repository \
  --header 'Content-Type: application/json' \
  --header 'X-Knowledge-Principal: local-user' \
  --data '{"name":"Product repository","root":"/absolute/path/to/repository","projectIds":["all-knowledge"],"access":{"groups":["engineering"]}}'
```

The request returns `202 Accepted` after creating a persisted, initially `queued` sync run. Poll `GET /api/sync-runs/{id}` until its status is `succeeded`, `failed`, or `cancelled`; callers need `MANAGE` access to the run's source. `GET /api/sources/{id}/sync-runs` returns that source's persisted history in PostgreSQL mode.

The Kotlin connector imports authored Markdown. In PostgreSQL mode it invokes the bounded CocoIndex CLI for source-code discovery, syntax-aware splitting, incremental recomputation, and normalized 384-dimensional Granite code embeddings. The CLI writes only source-specific staging tables and returns a fingerprinted receipt that includes the exact model, revision, generation, width, role, and input contract. Kotlin validates the staged revision and atomically promotes it into the stable evidence tables with the rest of the ingestion commit.

After upgrading an existing database, prose is rebuilt into a shadow 768-dimensional generation in resumable batches while lexical retrieval remains available and legacy storage is retained for a coverage-checked rollback. The new prose generation becomes visible only after an atomic full-coverage activation. Repository sources need one full resynchronization to rebuild their code generation; code semantic search switches only after all current code chunks are covered. See [Operations](docs/OPERATIONS.md#embedding-generation-rollout) for progress, activation, and rollback commands.

Repository Markdown is read only through descriptor-relative `SecureDirectoryStream` traversal. JDK 25 provides this primitive through the default filesystem provider on both macOS and Linux, so native development on either platform imports Markdown safely. If a custom filesystem provider cannot supply the primitive, Markdown is skipped with an explicit sync warning and its prior checkpoint is preserved; CocoIndex code staging continues safely.

## Memory mode

For UI or retrieval development without Docker or Python:

```sh
KNOWLEDGE_STORAGE=memory npm run backend:dev
npm run web:dev
```

Memory mode starts with an empty default project and loses all state—including external connector evidence, checkpoints, and saved Pages—on restart. Repository sources import Markdown but do not delegate code indexing in this mode. The browser shows an honest empty offline state if it cannot reach the API; it does not load sample knowledge or invent answers.

## Interfaces

The web application uses the `/api` routes for projects, sources, explicit source ACLs, documents, search, cited answers, owner-scoped Pages, feedback, background synchronization, and sync-run polling. `POST /api/pages` creates a Page with `201 Created` only from sufficient accessible evidence; `GET /api/pages` and `GET /api/pages/{id}` list and open the caller's Pages. It never sends Ask or Page questions in a URL, and it does not fetch remote images embedded in untrusted Markdown. The `/mcp` JSON-RPC endpoint exposes four permission-aware primitives: `search`, `search_code`, `get_document`, and `who_knows`.

Slack channels, Confluence spaces, and Jira projects also have bounded source-creation routes. Their requests contain channel/space/project allowlists and environment-variable names only; the runtime resolves actual credentials lazily and never persists or returns them. Slack uses one independently permissioned source per allowlisted bot-member channel. Use a dedicated internal bot rather than a personal account; the current demo performs bounded pull/full reconciliation and does not connect Socket Mode. Jira issues and unrestricted comments remain in Jira and are normalized into cited evidence under one independently permissioned source per selected project. See [Connector contracts](docs/CONNECTORS.md) for the request shapes and activation boundaries.

## Documentation

- [Architecture](docs/ARCHITECTURE.md)
- [Connector contracts](docs/CONNECTORS.md)
- [Security model](docs/SECURITY.md)
- [Operations](docs/OPERATIONS.md)
- [Development](DEVELOPMENT.md)

## Verification

```sh
npm test
npm run indexer:test
npm run build
```

`npm test` runs the development-launcher, Kotlin, and web tests. The indexer has
its own virtual environment and test command because CocoIndex is the only
Python component.
