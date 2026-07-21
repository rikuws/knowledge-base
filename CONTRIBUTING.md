# Contributing

Keep pull requests focused enough that a reviewer can understand the behavior
change and its trust boundary. A feature may legitimately span Kotlin, React,
Python, schema, and documentation when those changes form one end-to-end
capability; unrelated cleanup belongs in a separate change.

## Before changing code

Read `AGENTS.md`, `README.md`, and the focused documentation for your area.
Frontend changes also follow `apps/web/AGENTS.md`.

Preserve these system guarantees:

- filter evidence by the request principal before retrieval or model use;
- return stable, accessible citations and abstain on weak evidence;
- keep prose and code embedding spaces separate;
- make connector syncs deterministic, checkpointed, and tombstone-aware;
- keep credentials outside committed configuration and logs;
- add a new Flyway migration instead of editing an already-applied one.

## Set up

The supported toolchain is JDK 25, Node.js 20/22/24 with npm, Python 3.11+,
and Docker Compose. Install frontend and indexer dependencies with:

```sh
npm run web:setup
npm run indexer:setup
```

See `DEVELOPMENT.md` for PostgreSQL, environment, and process setup. Memory mode
is useful for API and UI iteration but does not replace PostgreSQL/CocoIndex
integration testing.

## Verify a change

Run focused checks while iterating:

```sh
npm run backend:test
npm run web:test
npm run indexer:test
.venv-indexer/bin/ruff check indexer
```

For a cross-component change, also run:

```sh
npm test
npm run build
npm --prefix apps/web audit --audit-level=high
```

Describe any check you could not run and why. Database migrations and real code
syncs require a running pgvector-enabled PostgreSQL instance.

## Pull request expectations

- Use a clear Conventional Commits-style title such as `feat: add repository
  source health` or `fix: enforce project ACL before retrieval`.
- Explain what changed, why it is needed, and which permission, citation,
  ingestion, or failure boundaries are affected.
- List the commands and manual flows used to verify the change.
- Include tests for behavior changes. Prefer assertions about stable outcomes
  over snapshots of incidental implementation details.
- Call out schema changes, reindex requirements, environment variables, and
  operational rollout steps explicitly.
- Do not include credentials, customer data, private source excerpts, or
  generated build artifacts.

AI-assisted contributions follow the same rules. Preserve unrelated worktree
changes and surface any required authority or external-system access instead of
assuming it.
