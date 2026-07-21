import {
  ArrowSquareOut,
  BracketsCurly,
  Check,
  Copy,
  FileText,
  List,
} from "@phosphor-icons/react";
import { useState } from "react";
import type { ToastTone } from "./Toast";

type AgentFormat = "json" | "markdown";

export interface AgentSubject {
  id: string;
  name?: string;
  question?: string;
  title?: string;
}

interface AgentViewBaseProps {
  canonicalPath?: string;
  json: string;
  markdown: string;
  onCopied: (message: string, tone: ToastTone) => void;
  onShowPage: () => void;
  subject: AgentSubject;
}

export type AgentSourceActionProps =
  | {
      sourceLocator: string;
      onOpenSourceLocator: () => void;
      onOpenSource?: () => void;
    }
  | {
      sourceLocator?: never;
      onOpenSourceLocator?: never;
      onOpenSource: () => void;
    };

export type AgentViewProps = AgentViewBaseProps & AgentSourceActionProps;

export function AgentView(props: AgentViewProps) {
  const {
    canonicalPath,
    subject,
    json,
    markdown,
    onCopied,
    onShowPage,
  } = props;
  const [format, setFormat] = useState<AgentFormat>("markdown");
  const content = format === "markdown" ? markdown : json;
  const title = subject.title || subject.name || subject.question || subject.id;
  const hasSourceLocator = "sourceLocator" in props;

  async function copyContext() {
    try {
      await navigator.clipboard.writeText(content);
      onCopied("Agent context copied", "success");
    } catch {
      onCopied("Copy unavailable in this browser", "error");
    }
  }

  return (
    <section className="agent-view">
      <header className="agent-view-header">
        <div>
          <span className="agent-view-kicker">
            <BracketsCurly aria-hidden="true" size={18} />
            Machine-readable context
          </span>
          <h1>{title}</h1>
          <p>
            The same content, stable identifiers, scope, authority, and evidence
            exposed by the human page.
          </p>
        </div>
        <div className="agent-actions">
          <button className="secondary-button" onClick={onShowPage} type="button">
            <List aria-hidden="true" size={17} />
            View page
          </button>
          {hasSourceLocator ? (
            <button
              className="secondary-button"
              onClick={props.onOpenSourceLocator}
              type="button"
            >
              <FileText aria-hidden="true" size={17} />
              Source path
            </button>
          ) : (
            <button
              className="secondary-button"
              onClick={props.onOpenSource}
              type="button"
            >
              <ArrowSquareOut aria-hidden="true" size={17} />
              Open source
            </button>
          )}
          <button
            className="primary-button"
            onClick={copyContext}
            type="button"
          >
            <Copy aria-hidden="true" size={17} />
            Copy context
          </button>
        </div>
      </header>

      <div className="agent-meta-row">
        <span className="agent-uri">{canonicalPath || `/documents/${subject.id}`}</span>
        <div aria-label="Context format" className="format-switch" role="group">
          <button
            aria-pressed={format === "markdown"}
            className={format === "markdown" ? "is-active" : ""}
            onClick={() => setFormat("markdown")}
            type="button"
          >
            <FileText aria-hidden="true" size={16} />
            Markdown
          </button>
          <button
            aria-pressed={format === "json"}
            className={format === "json" ? "is-active" : ""}
            onClick={() => setFormat("json")}
            type="button"
          >
            <BracketsCurly aria-hidden="true" size={16} />
            JSON
          </button>
        </div>
      </div>

      <div className="code-panel">
        <div className="code-panel-title">
          <span>
            <Check aria-hidden="true" size={15} />
            Authority and provenance included
          </span>
          <button
            aria-label="Copy context"
            className="icon-button code-copy"
            onClick={copyContext}
            type="button"
          >
            <Copy aria-hidden="true" size={17} />
          </button>
        </div>
        <pre>
          <code>{content}</code>
        </pre>
      </div>

      <aside className="agent-usage-note">
        <strong>Designed for retrieval</strong>
        <p>
          Stable document IDs and explicit source links make this context safe
          to cite, cache, and refresh without relying on page layout.
        </p>
      </aside>
    </section>
  );
}
