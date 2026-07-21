---
name: Knowledge Base Workspace
description: A calm, cited field guide to organizational knowledge.
colors:
  canvas: "oklch(0.985 0.002 250)"
  panel: "oklch(1 0 0)"
  surface: "oklch(0.965 0.003 250)"
  surface-strong: "oklch(0.925 0.004 250)"
  ink: "oklch(0.22 0.012 250)"
  ink-soft: "oklch(0.38 0.012 250)"
  muted: "oklch(0.5 0.01 250)"
  divider: "oklch(0.86 0.005 250)"
  divider-strong: "oklch(0.74 0.008 250)"
  moss: "oklch(0.42 0.09 119)"
  moss-soft: "oklch(0.91 0.065 108)"
  knowledge-link: "oklch(0.43 0.13 252)"
  verified: "oklch(0.54 0.13 142)"
  warning: "oklch(0.68 0.14 68)"
  danger: "oklch(0.55 0.18 25)"
typography:
  display:
    fontFamily: "Newsreader Variable, Newsreader, Georgia, serif"
    fontSize: "clamp(2rem, 2.7vw, 2.7rem)"
    fontWeight: 540
    lineHeight: 0.98
    letterSpacing: "-0.04em"
  headline:
    fontFamily: "Inter Variable, Inter, ui-sans-serif, system-ui, sans-serif"
    fontSize: "1.22rem"
    fontWeight: 745
    lineHeight: 1.2
    letterSpacing: "-0.025em"
  title:
    fontFamily: "Inter Variable, Inter, ui-sans-serif, system-ui, sans-serif"
    fontSize: "1.02rem"
    fontWeight: 690
    lineHeight: 1.35
  body:
    fontFamily: "Inter Variable, Inter, ui-sans-serif, system-ui, sans-serif"
    fontSize: "0.9rem"
    fontWeight: 400
    lineHeight: 1.65
  label:
    fontFamily: "Inter Variable, Inter, ui-sans-serif, system-ui, sans-serif"
    fontSize: "0.72rem"
    fontWeight: 650
    lineHeight: 1.35
  code:
    fontFamily: "JetBrains Mono Variable, SFMono-Regular, Consolas, monospace"
    fontSize: "0.74rem"
    fontWeight: 500
    lineHeight: 1.62
rounded:
  sm: "4px"
  md: "6px"
  lg: "10px"
  pill: "999px"
spacing:
  xs: "4px"
  sm: "8px"
  md: "14px"
  lg: "24px"
  xl: "30px"
  xxl: "36px"
---

# Design system: Knowledge Base Workspace

## Creative north star: The Living Field Guide

The product should feel like a carefully maintained field guide in an
operational map room: quiet enough to think, dense enough to answer real
questions, and visibly connected to the sources that support every conclusion.
The established interface is formal, calm, precise, trustworthy, and quietly
technical. Preserve that character when extending it.

Whitespace separates ideas while hairline rules explain structure. True-white
reading panels and cool-gray structural surfaces form the baseline. A fixed
navigation spine, broad reading canvas, and narrow context rail create a stable
desktop rhythm; mobile collapses them into one deliberate reading flow. Motion
is limited to state feedback and rare entrances, with reduced-motion support.

The interface rejects generic enterprise dashboards, raw file browsers,
disconnected document stores, and flashy AI decoration. Its character comes
from hierarchy, provenance, citations, freshness, permissions, and useful
relationships.

## Color

The palette is neutral white, cool gray, graphite, and moss. Knowledge-link
blue belongs to navigable citations and source relationships. Verified green,
amber, and red are semantic states only; pair each with text or an icon.

**The one-signal rule.** Moss is the only product accent and should occupy less
than ten percent of a normal screen. Its rarity makes actions and orientation
obvious.

**The meaning-before-color rule.** Status color never stands alone. A failed
sync, stale source, denied action, or insufficient-evidence answer needs an
explicit label or explanation.

**The evidence-first rule.** Operational structure is the baseline. Home,
answers, citations, documents, source management, and agent-readable views stay
formal and let provenance, scope, and retrieval state carry the hierarchy.

## Typography

- **Newsreader Variable** is reserved for the Home question-first headline and
  rare editorial thresholds.
- **Inter Variable** owns operational titles, document and source names, reading, navigation,
  and controls.
- **JetBrains Mono Variable** marks source paths, code locations, identifiers,
  and agent-readable payloads that may be copied verbatim.

Use the display scale only for real identity, never slogans. Keep reading prose
near 70 characters per line. Mono text is a boundary around machine-readable
material, not the default developer aesthetic.

Direct Agent-view URLs and MCP change representation, not identity, facts,
citations, or permission scope. Machine-readable views remain available for
developer workflows without competing with the everyday human navigation.

## Layout and elevation

The system is flat by default. Depth comes from tonal layering, whitespace, and
one-pixel borders. Permanent card shadows are prohibited. Search palettes and
dialogs may use one soft ambient shadow; temporary mobile drawers may use a
directional edge shadow.

Desktop navigation uses a fixed 244px spine. A page that benefits from source,
authority, freshness, or project context may add a consistent 310px rail.
Reading content stays flexible between them. On narrow screens, navigation
becomes a focus-trapped drawer and the context rail moves into the reading flow;
the page must not acquire horizontal scrolling.

## Core surfaces

### Ask and answers

The question composer is a primary workspace action, not a decorative chatbot.
Scope selection must be explicit. Answers should lead with the useful result,
show an unmistakable insufficient-evidence state when necessary, and keep
citations adjacent to the claims they support. Evidence authority and freshness
may inform trust but must not imply certainty that retrieval cannot support.

### Pages

Pages are owner-scoped saved answers, created through an Ask-like composer only
when the evidence is sufficient. The Page list favors a clear title, original
question, scope, and creation time over document-style authority badges. A Page
view must present citations as the authority, identify the content as generated,
and explain an access-redacted state without leaking stored prose or citation
details. Do not make Pages resemble editable source documents or imply that they
participate in retrieval.

### Browse and documents

Browse is exclusively a view of source evidence and prioritizes titles, source
types, freshness, and meaningful snippets over file-system trivia. Raw code is
still searchable and can be selected explicitly, but it does not crowd the
default catalog. Saved generated Pages live in their own section and are never
mixed into Browse results. Document pages retain stable identity, while direct
Agent representations expose the same content. Source paths and code locations
use mono type and remain selectable.

### Projects

Projects are retrieval scopes and source bundles, not folders that duplicate
documents. Show the project's purpose, included sources, and accessible evidence
without turning the page into an analytics dashboard.

### Sources

Sources are an administrative utility rather than a primary user destination.
Their rows make connector type, authority, health, last synchronization, and
available actions easy to scan. Syncing, degraded, failed, and never-synced are
distinct states. Destructive or credential-related actions require specific
language; do not hide them behind a generic Run button.

### Search

Search is keyboard accessible, fast to dismiss, and explicit about scope. A
result needs enough provenance to distinguish two similarly titled documents.
An empty result is honest and useful; never fill it with sample knowledge.

## Components

### Buttons and controls

Use compact 4px rectangles with a 40–44px minimum target. Pills are reserved for
statuses. The primary button uses graphite with near-white text and represents
the single next action in its local flow. Secondary controls are white or
transparent with a one-pixel border. All controls use a visible `:focus-visible`
outline; hover must never be the only state cue.

### Cards and containers

Routine controls use 3–4px corners, grouped data surfaces 5–6px, and temporary
overlays at most 8–10px. Surfaces are white or cool gray, never gradients.
Dense rows use 8–14px internal spacing; reading panels use 24–36px. If a normal
card needs a shadow to separate it, fix spacing or border hierarchy instead.

### Inputs

Inputs use a white or cool-gray fill, one-pixel border where containment is
needed, and 4–6px corners. Focus uses a three-pixel translucent blue outline
with offset. Error and disabled states pair visual treatment with explanatory
text and remain readable.

### Citations and status chips

Citations are navigable knowledge links, not superscript decoration. Their
labels should identify the evidence clearly enough to inspect it. Status chips
may be pill-shaped, compact, shadowless, and semantic; never use them as a
substitute for an explanation of a failed or blocked state.

## Do

- Preserve the established low-radius, predominantly white interface and stable
  navigation before proposing a visual redesign.
- Use one-pixel dividers and whitespace before adding containers.
- Show source, authority, freshness, and permission near the knowledge they
  qualify.
- Keep cited evidence visually available from every synthesized answer.
- Keep historical artwork experiments in the design archive rather than the
  production asset tree.
- Keep every core action keyboard operable and honor reduced motion.

## Do not

- Build a generic portal crowded with equal-weight cards, charts, and widgets.
- Present generated prose as more authoritative than its cited source.
- Hide an empty corpus, failed sync, or weak answer behind optimistic filler.
- Use gradients, ornamental glow, glass panels, emoji, text-symbol icons,
  decorative CSS drawings, or novelty motion.
- Carry a parchment palette into routine product surfaces.
- Use colored edge stripes thicker than one pixel to simulate hierarchy.
