import {
  ArrowRight,
  Command,
  MagnifyingGlass,
  Sparkle,
  X,
} from "@phosphor-icons/react";
import { useEffect, useRef, type KeyboardEvent } from "react";
import { trapDialogTab } from "../dialog-focus";
import { titleCase } from "../knowledge-utils";
import { DocumentIcon } from "./DocumentIcon";
import { Markdown } from "./Markdown";
import type { KnowledgeDocument } from "../contracts";

function normalizeForMatch(value: unknown): string {
  return String(value ?? "")
    .normalize("NFKD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLocaleLowerCase("en")
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .trim();
}

function plainMarkdownLine(value: unknown): string {
  const line = String(value ?? "").trim();
  if (!line || /^(```|~~~)/u.test(line) || /^\|?\s*:?-{3,}/u.test(line)) {
    return "";
  }
  return line
    .replace(/!\[([^\]]*)\]\([^)]*\)/gu, "$1")
    .replace(/\[([^\]]+)\]\([^)]*\)/gu, "$1")
    .replace(/<[^>]*>/gu, "")
    .replace(/^\s*(?:#{1,6}|>|[-+*]|\d+[.)])\s+/u, "")
    .replace(/\|+/gu, " ")
    .replace(/[`*_~]+/gu, "")
    .replace(/\s+/gu, " ")
    .trim();
}

export function canonicalMatchSnippet(
  markdown: unknown,
  query: unknown,
  maxLength = 150,
): string {
  const terms = normalizeForMatch(query).split(/\s+/u).filter(Boolean);
  const lines = String(markdown ?? "")
    .split(/\r?\n/u)
    .map(plainMarkdownLine)
    .filter(Boolean);
  const ranked = lines
    .map((line, index) => ({
      index,
      line,
      score: terms.filter((term) => normalizeForMatch(line).includes(term))
        .length,
    }))
    .sort(
      (left, right) => right.score - left.score || left.index - right.index,
    );
  const bestMatch = ranked[0];
  const match = bestMatch && bestMatch.score > 0 ? bestMatch.line : undefined;
  if (!match) return "Match found in the canonical Markdown body.";
  if (match.length <= maxLength) return match;
  return `${match.slice(0, maxLength - 1).trimEnd()}…`;
}

export type SearchResultDocument = Pick<
  KnowledgeDocument,
  "bodyMarkdown" | "id" | "kind" | "summary" | "title"
>;

export interface SearchResult {
  document: SearchResultDocument;
  matchedFields?: readonly string[];
  score?: number;
}

export interface SearchDialogProps {
  error?: string;
  isOpen: boolean;
  loading?: boolean;
  onAsk: (question: string) => void;
  onClose: () => void;
  onQueryChange: (query: string) => void;
  onSelect: (documentId: string) => void;
  query: string;
  results: readonly SearchResult[];
  scopeLabel?: string;
  workspaceName: string;
}

export function SearchDialog({
  error = "",
  isOpen,
  loading = false,
  onAsk,
  onClose,
  onQueryChange,
  onSelect,
  query,
  results,
  scopeLabel = "All knowledge",
  workspaceName,
}: SearchDialogProps) {
  const dialogRef = useRef<HTMLElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const askButtonRef = useRef<HTMLButtonElement>(null);
  const resultRefs = useRef<Array<HTMLButtonElement | null>>([]);

  useEffect(() => {
    if (!isOpen) return;
    previousFocusRef.current = document.activeElement instanceof HTMLElement
      ? document.activeElement
      : null;
    inputRef.current?.focus();
    return () => {
      const previous = previousFocusRef.current;
      if (previous?.isConnected && typeof previous.focus === "function") {
        previous.focus();
      }
    };
  }, [isOpen]);

  const visibleResults = results.slice(0, 10);
  const enterAction = loading
    ? "Searching"
    : visibleResults.length > 0
      ? "Open first result"
      : query.trim()
        ? "Ask this question"
        : "Open";

  function handleDialogKeyDown(event: KeyboardEvent<HTMLElement>) {
    if (event.key === "Escape") {
      event.preventDefault();
      event.stopPropagation();
      onClose();
      return;
    }
    if (trapDialogTab(event, dialogRef.current)) return;

    const activeResult = document.activeElement instanceof HTMLButtonElement
      ? document.activeElement
      : null;
    const targetIndex = resultRefs.current.indexOf(activeResult);
    if (document.activeElement === inputRef.current && event.key === "Enter") {
      event.preventDefault();
      if (loading) return;
      if (results[0]) onSelect(results[0].document.id);
      else if (query.trim()) onAsk(query.trim());
      return;
    }
    if (document.activeElement === inputRef.current && event.key === "ArrowDown") {
      event.preventDefault();
      if (query.trim()) askButtonRef.current?.focus();
      else resultRefs.current[0]?.focus();
      return;
    }
    if (document.activeElement === askButtonRef.current && event.key === "ArrowDown") {
      event.preventDefault();
      resultRefs.current[0]?.focus();
      return;
    }
    if (document.activeElement === askButtonRef.current && event.key === "ArrowUp") {
      event.preventDefault();
      inputRef.current?.focus();
      return;
    }
    if (targetIndex >= 0 && event.key === "ArrowDown") {
      event.preventDefault();
      resultRefs.current[
        Math.min(targetIndex + 1, visibleResults.length - 1)
      ]?.focus();
    } else if (targetIndex >= 0 && event.key === "ArrowUp") {
      event.preventDefault();
      if (targetIndex === 0) inputRef.current?.focus();
      else resultRefs.current[targetIndex - 1]?.focus();
    }
  }

  if (!isOpen) return null;

  return (
    <div className="dialog-layer" role="presentation">
      <button
        aria-label="Close search"
        className="dialog-backdrop"
        onClick={onClose}
        type="button"
      />
      <section
        aria-label="Search knowledge"
        aria-modal="true"
        className="search-dialog"
        onKeyDown={handleDialogKeyDown}
        ref={dialogRef}
        role="dialog"
      >
        <div className="search-dialog-input">
          <MagnifyingGlass aria-hidden="true" size={21} />
          <input
            aria-label="Search knowledge"
            onChange={(event) => onQueryChange(event.target.value)}
            placeholder="Search knowledge by title, topic, or code symbol…"
            ref={inputRef}
            value={query}
          />
          <button
            aria-label="Close search"
            className="icon-button"
            onClick={onClose}
            type="button"
          >
            <X aria-hidden="true" size={18} />
          </button>
        </div>

        <div className="search-results">
          {query.trim() ? (
            <button
              className="search-ask-action"
              onClick={() => onAsk(query.trim())}
              ref={askButtonRef}
              type="button"
            >
              <span className="search-result-icon"><Sparkle aria-hidden="true" size={19} weight="fill" /></span>
              <span>
                <strong>Ask this question</strong>
                <small>Answer from {scopeLabel} with inspectable citations</small>
              </span>
              <ArrowRight aria-hidden="true" size={18} />
            </button>
          ) : null}
          <p aria-live="polite" className="search-results-label">
            {loading
              ? "Searching permission-filtered knowledge…"
              : error
                ? "Search unavailable"
                : query
                  ? `${results.length} results`
                  : "Suggested knowledge"}
          </p>
          {error ? (
            <div className="search-empty" role="status">
              <Command aria-hidden="true" size={24} />
              <strong>Search could not be completed</strong>
              <span>{error}</span>
            </div>
          ) : loading ? (
            <div aria-busy="true" className="search-empty" role="status">
              <MagnifyingGlass aria-hidden="true" size={24} />
              <strong>Searching connected evidence</strong>
              <span>Running lexical, semantic, and code retrieval inside the selected permission scope.</span>
            </div>
          ) : results.length > 0 ? (
            visibleResults.map((result, index) => {
              const { document: knowledgeDocument, matchedFields = [] } = result;
              const canonicalOnly =
                matchedFields.length === 1 &&
                matchedFields.includes("markdown");
              return (
                <button
                  className="search-result"
                  key={knowledgeDocument.id}
                  onClick={() => onSelect(knowledgeDocument.id)}
                  ref={(element) => {
                    resultRefs.current[index] = element;
                  }}
                  type="button"
                >
                  <span className="search-result-icon">
                    <DocumentIcon kind={knowledgeDocument.kind} size={19} />
                  </span>
                  <span className="search-result-copy">
                    <strong>{knowledgeDocument.title}</strong>
                    <Markdown allowLinks={false} as="small" inline>
                      {knowledgeDocument.summary}
                    </Markdown>
                    {canonicalOnly ? (
                      <small className="search-match-context">
                        <span>Canonical page match</span>
                        {canonicalMatchSnippet(knowledgeDocument.bodyMarkdown, query)}
                      </small>
                    ) : null}
                  </span>
                  <span className="kind-label">{titleCase(knowledgeDocument.kind)}</span>
                  {index === 0 ? (
                    <ArrowRight aria-hidden="true" size={18} />
                  ) : null}
                </button>
              );
            })
          ) : (
            <div className="search-empty">
              <Command aria-hidden="true" size={24} />
              <strong>No exact result</strong>
              <span>
                Try a document title, code symbol, source name, or support topic.
              </span>
            </div>
          )}
        </div>

        <footer className="search-dialog-footer">
          <span>
            <kbd>↵</kbd> {enterAction}
          </span>
          <span>
            <kbd>esc</kbd> Close
          </span>
          <span className="sample-note">
            {workspaceName} · {scopeLabel}
          </span>
        </footer>
      </section>
    </div>
  );
}
