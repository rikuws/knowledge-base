import {
  FunnelSimple,
  MagnifyingGlass,
} from "@phosphor-icons/react";
import { useEffect, useMemo, useState } from "react";
import type { DocumentKind, KnowledgeDocument } from "../contracts";
import {
  formatKnowledgeDate,
  isCuratedKnowledgeDocument,
  titleCase,
} from "../knowledge-utils";
import { DocumentIcon } from "./DocumentIcon";
import { KnowledgeStateBadge } from "./KnowledgeStateBadge";
import { Markdown } from "./Markdown";

const PAGE_SIZE = 50;

type CatalogTrustFilter = "all" | "needs-review" | "verified";
export type CatalogKind = DocumentKind | "all" | "knowledge";
const CATALOG_KINDS = [
  "all",
  "code",
  "conversation",
  "issue",
  "knowledge",
  "markdown",
  "other",
  "page",
  "plain-text",
] as const satisfies readonly CatalogKind[];
const CATALOG_TRUST_FILTERS = [
  "all",
  "needs-review",
  "verified",
] as const satisfies readonly CatalogTrustFilter[];

function isCatalogTrustFilter(value: string): value is CatalogTrustFilter {
  return CATALOG_TRUST_FILTERS.some((filter) => filter === value);
}

export function isCatalogKind(value: string): value is CatalogKind {
  return CATALOG_KINDS.some((kind) => kind === value);
}

export interface CatalogPageProps {
  documents: readonly KnowledgeDocument[];
  kind?: CatalogKind;
  loadingMore?: boolean;
  onKindChange: (kind: CatalogKind) => void;
  onLoadMore?: () => void;
  onSelectDocument: (id: string) => void;
  total?: number;
}

export function CatalogPage({
  documents,
  kind = "knowledge",
  loadingMore = false,
  onKindChange,
  onLoadMore,
  onSelectDocument,
  total = documents.length,
}: CatalogPageProps) {
  const [query, setQuery] = useState("");
  const [status, setStatus] = useState<CatalogTrustFilter>("all");
  const [visibleLimit, setVisibleLimit] = useState(PAGE_SIZE);
  const kinds = useMemo(
    () => [...new Set(documents.map((document) => document.kind))].sort(),
    [documents],
  );
  const filtered = useMemo(() => {
    const normalized = query.trim().toLocaleLowerCase("en");
    return documents.filter((document) => {
      const matchesKind =
        kind === "all" ||
        (kind === "knowledge" && isCuratedKnowledgeDocument(document)) ||
        document.kind === kind;
      const matchesQuery =
        !normalized ||
        `${document.title} ${document.summary} ${document.tags.join(" ")} ${document.owner?.name || ""}`
          .toLocaleLowerCase("en")
          .includes(normalized);
      const needsReview =
        document.authority === "needs-review" || document.freshness.status === "stale";
      const matchesStatus =
        status === "all" ||
        (status === "needs-review" ? needsReview : !needsReview);
      return matchesKind && matchesQuery && matchesStatus;
    });
  }, [documents, kind, query, status]);

  useEffect(() => setVisibleLimit(PAGE_SIZE), [kind, query, status]);

  const visibleDocuments = filtered.slice(0, visibleLimit);
  const visibleKindLabel =
    kind === "knowledge"
      ? "Source documents"
      : kind === "all"
        ? "All indexed records"
        : titleCase(kind);
  const canShowMore = visibleDocuments.length < filtered.length;
  const canLoadMore = documents.length < total;

  return (
    <main className="catalog-page lean-catalog-page">
      <header className="catalog-header">
        <span className="catalog-icon">
          <DocumentIcon
            kind={kind === "knowledge" ? "markdown" : kind === "all" ? "other" : kind}
            size={26}
            weight="duotone"
          />
        </span>
        <div>
          <h1>{visibleKindLabel}</h1>
          <p>Inspect indexed source evidence directly. Code stays searchable without crowding the default catalog.</p>
        </div>
      </header>

      <div className="catalog-toolbar">
        <label className="catalog-search">
          <MagnifyingGlass aria-hidden="true" size={18} />
          <span className="sr-only">Filter loaded documents</span>
          <input
            onChange={(event) => setQuery(event.target.value)}
            placeholder="Filter loaded documents by title, topic, or owner…"
            value={query}
          />
        </label>
        <label className="status-filter">
          <FunnelSimple aria-hidden="true" size={17} />
          <span>Type</span>
          <select
            onChange={(event) => {
              if (isCatalogKind(event.target.value)) onKindChange(event.target.value);
            }}
            value={kind}
          >
            <option value="knowledge">Source documents</option>
            <option value="all">All indexed records</option>
            {kinds.map((item) => (
              <option key={item} value={item}>{titleCase(item)}</option>
            ))}
          </select>
        </label>
        <label className="status-filter">
          <FunnelSimple aria-hidden="true" size={17} />
          <span>Trust</span>
          <select
            onChange={(event) => {
              if (isCatalogTrustFilter(event.target.value)) {
                setStatus(event.target.value);
              }
            }}
            value={status}
          >
            <option value="all">All</option>
            <option value="verified">Ready to use</option>
            <option value="needs-review">Needs review</option>
          </select>
        </label>
        <span className="catalog-count" role="status">
          {filtered.length} matching · {documents.length} of {total} loaded
        </span>
      </div>

      <div className="catalog-table catalog-table-scroll">
        <table className="catalog-data-table">
          <thead>
            <tr>
              <th scope="col">Document</th>
              <th scope="col">Trust</th>
              <th data-mobile-hidden="true" scope="col">Owner</th>
              <th data-mobile-hidden="true" scope="col">Updated</th>
            </tr>
          </thead>
          <tbody>
            {visibleDocuments.map((document) => (
              <tr key={document.id}>
                <th scope="row">
                  <button
                    className="catalog-document-link"
                    onClick={() => onSelectDocument(document.id)}
                    type="button"
                  >
                    <span className="catalog-row-icon">
                      <DocumentIcon kind={document.kind} size={20} />
                    </span>
                    <span>
                      <strong>{document.title}</strong>
                      <Markdown allowLinks={false} as="small" inline>{document.summary}</Markdown>
                      <em>{titleCase(document.kind)}</em>
                    </span>
                  </button>
                </th>
                <td><KnowledgeStateBadge value={document} /></td>
                <td className="catalog-owner" data-mobile-hidden="true">
                  {document.owner?.name || <span className="muted-value">No owner</span>}
                </td>
                <td className="catalog-updated" data-mobile-hidden="true">
                  {formatKnowledgeDate(document.updatedAt)}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {filtered.length === 0 ? (
        <div className="catalog-empty">
          <MagnifyingGlass aria-hidden="true" size={24} />
          <strong>No matching knowledge</strong>
          <span>Try another type, trust state, or search term.</span>
        </div>
      ) : null}

      {canShowMore || canLoadMore ? (
        <div className="catalog-pagination">
          {canShowMore ? (
            <button
              className="secondary-button"
              onClick={() => setVisibleLimit((current) => current + PAGE_SIZE)}
              type="button"
            >
              Show more results
            </button>
          ) : null}
          {canLoadMore ? (
            <button
              className="secondary-button"
              disabled={loadingMore}
              onClick={onLoadMore}
              type="button"
            >
              {loadingMore ? "Loading more…" : "Load more indexed records"}
            </button>
          ) : null}
        </div>
      ) : null}
    </main>
  );
}
