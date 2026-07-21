import {
  ArrowRight,
  CheckCircle,
  Clock,
  FileText,
  Sparkle,
  ThumbsDown,
  ThumbsUp,
  WarningCircle,
} from "@phosphor-icons/react";
import { useState } from "react";
import type { AnswerDetail } from "../answer-detail";
import type {
  KnowledgeAnswer,
  KnowledgeCitation,
  KnowledgeScope,
} from "../contracts";
import { formatKnowledgeDateTime, titleCase } from "../knowledge-utils";
import { isSafeSourceLocator } from "../source-locator";
import { AskComposer } from "./AskComposer";
import type { AskHandler } from "./AskComposer";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import { Markdown } from "./Markdown";

const MODEL_SYNTHESIS_UNAVAILABLE_WARNING =
  "Model answer synthesis was unavailable; deterministic synthesis was used";
const INVALID_MODEL_CITATION_WARNING_PREFIX =
  "Model answer had invalid citations (";
const COCOINDEX_CODE_SEARCH_UNAVAILABLE_WARNING =
  "Retrieval channel 'cocoindex-code-semantic' was unavailable";
const MAX_WARNINGS_TO_INSPECT = 32;

interface AnswerPreparationNotice {
  title: string;
  description: string;
}

function answerPreparationNotice(
  warnings: unknown,
): AnswerPreparationNotice | null {
  if (!Array.isArray(warnings)) return null;

  const boundedWarnings = warnings
    .filter((warning) => typeof warning === "string" && warning.trim())
    .slice(0, MAX_WARNINGS_TO_INSPECT);
  if (boundedWarnings.length === 0) return null;

  const usedModelSynthesisFallback = boundedWarnings.some((warning) =>
    warning === MODEL_SYNTHESIS_UNAVAILABLE_WARNING
    || warning.startsWith(INVALID_MODEL_CITATION_WARNING_PREFIX),
  );
  const missedSemanticCodeSearch = boundedWarnings.includes(
    COCOINDEX_CODE_SEARCH_UNAVAILABLE_WARNING,
  );

  if (usedModelSynthesisFallback && missedSemanticCodeSearch) {
    return {
      title: "Answer used fallback synthesis with reduced search coverage",
      description:
        "Semantic code search was unavailable, and the configured answer model did not produce this response. It was assembled directly from the remaining accessible evidence below; review those sources before relying on it.",
    };
  }

  if (usedModelSynthesisFallback) {
    return {
      title: "Answer synthesis used a fallback",
      description:
        "The configured answer model was unavailable or did not return valid citations, so this response was assembled directly from the evidence below. Review those sources before relying on it.",
    };
  }

  if (missedSemanticCodeSearch) {
    return {
      title: "Semantic code search was unavailable",
      description:
        "This response was prepared without semantic code-search results. It still uses accessible evidence from the remaining retrieval channels; review the sources below.",
    };
  }

  return {
    title: "Answer prepared with reduced coverage",
    description:
      "One or more answer-preparation stages reported degraded behavior. This response uses the evidence that remained accessible; review the sources below.",
  };
}

function matchingBacktickRun(source: string, start: number, length: number): number {
  const delimiter = "`".repeat(length);
  let cursor = start;
  while (cursor < source.length) {
    const candidate = source.indexOf(delimiter, cursor);
    if (candidate < 0) return -1;
    let runLength = 0;
    while (source[candidate + runLength] === "`") runLength += 1;
    if (runLength === length) return candidate;
    cursor = candidate + runLength;
  }
  return -1;
}

function closingBracket(source: string, start: number): number {
  let depth = 0;
  for (let cursor = start; cursor < source.length; cursor += 1) {
    if (source[cursor] === "\\") {
      cursor += 1;
      continue;
    }
    if (source[cursor] === "[") depth += 1;
    if (source[cursor] === "]") {
      depth -= 1;
      if (depth === 0) return cursor;
    }
  }
  return -1;
}

function markdownLinkEnd(source: string, start: number): number {
  const labelEnd = closingBracket(source, start);
  if (labelEnd < 0) return -1;

  const suffixStart = labelEnd + 1;
  if (source[suffixStart] === "[") {
    const referenceEnd = closingBracket(source, suffixStart);
    return referenceEnd < 0 ? -1 : referenceEnd + 1;
  }
  if (source[suffixStart] !== "(") return -1;

  let depth = 0;
  for (let cursor = suffixStart; cursor < source.length; cursor += 1) {
    if (source[cursor] === "\\") {
      cursor += 1;
      continue;
    }
    if (source[cursor] === "(") depth += 1;
    if (source[cursor] === ")") {
      depth -= 1;
      if (depth === 0) return cursor + 1;
    }
  }
  return -1;
}

function isRawUrlCitation(source: string, start: number): boolean {
  const prefix = source.slice(0, start).match(/\S+$/u)?.[0] ?? "";
  return /^(?:https?:\/\/|mailto:)/iu.test(prefix);
}

/**
 * Turn answer citation markers into local evidence links while preserving
 * existing Markdown links, code spans/blocks, escapes, and link destinations.
 */
export function linkAnswerCitations(
  markdown: unknown,
  citations: readonly Pick<KnowledgeCitation, "number">[],
): string {
  const source = String(markdown ?? "");
  const citationNumbers = new Set(
    citations
      .map((citation) => String(citation.number ?? ""))
      .filter((number) => /^[1-9]\d*$/u.test(number)),
  );
  if (citationNumbers.size === 0 || !source.includes("[")) return source;

  let cursor = 0;
  let lineStart = true;
  let fence: { character: string; length: number } | undefined;
  let transformed = "";

  while (cursor < source.length) {
    if (lineStart) {
      const lineEnd = source.indexOf("\n", cursor);
      const end = lineEnd < 0 ? source.length : lineEnd + 1;
      const line = source.slice(cursor, lineEnd < 0 ? end : lineEnd);
      const openingFence = /^(?: {0,3})(`{3,}|~{3,})/u.exec(line)?.[1];

      if (fence) {
        transformed += source.slice(cursor, end);
        const closingFence = new RegExp(
          `^ {0,3}${fence.character}{${fence.length},}\\s*$`,
          "u",
        );
        if (closingFence.test(line)) fence = undefined;
        cursor = end;
        lineStart = true;
        continue;
      }
      if (openingFence) {
        fence = { character: openingFence.charAt(0), length: openingFence.length };
        transformed += source.slice(cursor, end);
        cursor = end;
        lineStart = true;
        continue;
      }
      if (/^(?: {4}|\t)/u.test(line)) {
        transformed += source.slice(cursor, end);
        cursor = end;
        lineStart = true;
        continue;
      }
      lineStart = false;
    }

    const character = source[cursor];
    if (character === "\n") {
      transformed += character;
      cursor += 1;
      lineStart = true;
      continue;
    }
    if (character === "\\") {
      transformed += source.slice(cursor, cursor + 2);
      cursor += 2;
      continue;
    }
    if (character === "`") {
      let runLength = 1;
      while (source[cursor + runLength] === "`") runLength += 1;
      const end = matchingBacktickRun(source, cursor + runLength, runLength);
      if (end >= 0) {
        transformed += source.slice(cursor, end + runLength);
        cursor = end + runLength;
      } else {
        transformed += source.slice(cursor, cursor + runLength);
        cursor += runLength;
      }
      continue;
    }
    if (character === "<") {
      const end = source.indexOf(">", cursor + 1);
      if (end >= 0) {
        transformed += source.slice(cursor, end + 1);
        cursor = end + 1;
        continue;
      }
    }
    if (character === "[") {
      const existingLinkEnd = markdownLinkEnd(source, cursor);
      if (existingLinkEnd >= 0) {
        transformed += source.slice(cursor, existingLinkEnd);
        cursor = existingLinkEnd;
        continue;
      }

      const marker = /^\[([1-9]\d*)\]/u.exec(source.slice(cursor));
      const number = marker?.[1];
      const markerEnd = cursor + (marker?.[0].length ?? 0);
      const isDefinition =
        marker &&
        source[markerEnd] === ":" &&
        /^\s*$/u.test(source.slice(source.lastIndexOf("\n", cursor - 1) + 1, cursor));
      if (
        marker &&
        number &&
        citationNumbers.has(number) &&
        source[cursor - 1] !== "!" &&
        !isDefinition &&
        !isRawUrlCitation(source, cursor)
      ) {
        transformed += `[\\[${number}\\]](#evidence-${number} "Evidence citation ${number}")`;
        cursor = markerEnd;
        continue;
      }
    }

    transformed += character;
    cursor += 1;
  }

  return transformed;
}

const REPOSITORY_LOCATOR_PREFIX = /^repo_[^/]+\//u;

function displayCitationTitle(citation: KnowledgeCitation): string {
  const title = String(citation.title || "Untitled source").trim();
  if (!REPOSITORY_LOCATOR_PREFIX.test(String(citation.locator || ""))) {
    return title;
  }
  return title.split("/").filter(Boolean).at(-1) || title;
}

function displayCitationLocator(locator?: string): string {
  const value = String(locator || "").trim();
  return value
    ? value.replace(REPOSITORY_LOCATOR_PREFIX, "")
    : "Source location unavailable";
}

export interface CitationCardProps {
  citation: KnowledgeCitation;
  onOpenCitation?: (citation: KnowledgeCitation) => void;
  onOpenDocument?: (documentId: string) => void;
}

export function CitationCard({
  citation,
  onOpenCitation,
  onOpenDocument,
}: CitationCardProps) {
  const openCitation =
    onOpenCitation ??
    (citation.documentId && onOpenDocument
      ? (selectedCitation: KnowledgeCitation) => {
          if (selectedCitation.documentId) onOpenDocument(selectedCitation.documentId);
        }
      : undefined);
  const canOpen = Boolean(
    openCitation &&
      (citation.documentId || isSafeSourceLocator(citation.locator)),
  );
  const displayTitle = displayCitationTitle(citation);
  const displayLocator = displayCitationLocator(citation.locator);
  const detailsId = `evidence-${citation.number}-details`;
  const content = (
    <>
      <span className="citation-number">{citation.number}</span>
      <span className="citation-card-copy">
        <span className="citation-title-row">
          <strong title={citation.title}>{displayTitle}</strong>
        </span>
        <span className="citation-source-details" id={detailsId}>
          <KnowledgeStateBadge value={citation} />
          {citation.freshness ? (
            <em>
              <Clock aria-hidden="true" size={14} />
              {citation.freshness.label}
            </em>
          ) : null}
        </span>
        <span className="citation-locator" title={displayLocator}>
          <FileText aria-hidden="true" size={15} />
          <span className="citation-locator-path">{displayLocator}</span>
        </span>
      </span>
      {canOpen ? <ArrowRight aria-hidden="true" size={17} /> : null}
    </>
  );

  return canOpen ? (
    <button
      className="citation-card"
      id={`evidence-${citation.number}`}
      aria-describedby={detailsId}
      aria-label={`Open evidence ${citation.number}: ${displayTitle}`}
      onClick={() => openCitation?.(citation)}
      type="button"
    >
      {content}
    </button>
  ) : (
    <div className="citation-card" id={`evidence-${citation.number}`}>
      {content}
    </div>
  );
}

export type FeedbackRating = "helpful" | "not_helpful";

export interface AnswerPageProps {
  answer: KnowledgeAnswer;
  answerDetail?: AnswerDetail;
  onAsk: AskHandler;
  onAnswerDetailChange?: (detail: AnswerDetail) => void;
  onFeedback: (rating: FeedbackRating) => Promise<void> | void;
  onOpenCitation?: (citation: KnowledgeCitation) => void;
  onOpenDocument?: (documentId: string) => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  scope: KnowledgeScope;
  scopes: readonly KnowledgeScope[];
}

function errorMessage(error: unknown): string {
  return error instanceof Error && error.message
    ? error.message
    : "Feedback could not be saved.";
}

export function AnswerPage({
  answer,
  answerDetail,
  onAsk,
  onAnswerDetailChange,
  onFeedback,
  onOpenCitation,
  onOpenDocument,
  onScopeChange,
  scope,
  scopes,
}: AnswerPageProps) {
  const [feedback, setFeedback] = useState<FeedbackRating | null>(null);
  const [feedbackError, setFeedbackError] = useState("");
  const [feedbackPending, setFeedbackPending] = useState(false);
  const preparationNotice = answerPreparationNotice(answer.warnings);
  const selectedDetail = answerDetail ?? answer.detail;

  async function submitFeedback(rating: FeedbackRating) {
    setFeedbackPending(true);
    setFeedbackError("");
    try {
      await onFeedback(rating);
      setFeedback(rating);
    } catch (error) {
      setFeedbackError(errorMessage(error));
    } finally {
      setFeedbackPending(false);
    }
  }

  return (
    <main className="answer-page">
      <header className="answer-header">
        <span className="answer-kicker">
          <Sparkle aria-hidden="true" size={18} weight="fill" />
          Evidence-backed answer
        </span>
        <h1>{answer.question}</h1>
        <div className="answer-meta">
          <span>{answer.scope.label}</span>
          <span>{titleCase(answer.detail || "balanced")} detail</span>
          <span>{formatKnowledgeDateTime(answer.createdAt)}</span>
          <span>
            {answer.citations.length} {answer.citations.length === 1 ? "citation" : "citations"}
          </span>
        </div>
      </header>

      <div className="answer-layout">
        <article className="answer-main">
          {answer.insufficientEvidence ? (
            <div className="insufficient-evidence">
              <WarningCircle aria-hidden="true" size={23} />
              <div>
                <strong>Insufficient evidence</strong>
                <span>
                  The system could not support a confident answer within this scope. It has not filled the gap with general model knowledge.
                </span>
              </div>
            </div>
          ) : preparationNotice ? (
            <div
              aria-label="Answer preparation warning"
              className="answer-preparation-warning"
              role="status"
            >
              <WarningCircle aria-hidden="true" size={20} />
              <div>
                <strong>{preparationNotice.title}</strong>
                <span>{preparationNotice.description}</span>
              </div>
            </div>
          ) : (
            <div className="answer-supported">
              <CheckCircle aria-hidden="true" size={19} weight="fill" />
              <span>Answer grounded in permission-allowed workspace evidence</span>
            </div>
          )}

          <div className="answer-markdown canonical-markdown">
            <Markdown>
              {linkAnswerCitations(answer.answerMarkdown, answer.citations)}
            </Markdown>
          </div>

          <section className="answer-citations" aria-labelledby="answer-evidence-heading">
            <div className="section-heading-row">
              <div>
                <h2 id="answer-evidence-heading">Sources</h2>
                <p>Open a cited source to inspect the exact evidence and location.</p>
              </div>
            </div>
            {answer.insufficientEvidence ? (
              <div className="citation-empty">
                No source excerpt met the evidence threshold for this question.
              </div>
            ) : (
              <div className="citation-list">
                {answer.citations.map((citation) => (
                  <CitationCard
                    citation={citation}
                    key={citation.id}
                    {...(onOpenCitation ? { onOpenCitation } : {})}
                    {...(onOpenDocument ? { onOpenDocument } : {})}
                  />
                ))}
              </div>
            )}
          </section>

          {answer.followUps.length > 0 ? (
            <section className="follow-up-section">
              <h2>Continue investigating</h2>
              <div>
                {answer.followUps.map((question) => (
                  <button
                    key={question}
                    onClick={() => void onAsk(question, answer.scope, selectedDetail)}
                    type="button"
                  >
                    <span>{question}</span>
                    <ArrowRight aria-hidden="true" size={16} />
                  </button>
                ))}
              </div>
            </section>
          ) : null}

          <section className="answer-feedback" aria-live="polite">
            <div>
              <strong>Did this answer help?</strong>
              <span>Your signal improves retrieval quality and source coverage.</span>
            </div>
            {feedback ? (
              <span className="feedback-thanks">
                <CheckCircle aria-hidden="true" size={17} weight="fill" /> Feedback recorded
              </span>
            ) : (
              <div className="feedback-actions">
                <button
                  aria-label="Mark answer helpful"
                  disabled={feedbackPending}
                  onClick={() => submitFeedback("helpful")}
                  type="button"
                >
                  <ThumbsUp aria-hidden="true" size={18} />
                </button>
                <button
                  aria-label="Mark answer not helpful"
                  disabled={feedbackPending}
                  onClick={() => submitFeedback("not_helpful")}
                  type="button"
                >
                  <ThumbsDown aria-hidden="true" size={18} />
                </button>
              </div>
            )}
            {feedbackError ? <small className="feedback-error">{feedbackError}</small> : null}
          </section>

          <AskComposer
            compact
            detail={selectedDetail}
            initialQuestion=""
            onAsk={onAsk}
            {...(onAnswerDetailChange ? { onDetailChange: onAnswerDetailChange } : {})}
            onScopeChange={onScopeChange}
            scope={scope}
            scopes={scopes}
          />
        </article>

        <aside className="answer-context" aria-label="Answer context">
          <div className="context-card">
            <span>Scope</span>
            <strong>{answer.scope.label}</strong>
            <small>
              {answer.scope.type === "workspace"
                ? "All sources allowed for your workspace principal"
                : `${titleCase(answer.scope.type)}-bounded retrieval`}
            </small>
          </div>
          <div className="context-card">
            <span>Evidence policy</span>
            <strong>{answer.insufficientEvidence ? "Abstained" : "Citations required"}</strong>
            <small>
              Answers remain inspectable and explicitly stop when supporting evidence is insufficient.
            </small>
          </div>
        </aside>
      </div>
    </main>
  );
}
