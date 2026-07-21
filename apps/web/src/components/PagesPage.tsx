import {
  ArrowRight,
  BookOpenText,
  CheckCircle,
  Clock,
  Plus,
  WarningCircle,
} from "@phosphor-icons/react";
import { DEFAULT_PAGE_ANSWER_DETAIL, type AnswerDetail } from "../answer-detail";
import type {
  KnowledgeCitation,
  KnowledgePage as KnowledgePageModel,
  KnowledgePageSummary,
  KnowledgeScope,
} from "../contracts";
import { formatKnowledgeDateTime, titleCase } from "../knowledge-utils";
import { AskComposer } from "./AskComposer";
import { CitationCard, linkAnswerCitations } from "./AnswerPage";
import { Markdown } from "./Markdown";
import { StatePanel } from "./StatePanel";

export interface SavedPageListProps {
  emptyDescription?: string;
  limit?: number;
  onOpenPage: (pageId: string) => void;
  pages: readonly KnowledgePageSummary[];
}

export function SavedPageList({
  emptyDescription = "Create a page from a question you want to return to.",
  limit,
  onOpenPage,
  pages,
}: SavedPageListProps) {
  const visiblePages = limit !== undefined && Number.isFinite(limit)
    ? pages.slice(0, limit)
    : pages;

  if (visiblePages.length === 0) {
    return (
      <div className="page-list-empty" role="status">
        <BookOpenText aria-hidden="true" size={21} />
        <span>
          <strong>No generated pages yet</strong>
          <small>{emptyDescription}</small>
        </span>
      </div>
    );
  }

  return (
    <div className="page-list" data-testid="page-list">
      {visiblePages.map((page) => (
        <button
          className="page-list-row"
          data-page-id={page.id}
          key={page.id}
          onClick={() => onOpenPage(page.id)}
          type="button"
        >
          <span className="page-list-icon">
            <BookOpenText aria-hidden="true" size={20} />
          </span>
          <span className="page-list-copy">
            <strong>{page.title}</strong>
            <small>
              {page.scope.label} · {formatKnowledgeDateTime(page.createdAt)}
            </small>
          </span>
          <ArrowRight aria-hidden="true" size={18} />
        </button>
      ))}
    </div>
  );
}

export interface PagesPageProps {
  error: string;
  onCreatePage: () => void;
  onOpenPage: (pageId: string) => void;
  onRetry: () => void;
  pages: readonly KnowledgePageSummary[];
  status: "error" | "loading" | "ready";
}

export function PagesPage({
  error,
  onCreatePage,
  onOpenPage,
  onRetry,
  pages,
  status,
}: PagesPageProps) {
  return (
    <main className="pages-page">
      <header className="catalog-header pages-header">
        <span className="catalog-icon">
          <BookOpenText aria-hidden="true" size={25} weight="duotone" />
        </span>
        <div>
          <h1>Pages</h1>
          <p>
            Reopen useful, cited answers without asking the same question again.
            Source evidence remains authoritative.
          </p>
        </div>
        <button className="primary-button pages-create-button" onClick={onCreatePage} type="button">
          <Plus aria-hidden="true" size={17} />
          Create page
        </button>
      </header>

      {status === "loading" ? (
        <StatePanel
          description="Loading the pages available to your current identity…"
          kind="loading"
          title="Opening pages"
        />
      ) : status === "error" ? (
        <StatePanel
          actionLabel="Try again"
          description={error}
          kind="error"
          onAction={onRetry}
          title="Pages could not be loaded"
        />
      ) : (
        <SavedPageList onOpenPage={onOpenPage} pages={pages} />
      )}
    </main>
  );
}

export interface CreatePagePageProps {
  answerDetail?: AnswerDetail;
  disabled?: boolean;
  error: string;
  onCreate: (
    question: string,
    scope: KnowledgeScope,
    detail: AnswerDetail,
  ) => Promise<void> | void;
  onAnswerDetailChange?: (detail: AnswerDetail) => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  pending: boolean;
  scope: KnowledgeScope;
  scopes: readonly KnowledgeScope[];
}

export function CreatePagePage({
  answerDetail = DEFAULT_PAGE_ANSWER_DETAIL,
  disabled = false,
  error,
  onCreate,
  onAnswerDetailChange,
  onScopeChange,
  pending,
  scope,
  scopes,
}: CreatePagePageProps) {
  if (disabled) {
    return (
      <main className="create-page-page ask-page" data-testid="page-create">
        <StatePanel
          description="Reconnect the retrieval service before generating a durable, cited page."
          kind="error"
          title="Page creation is unavailable"
        />
      </main>
    );
  }

  return (
    <main className="create-page-page ask-page" data-testid="page-create">
      <header className="ask-page-header">
        <span className="answer-kicker">
          <BookOpenText aria-hidden="true" size={18} weight="fill" />
          Create a page
        </span>
        <h1>What should this page explain?</h1>
        <p>
          Ask once and save the grounded result as a page. It remains a generated
          view of its citations, never a new source of evidence.
        </p>
      </header>

      {error ? (
        <div className="page-create-error" role="alert">
          <WarningCircle aria-hidden="true" size={20} />
          <span>
            <strong>This page was not created</strong>
            <small>{error}</small>
          </span>
        </div>
      ) : null}

      <AskComposer
        autoFocus
        detail={answerDetail}
        disabled={pending}
        initialQuestion=""
        label="Generate from evidence"
        onAsk={onCreate}
        {...(onAnswerDetailChange ? { onDetailChange: onAnswerDetailChange } : {})}
        onScopeChange={onScopeChange}
        pendingLabel="Creating page…"
        placeholder="Describe the durable explanation, guide, or overview you need…"
        scope={scope}
        scopes={scopes}
        submitLabel="Create page"
        textareaLabel="Page question"
      />

      <div className="page-create-note">
        <CheckCircle aria-hidden="true" size={18} weight="fill" />
        <span>
          The page is created only when the selected scope contains enough
          accessible evidence to support citations.
        </span>
      </div>
    </main>
  );
}

export interface KnowledgePageProps {
  page: KnowledgePageModel;
  onOpenCitation?: (citation: KnowledgeCitation) => void;
  onOpenDocument?: (documentId: string) => void;
}

export function KnowledgePage({
  page,
  onOpenCitation,
  onOpenDocument,
}: KnowledgePageProps) {
  return (
    <main className="answer-page knowledge-page" data-testid="page-reader">
      <header className="answer-header">
        <span className="answer-kicker">
          <BookOpenText aria-hidden="true" size={18} weight="fill" />
          Generated page
        </span>
        <h1>{page.title}</h1>
        <p className="page-origin-question">Created from: {page.question}</p>
        <div className="answer-meta">
          <span>{page.scope.label}</span>
          <span>{titleCase(page.detail || "balanced")} detail</span>
          <span>{formatKnowledgeDateTime(page.createdAt)}</span>
          <span>
            {page.citations.length} {page.citations.length === 1 ? "citation" : "citations"}
          </span>
        </div>
      </header>

      <div className="answer-layout">
        <article className="answer-main">
          {page.insufficientEvidence ? (
            <div className="insufficient-evidence">
              <WarningCircle aria-hidden="true" size={23} />
              <div>
                <strong>Supporting evidence is no longer fully accessible</strong>
                <span>
                  The saved text and citation snapshots are hidden because your
                  current access no longer covers every supporting source.
                </span>
              </div>
            </div>
          ) : (
            <div className="answer-supported">
              <CheckCircle aria-hidden="true" size={19} weight="fill" />
              <span>
                Generated once from permission-allowed evidence; citations are
                rechecked whenever this page is opened.
              </span>
            </div>
          )}

          <div className="answer-markdown canonical-markdown" data-testid="page-body">
            <Markdown>
              {linkAnswerCitations(page.bodyMarkdown, page.citations)}
            </Markdown>
          </div>

          <section
            aria-labelledby="page-evidence-heading"
            className="answer-citations"
            data-testid="page-citations"
          >
            <div className="section-heading-row">
              <div>
                <h2 id="page-evidence-heading">Sources</h2>
                <p>Inspect the evidence behind this generated page.</p>
              </div>
            </div>
            {page.insufficientEvidence ? (
              <div className="citation-empty">
                No citation is currently available for this page.
              </div>
            ) : (
              <div className="citation-list">
                {page.citations.map((citation) => (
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
        </article>

        <aside className="answer-context" aria-label="Page context">
          <div className="context-card">
            <span>Scope</span>
            <strong>{page.scope.label}</strong>
            <small>
              {page.scope.type === "workspace"
                ? "Generated across the sources allowed for your workspace identity"
                : `${titleCase(page.scope.type)}-bounded generation`}
            </small>
          </div>
          <div className="context-card">
            <span>Page type</span>
            <strong>Saved cited answer</strong>
            <small>
              This page is a durable presentation. It is not indexed as source evidence.
            </small>
          </div>
          <div className="context-card">
            <span>Created</span>
            <strong>{formatKnowledgeDateTime(page.createdAt)}</strong>
            <small>
              <Clock aria-hidden="true" size={13} /> Evidence access is checked on open.
            </small>
          </div>
        </aside>
      </div>
    </main>
  );
}
