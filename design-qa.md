# Design QA archive: Master Builder's Plate study

This file records a completed visual study; it is not a current production
inventory. The production UI no longer serves archive artwork. Document pages
use the same formal, source-backed layout for every canonical Kotlin document
kind and never select media from document IDs.

The former Home image contained inherited product lettering, and the 18
application-specific images depended on an obsolete taxonomy that canonical
Kotlin documents never emit. Those 76 MiB of public runtime assets and their
lookup table were removed. Historical comparison screenshots and the original
art-direction notes remain under `design/` so the exploration is still
inspectable without shipping it in the web application.

## Preserved study evidence

- `design/references/master-builders-plate-reference.png` — source visual truth;
- `design/qa/application-etj2-desktop.png` and
  `design/qa/application-etj2-mobile.png` — former document-artwork composition;
- `design/qa/home-desktop.png` and `design/qa/home-mobile.png` — former Home
  composition;
- `design/application-artwork-prompts.md` — historical prompts and removed
  output-path manifest.

## Current production contract

- Home, documents, answers, citations, projects, sources, and agent views stay
  formal and evidence-led.
- Document icons correspond only to canonical backend kinds: Markdown, code,
  plain text, conversation, issue, page, and the generic fallback.
- Accessible names remain live text; images never replace document identity.

The preserved screenshots are historical design evidence, not proof of the
current runtime or its test status.
