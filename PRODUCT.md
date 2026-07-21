# Product

## Product definition

Knowledge Base is an internal, permission-aware retrieval system for the facts
an organization already produces in code, authored documentation, and
conversations. It gives people and agents one place to ask a question, inspect
the supporting evidence, save a sufficiently supported answer as a durable
Page, browse source material, and see whether an answer is authoritative and
current.

Source systems remain the places where knowledge is authored. The product keeps
a normalized evidence and retrieval layer: documents, chunks, source locators,
permissions, ownership signals, freshness, and citations. PostgreSQL is the
durable store; the Kotlin/Ktor service owns access control and retrieval;
CocoIndex incrementally indexes code; and the React interface presents the same
permission-filtered model to people.

## Users and jobs

- Engineers and AI agents need a quick, cited explanation that connects prose
  with the exact code that implements it.
- Product, delivery, support, and operational teams need approachable answers
  without losing source, owner, status, or freshness.
- Platform and enablement teams need to connect approved sources, control their
  scope, observe synchronization health, and identify gaps or stale evidence.

The primary job is to move from a question to a defensible answer and its
sources. A user can also create an owner-scoped Page from that same grounded
flow when the result should be reopened rather than regenerated. Secondary jobs
are browsing the evidence corpus, grouping sources into projects, synchronizing
repositories, and supplying permission-aware retrieval to agents through MCP.

The human interface therefore starts with Ask and keeps saved Pages beside it.
Creating a Page feels like asking a question, but generation happens once and a
successful result receives a stable route in the owner's Page list. Browse is
reserved for source evidence, and Projects appear only when a real project
scope exists. Source connection and synchronization live under Admin. Raw code
remains fully indexed for Search and Ask but is not used as the default browsing
experience; machine-readable representations remain available through direct
URLs and MCP.

## Product behavior

Retrieval starts only after resolving the request principal and accessible
source scope. Lexical, prose-semantic, and code-semantic searches produce
independent ranked lists; reciprocal-rank fusion, authority, freshness,
reranking, deduplication, and neighbor expansion produce a compact evidence set.
Answer synthesis cites stable evidence locators and abstains when that evidence
is insufficient.

Page creation uses this exact answer pipeline and fails without creating a Page
when evidence is insufficient. A Page is a saved presentation of generated,
cited prose—not authored or authoritative knowledge. It is not indexed as a
document, cannot support later retrieval, and never replaces its citations.
Opening it rechecks the owner's current access to every cited source.

The initial product works without an external language model by using
deterministic embeddings, heuristic reranking, and extractive cited answers. An
OpenAI-compatible model endpoint can improve embeddings, reranking, and
synthesis without changing the product's permission or citation boundaries.

Repository, Slack-channel, and Confluence-space connection paths are available
end to end. Slack and Confluence remain unavailable until an operator supplies
an explicit channel/space allowlist and names already-provisioned environment
secrets; credential values never enter the knowledge model.

## Success criteria

- A user can tell which source supports an answer and navigate to the relevant
  document or code location.
- Inaccessible evidence never enters ranking, model context, logs, or returned
  citations.
- A weak or empty corpus produces an honest insufficient-evidence response.
- A Page is created only from sufficient evidence, remains owner-scoped, and is
  redacted if the owner later loses access to any citation.
- Generated Page content never appears as recursive evidence in Search or Ask.
- Repository changes are reindexed incrementally and deleted content is
  removed through tombstones.
- Source health, synchronization state, authority, and freshness are visible
  enough to judge trust without reading an audit log.
- The same retrieval primitives work through the browser API and MCP.

## Brand personality

Professional, calm, precise, trustworthy, and quietly technical. The interface
should feel like a well-maintained field guide: dense enough to answer a real
question, composed enough to read for a long time, and explicit about where its
knowledge came from.

## Product principles

1. **Evidence before fluency.** A polished answer never outranks its supporting
   source, and unsupported answers are not shown as facts.
2. **Permission before retrieval.** Access control is a boundary around the
   complete pipeline, not a filter added after generation.
3. **Sources stay authoritative.** Synchronization reflects source systems;
   saved Pages are generated views over cited evidence, never a competing
   authoring workflow or retrievable evidence source.
4. **Different evidence, appropriate indexes.** Prose and syntax-aware code use
   distinct chunking and embedding models, then meet at rank fusion.
5. **Freshness is visible.** Users can distinguish current, stale, failed, and
   never-synchronized sources.
6. **One model, multiple interfaces.** Browser pages and agent tools expose the
   same permission-aware knowledge and stable identities.
7. **Empty is a valid state.** The product does not use sample content or
   invented answers to disguise missing connections.

## Anti-references

- A generic enterprise portal crowded with equal-weight cards, charts, and
  status widgets.
- A raw repository browser that provides file trees without explanation or
  relevance.
- A disconnected document store whose search results lack provenance,
  freshness, permissions, or citations.
- A chatbot that confidently hides weak retrieval behind fluent prose.
- A flashy AI interface built from gradients, glass panels, novelty motion, or
  decorative automation metaphors.

## Accessibility baseline

Use semantic structure, keyboard-operable controls, visible focus, readable
contrast, non-color state cues, and reduced-motion support. Citations,
abstention, synchronization failures, and permission states must remain clear
without relying on color alone.
