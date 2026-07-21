# Web application guidance

The React 19/Vite application is the human interface to the Kotlin API. Read
the root `AGENTS.md` and `DESIGN.md` before changing it. Preserve the established
UI unless the request explicitly calls for a new design direction.

## Product contract

The API is the source of truth for projects, sources, documents, search, answers,
citations, feedback, and synchronization state. Keep transport normalization in
`contracts.ts` and HTTP behavior in `api-client.ts`; components should consume
the normalized UI model rather than reinterpret backend payloads independently.

Do not add sample documents, invented answers, or a fixture workspace to
production paths. Loading, empty, offline, failed, syncing, stale, and
insufficient-evidence are first-class states. A disconnected UI should explain
what is unavailable instead of pretending knowledge exists.

Keep request scope visible when asking or searching. Citations must remain tied
to stable document/chunk evidence and navigable from the answer. Page and Agent
views are representations of the same accessible facts, not separate stores.

Never infer access from what is hidden in the UI. Authorization belongs to the
backend; the frontend still avoids caching or exposing data across principals.

## Interaction and visual language

Use the current formal, predominantly white, low-radius system: a stable 244px
desktop navigation spine, broad reading canvas, cool-gray structure, hairline
dividers, graphite text, and restrained moss accents. On narrow screens,
navigation becomes a focus-managed drawer and content collapses to one readable
column without horizontal overflow.

Provenance, authority, freshness, source health, permission, abstention, and
citation states outrank decoration. Keep generated answers visually subordinate
to their evidence. Use Inter for reading, Newsreader only at rare editorial
thresholds, and JetBrains Mono for copyable paths, locations, IDs, and agent
payloads.

Use Phosphor icons already provided by the application. Avoid emoji,
text-symbol icons, handcrafted SVG icons, gradients, glass effects, ornamental
glow, permanent card shadows, large radii, and novelty motion. Historical
artwork studies stay in the design archive rather than the production asset
tree; follow `DESIGN.md` when changing threshold surfaces.

Every control must work with a keyboard, expose a visible focus state, and meet
the existing 40–44px target baseline. Dialogs and the mobile navigation drawer
must manage focus, close on Escape where appropriate, and restore focus. Honor
reduced-motion preferences and pair status color with text or an icon.

## Implementation conventions

- Keep route parsing and URL creation in `router.ts`; important documents,
  answers, projects, scopes, and view modes remain addressable.
- Keep reusable knowledge transformations in `knowledge-utils.ts` and source
  link handling in `source-locator.ts`.
- Prefer small, explicit components over adding another state-management layer.
- Preserve abort handling for route requests and avoid updating state after a
  request is cancelled.
- Add focused Vitest coverage for API normalization, routing, accessibility
  behavior, dialogs, citations, source state, and honest failure states.
- Do not commit `dist/`, `node_modules/`, or the local npm cache.

## Verification

From the repository root:

```sh
npm run web:typecheck
npm run web:test
npm run web:test:coverage
npm run web:test:e2e
npm run web:build
npm --prefix apps/web audit --audit-level=high
```

The application and tests are strict TypeScript, and the typecheck rejects
JavaScript-family files from source and public application paths. Keep the
transport contract checked because it narrows untrusted API payloads. Coverage
thresholds are enforced in CI. Playwright smoke tests may mock the API at the
browser network boundary, but those fixtures must remain under `e2e/` and must
never enter production modules.

For an end-to-end visual check, start the backend in memory mode and the Vite
development server in separate shells:

```sh
KNOWLEDGE_STORAGE=memory npm run backend:dev
npm run web:dev
```

Verify Home, Ask, an insufficient-evidence answer, Browse, Projects, Sources,
search, loading/error states, keyboard navigation, and responsive layouts. Vite
proxies `/api`, `/health`, and `/mcp` to Ktor on port 8080.
