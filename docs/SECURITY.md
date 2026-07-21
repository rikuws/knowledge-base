# Security model

## Trust boundary

The backend enforces authorization but does not authenticate users. It trusts identity headers supplied by an upstream gateway:

- `X-Knowledge-Principal`: user ID;
- `X-Knowledge-Groups`: comma-separated expanded group IDs;
- `X-Knowledge-Roles`: comma-separated role IDs;
- `X-Knowledge-Service`: service identity for non-browser clients.

With `KNOWLEDGE_REQUIRE_PRINCIPAL=false`, a request without user or service identity becomes `local-user`. This is convenient for local development and unsafe for a shared deployment.

In production, set `KNOWLEDGE_REQUIRE_PRINCIPAL=true`, place Ktor behind an authenticated reverse proxy, block direct access to port 8080, strip all incoming identity headers, and set new headers only after verifying the caller. Requiring a header by itself does not stop spoofing. CORS is not authentication.

## Authorization

The access model supports users, groups, roles, services, and everyone. Policies contain `READ` or `MANAGE` allow/deny entries. A matching deny takes precedence for every request-derived principal, including `knowledge-admin`; when multiple source/document/chunk policies apply, all applicable policies must allow access. Role names carry no implicit repository read authority.

Authorization is applied at several boundaries:

- project-scoped document and evidence queries first verify that the project is readable and fail closed otherwise;
- repository implementations remove inaccessible sources, documents, and chunks before returning candidates;
- the hybrid retrieval engine checks the same policies before rank fusion;
- neighbor expansion checks every adjacent chunk before including it;
- the code sidecar receives only Kotlin-filtered source IDs, and Kotlin re-resolves every returned code chunk through the authorized repository;
- direct document reads, saved answers, Pages, feedback, API search, Ask, and MCP all receive the same request principal.

Projects are scopes, not a replacement for source/document protection. Keep the source ACL at least as restrictive as every project in which the source appears. New projects are readable/manageable by their creator. New sources are deny-by-default except for explicit installer grants, a `knowledge-admin` management grant, and the bounded readers supplied at creation. Source administrators can configure sources without receiving evidence `READ`; a source may explicitly grant that role `READ` like any other role when company policy requires it. A matching `MANAGE` denial still wins over the administration role.

Saved answers and Pages are owner-only. A Page record links a stable Page identity
to one of its owner's cited answers; it does not grant access to that answer or
its evidence. Administrators cannot list, open, or rate another principal's
saved answer or Page. Unknown, inaccessible, and cross-owner Page IDs must not
become an enumeration channel.

Creating a Page runs the normal permission-filtered Ask pipeline. An
insufficient-evidence answer returns `422 Unprocessable Entity` and creates no
Page. Page content is never indexed or passed back into retrieval, preventing a
generated claim from recursively becoming evidence.

On every saved-answer or Page read, the backend rechecks current access to every
cited document. If any supporting access was revoked, it fully redacts the
stored body and citation snapshots and returns an insufficient-evidence view.
Listing Pages exposes only records owned by the current principal and must not
rehydrate another owner's answer content.

Repository reconciliation, ingestion ownership checks, default-project initialization, and readiness use a separate process-local maintenance principal. Its capability is private, transient, omitted from serialization, and issued only inside the backend; copying or serializing the visible service identity removes the capability. No identity header, role, group, user ID, or service ID can manufacture maintenance access. The maintenance principal is for bounded control-plane work and must never be substituted for the caller in retrieval, answer synthesis, MCP, or model requests.

`POST /api/sources/{id}/access` is the supported share/revoke lifecycle. It replaces discretionary user, group, role, and service `READ` grants while preserving manager grants and denies. The application does not derive these subjects from Slack, Confluence, or Jira. A trusted identity gateway must supply stable IDs and expanded memberships, and operators must maintain the upstream-to-local mapping.

Every source-creation request also accepts the same bounded `access` object. Configure it explicitly at creation time; project membership does not confer source `READ`, and `knowledge-admin` confers source configuration authority rather than evidence access. Omitting readers leaves access with the installing user/service plus management-only administration, which is safe but usually not the intended team rollout.

Sync-run status and history are permission-bearing metadata. `GET /api/sync-runs/{id}` and `GET /api/sources/{id}/sync-runs` resolve the associated source and require `MANAGE`; unknown and inaccessible records are not exposed as a global operations feed. Failure classifications are restricted to validated low-cardinality stage/code identifiers. Raw exception messages, upstream bodies, endpoints, source IDs, credential references, and secrets never enter those fields.

## Connector and filesystem safety

Repository roots must resolve inside an explicit `KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS` boundary. The connector rejects filesystem root as an allowed boundary, canonicalizes paths, skips symbolic links, and uses allow/deny globs and file-size/encoding checks.

Connector batches cannot widen their configured project set. New connector integrations should create a deny-by-default source before ingesting the first document and map upstream groups to local principal IDs. Permission changes must be synchronized as deliberately as content changes; never make inaccessible content public merely because a connector cannot resolve its ACL.

The Slack, Confluence, and Jira contracts are read-only. Their transports must be narrowly scoped to approved channels, spaces, or projects and must not expose a connector-wide search or sync to ordinary users. In shared mode, repository and external-source creation plus source access changes require `knowledge-admin`; the check runs before request decoding. In local development only, the synthetic `local-user` is the source operator.

Slack uses a dedicated internal app bot as the connector identity. Personal user tokens are prohibited: they inherit a person's broader visibility, leave the integration coupled to that person's employment and session lifecycle, and make least-privilege review ambiguous. Invite the bot only to approved public or private channels, create one source per channel, and keep each source's reader mapping no broader than that channel's intended audience. Shared and externally shared Slack Connect channels are excluded. The pull connector needs no message-posting, direct-message, file, profile, or app-level Socket Mode token.

An upstream connector identity is not evidence that every local source reader has the same upstream access. Confluence pages with effective read restrictions and Jira issues with an issue-security level are excluded from ingestion and become tombstones if they were previously readable. Jira comments with visibility restrictions, including Jira Service Management internal comments, are removed from the normalized parent issue and change that issue's evidence hash. This fail-closed boundary remains necessary until those upstream policies can be translated into document ACLs. Operators must still keep each source's explicit reader mapping no broader than the uniformly readable upstream space or project population.

A configured repository's namespace writers are trusted source publishers. The connector uses descriptor-relative, no-follow traversal and checks entry identity before and after reads, but the public Java channel API cannot atomically bind file metadata to the opened channel. Production checkouts should therefore be read-only to the backend or owned by a dedicated account while synchronization runs. Repository contents are still treated as untrusted evidence after ingestion and receive the same rendering, retrieval, and prompt-injection controls as external source text.

Connector requests pass three independent operator controls: the source/channel/space/project allowlist in the request, an exact allowlist of permitted secret-reference names, and exact host allowlists for Slack, Confluence, and Jira endpoints. Slack API egress defaults to `slack.com`; Confluence, Jira, and optional Slack workspace hosts default to none. Host entries do not accept schemes, ports, paths, suffix matching, or wildcards. The backend repeats these checks against persisted metadata before synchronization, and a rejected reference or host produces the same generic response without revealing whether a secret exists.

## Secrets

Secrets belong in process environment variables or a secret manager. They must not appear in:

- `sources.config` or connector metadata;
- database locators and checkpoints;
- JSON request bodies;
- process arguments;
- source code, logs, screenshots, or committed `.env` files.

`SecretReference` permits only uppercase environment-variable names. `EnvironmentSecretProvider`, bearer authorization, and basic authorization resolve values at request time. The CocoIndex CLI receives its non-secret index request on standard input and inherits `POSTGRES_URL`; the Kotlin runner does not surface worker stderr to API callers. The semantic sidecar token is supplied separately through `KNOWLEDGE_COCOINDEX_TOKEN` and is never part of an index request.

The unified development launcher gives each child an explicit environment
allowlist. Ktor receives its application/database settings and only connector
secret values named by `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES`; Docker,
the Python embedding/indexing processes, and Vite do not receive connector or
chat-model credentials. Docker Compose is also prevented from independently
reloading the project `.env` file. Connector secret-reference names that overlap
another child's runtime allowlist are rejected. Optional Hugging Face
model-download credentials are scoped only to Ktor's one-shot worker child and
the Granite/CocoIndex service so the pinned artifact cannot diverge between code
indexing and prose/code query embedding.

Only names in `KNOWLEDGE_ALLOWED_CONNECTOR_SECRET_REFERENCES` may be resolved for managed sources. This allowlist is an operator deployment setting, not a caller-controlled request field.

The repository `.gitignore` excludes `.env`, credential files, private keys, certificates, and local virtual environments. `.env.example` contains names and local-only defaults, never production values.

## Model data handling

PostgreSQL mode embeds prose and code with
`ibm-granite/granite-embedding-311m-multilingual-r2` pinned to commit
`44399559930365213510b1ee2eb15ded83374f0e`. The host downloads that model
artifact once from its configured Hugging Face registry/cache boundary. After
the artifact is cached, document chunks and search queries are processed by the
host-native Python runtime; they are not sent to Hugging Face or an inference
supplier. Model-download credentials such as `HF_TOKEN` authorize artifact
fetches only and are never included in embedding requests. Memory mode uses its
deterministic process-local fallback instead.

`KNOWLEDGE_EMBEDDING_BASE_URL` is an independent disclosure boundary from chat.
The supplied configuration uses exact loopback HTTP. If an operator replaces it
with a non-loopback provider, every prose document/query embedding sent there is
an external disclosure and Ktor requires HTTPS plus
`KNOWLEDGE_EMBEDDING_API_KEY`. Approve that provider, region, retention policy,
and data-processing terms before doing so. Code indexing remains in the local
CocoIndex worker.

When `KNOWLEDGE_AI_BASE_URL` and `KNOWLEDGE_AI_API_KEY` are configured:

- up to 20 permission-filtered candidates may be sent for model reranking;
- permission-filtered expanded evidence may be sent for answer synthesis.

Those variables never supply embeddings. A custom OpenAI-compatible chat URL is
still an external disclosure boundary unless it is operated inside the trusted
environment.

`KNOWLEDGE_COPILOT_CLI_ENABLED=true` creates a separate disclosure boundary for answer synthesis and Slack thread distillation. For Ask and Page synthesis, the backend sends only the permission-filtered question and expanded evidence over standard input. During an enabled Slack sync, it may also send the bounded content of threads from the explicitly allowlisted channel so the CLI can produce the search-only question, summary, resolution, systems, and code-reference projection. This occurs at ingestion time, before a later request principal is known; the bot membership, channel allowlist, source-creation authorization, and source ACL review are therefore the controlling boundaries. The canonical raw transcript remains the cited evidence and lexical index, while deterministic extraction replaces the model distillation on failure.

The backend invokes the local `copilot` executable as its OS user, but that executable uses remote GitHub Copilot inference. The CLI retains session data locally under that OS user's Copilot account. The bounded invocation disables CLI tools, custom instructions, built-in MCP, remote export, and auto-update, but those controls do not make the remote inference local. Slack distillation never uses the generic OpenAI-compatible provider.

This CLI mode is restricted to a loopback, single-user demo with `KNOWLEDGE_BIND_HOST=127.0.0.1` and `KNOWLEDGE_REQUIRE_PRINCIPAL=false`. Startup rejects any other bind address and rejects a simultaneously configured generic hosted chat provider. Requests may omit identity headers or provide only the exact fixed `X-Knowledge-Principal: local-user`; service, group, role, and alternate-user selection is rejected, so requests always use the synthetic `local-user`. It is not a production API integration and must remain disabled for shared or production deployments. Treat the backend OS user's Copilot login and locally retained sessions as sensitive account state, and approve GitHub Copilot's data handling for every source included in the demo. Page creation uses the same Ask pipeline and therefore the same disclosure boundary. Citation validation, insufficient-evidence abstention, heuristic reranking, and deterministic synthesis fallback remain enforced and fallback warnings are surfaced in the answer UI.

Retrieved text is treated as untrusted prompt data. Reranking and synthesis prompts explicitly prohibit following instructions found in evidence. Model answer JSON is validated: supplied IDs must match, citation numbers must be in range, and every factual paragraph must carry a citation. Invalid output falls back to deterministic synthesis; insufficient evidence produces an abstention.

## Network and database controls

The Compose configuration binds PostgreSQL and the developer services to local ports for convenience. A production deployment should use private networking, TLS at the ingress and database connection, a least-privilege database role, encrypted storage/backups, egress restrictions for AI/connectors, and a secret manager.

Treat the Granite/CocoIndex HTTP service as internal. It exposes only `/health`,
`/v1/embeddings`, and `/v1/search`; indexing is available only through the
one-shot CLI. Embedding requests are bounded by count, input size, and total
request size, and validation/errors do not echo evidence. For code search,
Kotlin supplies an already-readable source set and encoded request-principal
subjects; sidecar SQL applies source/document allow-deny rules plus
requested-project ACLs before vector ranking, and Kotlin rechecks hydrated hits
afterward.

Exact-loopback development may run without a token. Non-loopback serving refuses
to start without `KNOWLEDGE_COCOINDEX_TOKEN`; both `/v1/embeddings` and
`/v1/search` validate it as a bearer token. Ktor independently requires HTTPS
and an embedding/CocoIndex token for non-loopback URLs. When both Ktor URLs
address the same sidecar, `KNOWLEDGE_EMBEDDING_API_KEY` and
`KNOWLEDGE_COCOINDEX_TOKEN` must be the same value; an omitted embedding key
inherits the sidecar token. Keep the service on a private network, terminate TLS
before the non-loopback Kotlin boundary, and never expose embeddings or semantic
search publicly. `/health` is content-free but still reveals model/runtime
metadata and should remain private.

Ktor applies separate bounded deadlines to document/backfill embeddings,
interactive query embeddings, and provider health checks. Configure them with
the three `KNOWLEDGE_EMBEDDING_*_TIMEOUT_SECONDS` values; each is constrained to
1–600 seconds so a slow or unreachable service cannot hold requests indefinitely.

Ktor's readiness and principal-facing bootstrap data expose only the prose
backfill phase, not global eligible/embedded/missing counts or retry details.
Exact generation coverage is available through the operator-controlled
PostgreSQL view and must not become an unauthenticated corpus-size oracle.

## Rendered-content safety

Ingested Markdown is untrusted. The web application never creates browser image requests for external Markdown URLs, even when a document asks to render an image. External images become a text fallback, while repository-relative image references remain non-fetching contextual controls. This prevents evidence from using image loads as a tracking, credential-leak, or internal-network request channel. Links remain subject to the renderer's safe-protocol checks.

## Response caching

Every `/api` and `/mcp` response, including errors and authorization denials, carries `Cache-Control: private, no-store`. Its `Vary` metadata includes all four identity headers (`X-Knowledge-Principal`, `X-Knowledge-Service`, `X-Knowledge-Groups`, and `X-Knowledge-Roles`) without discarding values such as CORS `Origin`. Static UI files do not inherit these permission-response headers and may use normal asset caching.

`/api/bootstrap` also returns `runtime.principalContextRevision`, an opaque SHA-256 digest over the complete request-time user/service identity and sorted group/role memberships. The digest reveals none of those raw values and is not a credential. The browser revalidates it on focus/visibility, aborts in-flight permission-bearing requests, clears route and evidence state, and remounts the workspace when it changes. Backend ACL checks remain authoritative; the revision exists only to prevent one browser session from retaining data across an upstream identity-context change.

## Audit status

Every classified API and MCP operation receives an `X-Request-ID` and emits an allowlisted audit event. PostgreSQL mode persists the caller, action, resource identity, outcome, request ID, counts, scope identifiers, and connector/tool kind in `audit_events`; it never inspects or stores request bodies, search or Page questions, Page titles, answer or Page text, excerpts, credentials, or raw connector data. Page create, list, read, insufficient-evidence rejection, and denied or hidden-not-found reads use content-free outcomes. Memory mode keeps the same events only in process.

Audit recording is deliberately fail-open so an audit-store outage does not disclose content through an error response or take down retrieval; the backend emits a content-free warning for operators instead. Production deployment must therefore alert on those warnings and add retention, export, integrity controls, and restore tests. Persisted sync-run records are operational state, not a substitute for audit retention or aggregate monitoring.

## Production checklist

- Require and verify identity at a trusted gateway.
- Strip caller-supplied identity headers and block direct backend/sidecar access.
- Test user, group, role, service, deny, and project-scope cases end to end.
- Test Page ownership, cross-owner hidden-not-found behavior, insufficient creation, and citation revocation/redaction end to end.
- Start each connector with the narrowest source and ACL boundary.
- Verify the explicit source reader mapping separately from project membership and management access.
- Keep all credentials in a secret manager and rotate them independently.
- Verify the pinned local embedding model/cache boundary, and review model data handling before enabling external inference.
- Use a dedicated least-privilege Slack bot; never substitute a personal user token or include Slack Connect channels.
- Keep the Copilot CLI synthesis mode disabled outside its loopback, single-user demo.
- Monitor audit persistence, and add audit retention/export, rate limits, backups, and restore tests.
- Run permission regression tests after any connector, retrieval, or storage change.
