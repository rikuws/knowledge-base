# Connector contracts

## Common contract

A connector is a read-only adapter from one upstream system into normalized evidence. One connector instance can discover several logical sources—for example, one source per Slack channel, Confluence space, or Jira project.

`SourceConnector` has two suspend functions:

- `discoverSources()` returns stable source descriptors, project membership, location, and non-secret metadata;
- `ingest(source, checkpoint)` returns a `ConnectorBatch` relative to the last committed connector-owned checkpoint.

A batch contains changed documents only, explicit tombstones, the complete next checkpoint, and optional delegated-index receipts. Document IDs and content hashes must be deterministic. The coordinator commits the batch before saving the new checkpoint; a failed commit therefore replays safely.

Connector output is untrusted data. It may supply content and metadata, but it cannot widen its configured project scope or bypass ACLs. Credentials stay behind `SecretProvider`; connector configuration stores only secret references such as `SLACK_BOT_TOKEN`, never token values.

Source creation and access changes are configuration-management operations. In a shared deployment they require the trusted `knowledge-admin` role before the request body is decoded or any filesystem, network, or secret work begins. The synthetic `local-user` has the same ability only while `KNOWLEDGE_REQUIRE_PRINCIPAL=false`, so the local quickstart remains usable.

New sources are private by default. Every repository, Slack, Confluence, and Jira creation request accepts an optional bounded reader object:

```json
{
  "access": {
    "users": ["user-123"],
    "groups": ["engineering"],
    "roles": ["support-reader"],
    "services": ["answer-bot"]
  }
}
```

Treat the reader object as required operating input even though an empty object is accepted. The installing user or service retains explicit `READ` and `MANAGE` entries; `knowledge-admin` receives `MANAGE` only. `POST /api/sources/{id}/access` accepts the same object and replaces the discretionary read grants, making both sharing and revocation possible without direct database edits. It preserves non-administrator manager reads, all manager grants, and existing denies; deny precedence is unchanged. Administrators receive evidence access only when explicitly included among the requested readers. There is deliberately no `everyone` request field.

These IDs are only exact authorization subjects supplied by the trusted identity gateway. The backend does not currently query Slack, Confluence, or Jira memberships or translate upstream ACLs automatically. Operators must map identity-provider user, group, role, and service IDs to source access deliberately.

External connector packages can implement `SourceConnectorProvider` and be discovered with Java `ServiceLoader`. The running application must still explicitly load the provider and expose its lifecycle through an approved admin/API flow.

## Sync-run contract

Connector creation routes and `POST /api/sources/{id}/sync` return `202 Accepted` with a source and a run. The initial run is normally `queued`; `startedAt` remains null until execution begins and `finishedAt` remains null until a terminal state. If that source already has a queued or running run in the same process, the request coalesces onto that run instead of persisting duplicate work. Work is not complete merely because the HTTP request succeeded. Poll `GET /api/sync-runs/{runId}` until `status` is `succeeded`, `failed`, or `cancelled`, or inspect `GET /api/sources/{sourceId}/sync-runs?limit=25`. Status and history reads require source `MANAGE` access.

Only a succeeded run's `documentsSeen`, `chunksWritten`, and `warnings` are completion metrics. `documentsSeen` is the ingestion report's discovered evidence count, including delegated code documents. `chunksWritten` is the report's committed prose chunks plus promoted code chunks. Queued and running runs expose zero counts because no final report exists; failed and cancelled runs do not claim partial counts. `error` remains generic. Failed runs may also expose validated, content-free `failureStage` and `failureCode` values; source views retain the latest classification as `lastErrorStage` and `lastErrorCode`. These fields never contain an endpoint, source identifier, credential reference, upstream body, or exception message.

PostgreSQL stores run history. Memory mode stores it only for the process lifetime. A restart changes interrupted queued/running rows to `failed` and does not resume their work. Scheduling is process-local and not a distributed durable queue; see [Operations](OPERATIONS.md) before running more than one backend instance.

## Local repository

Repository sources are wired end to end. Create one with `POST /api/sources/repository`; this queues its initial run. Queue later incremental runs with `POST /api/sources/{id}/sync`.

The request root is canonicalized with `toRealPath()` and must be inside one of the roots in `KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS`. Filesystem root itself is rejected as an allowed boundary. The connector skips symbolic links, common dependency/build directories, maps, minified JavaScript, non-UTF-8 files, binary files, and Markdown files larger than 2 MiB.

Markdown traversal is descriptor-relative and requires the JVM provider to implement `SecureDirectoryStream`. JDK 25 supports that contract through the default macOS and Linux filesystem providers. An unsupported custom provider never falls back to path-based reads: the run preserves its prior Markdown checkpoint, emits a warning, marks that portion as a partial snapshot, and continues CocoIndex code staging.

The repository namespace is an administrative source boundary: accounts that can replace files inside it are trusted to publish source evidence. Run production syncs against a read-only checkout or with a dedicated checkout owner. Descriptor-relative no-follow opens and pre/post identity checks protect against symlink traversal and ordinary concurrent replacement, while downstream code continues to treat every imported byte as untrusted content.

Markdown discovery is bounded independently of CocoIndex. By default it examines at most 250,000 directory entries across 100,000 directories and 128 nested levels, and accepts at most 100,000 matching files totaling 1 GiB. Configuration is hard-capped at 2,000,000 entries, 1,000,000 directories, 512 levels, 1,000,000 files, and 16 GiB. Matching files larger than the 2 MiB per-file default are skipped, but still count toward the file and aggregate-byte limits. Any repository-wide bound breach fails the Markdown snapshot and preserves the previous checkpoint; it never publishes a silently truncated replacement.

Repository work is divided by content type:

- Kotlin discovers and incrementally imports `.md`, `.markdown`, and `.mdx` documents;
- Kotlin sends every connector's contextualized prose chunks to the dedicated private Granite embedding provider and validates its immutable generation identity;
- CocoIndex owns code discovery, language detection, syntax-aware chunking, Granite embeddings, incremental reconciliation, and deletion propagation;
- both paths use the same source and project IDs in PostgreSQL;
- the worker writes only deterministic per-source staging targets, while Kotlin owns validation and publication to stable reader tables.

The backend invokes the bounded CocoIndex CLI with a JSON request on standard input. `POSTGRES_URL` is inherited from the backend environment and is not copied into the request or process arguments. CocoIndex keeps incremental LMDB state at `COCOINDEX_DB`; the supplied local example uses the ignored, workspace-writable `indexer/.cocoindex/` directory, while production should place it on persistent storage. If the variable is absent, CocoIndex falls back under `$XDG_STATE_HOME` or the user home, which may be unavailable to a workspace-only process. The default command is `knowledge-code-indexer sync`; the supplied `.env.example` points it at the repository-local virtual environment.

Default code globs cover common C/C++, C#, Go, Java, JavaScript/TypeScript, Kotlin, Python, Ruby, Rust, Scala, shell, SQL, Swift, web, and configuration formats. Monorepository traversal prunes dependency, build, coverage, and vendor directories before descent and excludes generated npm/pnpm lockfiles. Custom `codeAllowGlobs` and `codeDenyGlobs` can be provided when registering a repository; mandatory safety and generated-content exclusions are still applied, and each effective list is limited to 128 relative patterns of at most 512 characters. These settings affect only CocoIndex code discovery; Markdown remains owned by the Kotlin prose path and is always excluded from code indexing.

CocoIndex discovery accepts at most 100,000 matching files and 1 GiB of matching source content by default, with hard request-contract ceilings of 1,000,000 files and 16 GiB. An individual matching file may be at most 2 MiB by default and never more than 16 MiB. Larger matching files are skipped without being opened, and the receipt carries only `oversized_code_files_skipped:<count>`—never a filename, path, size, or excerpt. Skipped matches still count toward the repository-wide file and aggregate-byte bounds. Traversal also accepts at most 100,000 directories, 128 nested levels, and 250,000 visited directory entries by default, with hard ceilings of 1,000,000 directories, 512 levels, and 2,000,000 visited entries. The visited-entry limit includes nonmatching files, excluded directory entries, and symbolic links, so a wide irrelevant tree cannot create unbounded work. The worker walks depth-first, opens child directories lazily, and keeps descriptors only for the active path. Any repository-wide file, byte, directory, depth, or visited-entry breach still fails the delegated sync rather than publishing a truncated bounded corpus.

In memory mode, repository code delegation is disabled and only Markdown is imported.

## CocoIndex worker

The Python worker has two entry modes:

- `knowledge-code-indexer sync` reads exactly one `IndexRequest` from standard input, reconciles staging targets, discards nested library progress output, writes exactly one `IndexResult` receipt to standard output, and exits;
- `knowledge-code-indexer serve` exposes only internal `GET /health`, `POST /v1/embeddings`, and `POST /v1/search` endpoints on `127.0.0.1:8091` by default. It does not accept indexing requests.

Each source gets CocoIndex-managed chunk and full-document staging targets named from a hash of its source ID. Repository traversal and reads reject every symlink component. The flow detects source language and configures CocoIndex `RecursiveSplitter` with chunk size 1,200, minimum size 250, and overlap 250. It embeds chunks with `ibm-granite/granite-embedding-311m-multilingual-r2` pinned to commit `44399559930365213510b1ee2eb15ded83374f0e`, applies the `document` role contract, truncates the native 768-dimensional output to 384 dimensions, normalizes it after truncation, and fingerprints the exact staged revision.

If CocoIndex's local lifecycle state is relocated while its deterministic PostgreSQL staging pair remains—or PostgreSQL loses the pair while local state remains—a typed duplicate-table or missing-table failure triggers one source-scoped app/staging reset and complete rebuild. PostgreSQL advisory locking serializes same-source worker processes across backend instances during this operation. Reader-facing tables are not part of that recovery boundary. Recovery is attempted once; a repeated collision becomes `StagingRecoveryExhaustedError`, while untyped or unrelated database failures are never treated as permission to drop tables.

Kotlin, not Python, publishes that revision. Inside the ingestion transaction it locks both staging targets, verifies their deterministic names, safe paths, document hashes, row counts, embedding model, pinned revision, generation, role, input contract, width, tombstone count, and revision fingerprint, then replaces the source's stable `documents`, `code_chunks`, and generation-scoped code-vector projection. A validation or transaction failure leaves the previous reader-facing revision intact, and the connector checkpoint does not advance.

The code generation is
`ibm-granite/granite-embedding-311m-multilingual-r2@44399559930365213510b1ee2eb15ded83374f0e:code:384`.
It is intentionally separate from the 768-dimensional prose generation even
though both use one downloaded model artifact. Model revision, width, role, and
the `granite-retrieval-document-v1` input contract are all compatibility keys;
changing any of them requires a new schema generation and complete code reindex.

After enabling this generation in an existing installation, queue a full sync
for every repository source. Source-specific promotion may proceed incrementally,
but code semantic retrieval does not activate the new generation until its
coverage includes every current stable code chunk. Lexical code retrieval remains
available, and the legacy storage remains for a coverage-checked application rollback,
during the rebuild.

Kotlin sends the search sidecar only a non-empty list of source IDs already readable by the request principal. Returned chunk IDs are then resolved again through the permission-aware repository before ranking. The embedding endpoint accepts bounded document/query batches and returns a declared model, revision, generation, dimensions, and input contract that Kotlin validates before accepting any vector. Validation failures never echo content. Loopback development may omit a token; non-loopback embedding/search serving and non-loopback Kotlin clients require the shared bearer token, HTTPS at the Kotlin boundary, and private network placement.

## Slack

The Slack connector follows the thread-first separation described in [Cerebras's knowledge-base write-up](https://www.cerebras.ai/blog/how-we-built-our-knowledge-base), while retaining this repository's stricter source, ACL, citation, and checkpoint boundaries. `POST /api/sources/slack` accepts a workspace identity, one to 100 explicit channel IDs, project IDs, an optional workspace URL, the reader mapping, and the name of an environment variable containing a bot token. The credential value never enters the request or database. Discovery must resolve every requested channel before any source is created. One channel becomes one independently permissioned Knowledge Base source and receives its own queued initial run.

Use a dedicated internal Slack app and its bot token, not a personal user token. Invite the bot only to the explicitly selected channels. The connector accepts non-archived public or private channels only when the bot is a member; shared and externally shared Slack Connect channels are rejected. An empty or implicit workspace-wide allowlist is rejected. A minimal read-only installation normally needs `channels:read`, `channels:history`, `groups:read`, `groups:history`, and `reactions:read`; it does not need posting, direct-message, or file scopes. The backend preserves stable author IDs and does not require profile lookup for evidence identity.

The current demo transport is deliberately pull-based and performs a bounded full reconciliation on every run. It does **not** open a Socket Mode connection or subscribe to Events API deliveries. Each run:

1. verifies with `auth.test` that the resolved credential is a bot (not a personal user token) in the configured workspace;
2. pages the complete current history of the one allowlisted channel;
3. deduplicates history deliveries and resolves their stable root timestamps;
4. uses the history snapshot for an unthreaded root or refetches the complete current thread, including its root;
5. rejects cross-channel, cross-thread, malformed, or over-limit responses rather than publishing a partial snapshot;
6. upserts changed thread and high-signal burst documents and tombstones records no longer present;
7. advances the complete checkpoint only after the evidence batch commits.

Full reconciliation is more expensive than an event stream, but it lets edits, deleted messages, removed threads, and changed reactions converge without pretending the Web API history cursor is a complete deletion log. Pagination, thread/message size, retry count, request deadlines, and `Retry-After` delays are bounded. `SlackApiTransport` uses `auth.test`, `conversations.list`, `conversations.info`, `conversations.history`, and `conversations.replies` behind an `HttpAuthorizationProvider`; the per-sync `conversations.info` check prevents stale onboarding metadata from bypassing current membership or Slack Connect flags. Rate limits and transient server failures receive bounded retries, while authentication, authorization, invalid bodies, and boundary violations fail closed.

Slack evidence has two deliberately separate representations:

- the stable raw Markdown thread transcript remains the current source evidence, citation target, and lexical-search input; it is not embedded;
- a bounded structured projection—question, summary, resolution, systems, and code references—is embedded for semantic discovery, together with consecutive-author bursts that clear a weighted threshold combining corpus rarity (IDF at least 4.0), a 200-character length signal, and reaction support.

The projection and burst selection are search aids, not a second Slack authoring system. Every derived projection carries a validated same-document raw-chunk anchor. Semantic search scores the projection vector, then returns and fuses the raw anchor; projections are excluded from lexical search, direct evidence hydration, neighbor expansion, answer context, and citations. They cannot widen source ACLs, replace the raw transcript, or become uncited model claims. When the loopback Copilot demo is enabled, its sanctioned `gpt-5.5`/`xhigh` CLI performs the structured distillation; otherwise, or when that invocation fails validation, a deterministic extractive distiller is used and the run records a content-free fallback warning. A transient Copilot fallback remains retryable on the next sync even when the raw thread did not change; once a validated projection succeeds, unchanged threads are not sent again. Startup rejects combining Copilot demo mode with the generic hosted chat provider.

Production parity with the Cerebras event architecture is a follow-on change, not a hidden demo capability. The intended design is a durable Socket Mode inbox that stores each bounded envelope before acknowledgement, deduplicates the stable event ID, maps message and reaction events to a root timestamp, coalesces repeated work, and refetches the whole current thread before publication. That design will require a separately managed app-level token and explicit Events API subscriptions. Until the durable inbox exists, do not configure an app-level token and do not describe the connector as real-time.

The bot-token reference must appear in `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES`. Slack Web API traffic is restricted to exact hosts in `KNOWLEDGE_ALLOWED_SLACK_API_HOSTS` (only `slack.com` by default). If `workspaceBaseUrl` is supplied, its exact host must also appear in `KNOWLEDGE_ALLOWED_SLACK_WORKSPACE_HOSTS`; that list is empty by default. The same checks run again from persisted metadata before every synchronization. Map upstream memberships to trusted request principals/groups at the identity boundary and review the route's creator-managed ACLs before sharing a source.

## Confluence

The Confluence normalization connector and Atlassian HTTP transport are wired through `POST /api/sources/confluence`. The request supplies a site identity and HTTPS base URL, one to 100 explicit space keys, project IDs, the reader mapping, and environment-variable names for the username and API token. Discovery must return every selected space before any source is created; each space becomes a separately permissioned source and receives its own queued initial run.

The connector models one non-archived space as one source and enforces a reviewed space-key allowlist. Managed sources always combine the mandatory space boundary with `type = page`; the connector also rechecks the returned content type so an upstream anomaly cannot publish attachments, comments, folders, whiteboards, or other non-page objects as wiki evidence. It fetches a full current page snapshot, keeps the latest version of each content ID, and compares content hashes with its checkpoint. Blank-body pages are not evidence and do not enter the checkpoint. Missing, newly blank, or previously misclassified records become tombstones on the next successful synchronization.

Normalized documents preserve page ID, title, body representation, web URL, version number/time/author/message, labels, content type, and space metadata. HTML/storage, Markdown, and plain representations retain their MIME type for downstream processing. Source and workspace document totals therefore count only active, searchable Confluence pages rather than metadata-only upstream objects.

The transport contract is deliberately small:

- paginated `listSpaces`;
- paginated `searchContent(cql, cursor, limit)`;
- `hasReadRestrictions(contentId)` for each returned page and ancestor.

Authentication belongs in the transport. The built-in route resolves username and API token through `BasicSecretAuthorization`; OAuth or a managed connector can implement the same boundary. The transport enforces HTTPS (with an exact loopback-only HTTP test exception), bounded pagination, and source ACL mapping without storing credentials in `sources.config`.

Every Confluence request has bounded connect, request, and socket deadlines. Rate limits, transient 5xx responses, timeouts, and transport failures receive at most three retries with capped exponential backoff. `Retry-After` accepts either bounded delta-seconds or an HTTP date and is capped at 60 seconds. Authentication, authorization, redirects, other client failures, and invalid response bodies fail immediately. Failed response bodies are discarded without being read into logs or persisted diagnostics.

Both credential-reference names must appear in `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES`, and the exact base-URL host must appear in `KNOWLEDGE_ALLOWED_CONFLUENCE_HOSTS`. The Confluence host allowlist is empty by default, so onboarding remains disabled until an operator configures it. Allowlist rejection is generic and occurs before secret resolution; persisted metadata is revalidated before later synchronizations.

Confluence's v1 CQL endpoint silently limits expanded body results to 50 items, so the transport never requests more than 50 per page. A result attributed to any space other than the configured source boundary fails the entire snapshot before restriction checks, checkpoint calculation, or tombstone publication. Every returned page and its ancestor chain is checked for read restrictions before publication. Restricted pages are omitted with a content-free aggregate warning and become tombstones if a previously indexed page becomes restricted. A failed or indeterminate restriction lookup fails the snapshot before it can advance the checkpoint.

## Jira

The Jira Cloud connector and HTTP transport are wired through `POST /api/sources/jira`. The request supplies a site identity and HTTPS base URL, one to 100 explicit project keys, Knowledge project IDs, the reader mapping, and environment-variable names for the username and API token:

```json
{
  "siteId": "acme",
  "siteName": "Acme",
  "baseUrl": "https://acme.atlassian.net",
  "projectKeys": ["ENG", "OPS"],
  "usernameSecretReference": "ATLASSIAN_EMAIL",
  "apiTokenSecretReference": "ATLASSIAN_API_TOKEN",
  "projectIds": ["all-knowledge"],
  "access": { "groups": ["engineering"] }
}
```

Discovery must return every selected project before any source is created. Each Jira project becomes a separately permissioned source. Source identity uses Jira's immutable numeric project ID (`jira:{siteId}:project:{projectId}`); the mutable project key remains metadata and is refreshed on later synchronization. Issue documents likewise use immutable issue IDs while retaining the human-readable issue key and canonical `/browse/{key}` URL.

The transport uses paginated `GET /rest/api/3/project/search`, current enhanced `POST /rest/api/3/search/jql`, and paginated issue-comment reads. Connector-owned JQL always includes the selected project boundary; callers cannot supply free-form JQL through the management route. A complete successful project scan normalizes standard issue fields and Atlassian Document Format content into deterministic Markdown, refetches the complete visible comment set, compares hashes with the committed checkpoint, and emits tombstones for issues no longer in the source. The enhanced-search `nextPageToken` is temporary traversal state and is never used as the durable checkpoint. Every request has bounded connect, request, and socket deadlines. Rate limits, all transient 5xx responses, timeouts, and transport failures receive at most three retries with capped exponential backoff; bounded `Retry-After` delta-seconds and HTTP dates are honored up to 60 seconds. Authentication, authorization, redirects, other client failures, and invalid response bodies fail immediately. Failed sync runs are not replayed automatically.

Jira issue security and comment visibility do not map safely to one source ACL. Issues carrying an issue-security level, comments carrying a visibility restriction, and Jira Service Management internal comments (`jsdPublic: false`) are therefore excluded. The connector reports only bounded aggregate skip counts, never restricted IDs, keys, titles, authors, or excerpts. Search warnings and failed page requests fail the scan, so neither evidence nor the checkpoint advances and no partial-snapshot tombstones are published.

Authentication belongs in the transport. The built-in operator-managed route uses `BasicSecretAuthorization` with username/email and API-token references; credential values never enter the request or `sources.config`. A public multi-user Atlassian installation should replace this transport boundary with OAuth 2.0 (3LO) and an opaque managed credential reference rather than asking users to provision API tokens.

Both credential-reference names must appear in `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES`, and the exact base-URL host must appear in `KNOWLEDGE_ALLOWED_JIRA_HOSTS`. The Jira host allowlist is empty by default. The same generic validation runs before initial discovery and again from persisted non-secret metadata before every later synchronization.

## Activation checklist

Before making any new connector available:

1. choose a stable logical-source boundary and project mapping;
2. define the upstream-to-local principal/group mapping;
3. assign the explicit user, group, role, and service readers before the first batch;
4. keep all tokens in environment or a secret manager behind `SecretProvider`;
5. bound discovery, pagination, size, and retry behavior;
6. test edits, deletions, duplicate deliveries, checkpoint replay, and permission changes;
7. expose a narrow source-management route and operator-visible sync failure;
8. verify that search, Ask, citations, and MCP all return the same authorized evidence.
