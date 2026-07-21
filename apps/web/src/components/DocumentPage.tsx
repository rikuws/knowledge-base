import {
  ArrowLeft,
  ArrowRight,
  CalendarBlank,
  FileCode,
  PlugsConnected,
  Tag,
  UserCircle,
} from "@phosphor-icons/react";
import type { AnswerDetail } from "../answer-detail";
import type {
  KnowledgeDocument,
  KnowledgeScope,
  KnowledgeSource,
} from "../contracts";
import { titleCase } from "../knowledge-utils";
import { AskComposer } from "./AskComposer";
import type { AskHandler } from "./AskComposer";
import { DocumentIcon } from "./DocumentIcon";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import { Markdown } from "./Markdown";

export interface SourceLocatorTarget {
  intent: "reference" | "source";
  kind?: "image" | "link";
  locator: string;
  title: string;
}

interface RepositoryReference {
  kind: "image" | "link";
  locator: string;
  title: string;
}

export interface DocumentPageProps {
  answerDetail: AnswerDetail;
  document: KnowledgeDocument;
  onAnswerDetailChange: (detail: AnswerDetail) => void;
  onAsk: AskHandler;
  onBack: () => void;
  onOpenDocument: (id: string) => void;
  onOpenSourceLocator: (target: SourceLocatorTarget) => void;
  onOpenSources: () => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  related: readonly KnowledgeDocument[];
  scope: KnowledgeScope;
  scopes: readonly KnowledgeScope[];
  source?: KnowledgeSource;
}

export function DocumentPage({
  answerDetail,
  document,
  onAsk,
  onAnswerDetailChange,
  onBack,
  onOpenDocument,
  onOpenSourceLocator,
  onOpenSources,
  onScopeChange,
  related,
  scope,
  scopes,
  source,
}: DocumentPageProps) {
  const hasContext = Boolean(source || document.tags.length > 0);
  const sourceLocator = document.sourceLocator;

  return (
    <main className="document-page lean-document-page">
      <button className="breadcrumb-back" onClick={onBack} type="button">
        <ArrowLeft aria-hidden="true" size={16} /> Browse knowledge
      </button>

      <header className="document-hero">
        <div className="document-hero-copy">
          <span className="document-eyebrow">
            <DocumentIcon kind={document.kind} size={17} /> {titleCase(document.kind)}
          </span>
          <h1>{document.title}</h1>
          <Markdown as="p" inline>{document.summary}</Markdown>
          <div className="document-hero-actions">
            {sourceLocator ? (
              <button
                className="secondary-button"
                onClick={() => onOpenSourceLocator({
                  intent: "source",
                  locator: sourceLocator,
                  title: document.title,
                })}
                type="button"
              >
                <FileCode aria-hidden="true" size={17} /> View source path
              </button>
            ) : null}
          </div>
        </div>
        <span className="document-hero-icon">
          <DocumentIcon kind={document.kind} size={72} weight="duotone" />
        </span>
      </header>

      <dl className="page-fact-strip document-facts lean-document-facts">
        <div>
          <dt>Trust</dt>
          <dd><KnowledgeStateBadge value={document} /></dd>
        </div>
        <div>
          <dt><CalendarBlank aria-hidden="true" size={15} /> Freshness</dt>
          <dd>{document.freshness.label}</dd>
        </div>
        <div>
          <dt><UserCircle aria-hidden="true" size={15} /> Owner</dt>
          <dd>{document.owner?.name || "No owner"}</dd>
        </div>
        <div>
          <dt><FileCode aria-hidden="true" size={15} /> Source</dt>
          <dd>{document.sourceLocator || "Not recorded"}</dd>
        </div>
      </dl>

      <div className={`document-layout ${hasContext ? "" : "is-single-column"}`}>
        <article className="document-main">
          <AskComposer
            compact
            detail={answerDetail}
            initialQuestion=""
            onAsk={onAsk}
            onDetailChange={onAnswerDetailChange}
            onScopeChange={onScopeChange}
            scope={scope}
            scopes={scopes}
          />

          <section className="canonical-document" aria-labelledby="canonical-document-heading">
            <div className="canonical-heading">
              <div>
                <span>Source-backed knowledge</span>
                <h2 id="canonical-document-heading">Knowledge page</h2>
              </div>
              <KnowledgeStateBadge value={document} />
            </div>
            <div className="canonical-markdown">
              {document.bodyMarkdown ? (
                <Markdown
                  onRepositoryReference={(reference: RepositoryReference) =>
                    onOpenSourceLocator({ ...reference, intent: "reference" })
                  }
                  {...(sourceLocator ? { sourceLocator } : {})}
                >
                  {document.bodyMarkdown}
                </Markdown>
              ) : (
                <p>{document.summary}</p>
              )}
            </div>
          </section>

          {related.length > 0 ? (
            <section className="related-knowledge">
              <div className="section-heading-row">
                <div>
                  <h2>Connected knowledge</h2>
                  <p>Other source documents returned with this evidence.</p>
                </div>
              </div>
              <div className="document-list">
                {related.map((item) => (
                  <button
                    className="document-list-row"
                    key={item.id}
                    onClick={() => onOpenDocument(item.id)}
                    type="button"
                  >
                    <span className="catalog-row-icon"><DocumentIcon kind={item.kind} size={20} /></span>
                    <span className="document-row-copy">
                      <strong>{item.title}</strong>
                      <small>{item.summary}</small>
                    </span>
                    <span className="kind-label">{titleCase(item.kind)}</span>
                    <ArrowRight aria-hidden="true" size={17} />
                  </button>
                ))}
              </div>
            </section>
          ) : null}
        </article>

        {hasContext ? (
          <aside className="document-context" aria-label="Document context">
            {source ? (
              <section className="context-card">
                <span>Connected source</span>
                <strong>{source.name}</strong>
                <small>{`${titleCase(source.health)} · ${source.permission}`}</small>
                <button className="text-link" onClick={onOpenSources} type="button">
                  <PlugsConnected aria-hidden="true" size={15} /> Source details
                </button>
              </section>
            ) : null}
            {document.tags.length > 0 ? (
              <section className="context-card">
                <span><Tag aria-hidden="true" size={14} /> Topics</span>
                <div className="document-tags">
                  {document.tags.map((tag) => <em key={tag}>{tag}</em>)}
                </div>
              </section>
            ) : null}
          </aside>
        ) : null}
      </div>
    </main>
  );
}
