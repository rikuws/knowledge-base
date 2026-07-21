import {
  ArrowLeft,
  ArrowRight,
  CalendarBlank,
  FileText,
  FolderSimple,
  PlugsConnected,
  UserCircle,
} from "@phosphor-icons/react";
import type { AnswerDetail } from "../answer-detail";
import type { KnowledgeProject, KnowledgeScope } from "../contracts";
import { formatKnowledgeDate, titleCase } from "../knowledge-utils";
import { AskComposer } from "./AskComposer";
import type { AskHandler, ScopedAskHandler } from "./AskComposer";
import { DocumentIcon } from "./DocumentIcon";
import { Markdown } from "./Markdown";

export interface ProjectsPageProps {
  onAsk: ScopedAskHandler;
  onOpenProject: (id: string) => void;
  projects: readonly KnowledgeProject[];
}

export function ProjectsPage({
  onAsk,
  onOpenProject,
  projects,
}: ProjectsPageProps) {
  return (
    <main className="projects-page catalog-page">
      <header className="catalog-header">
        <span className="catalog-icon">
          <FolderSimple size={27} weight="duotone" />
        </span>
        <div>
          <h1>Projects</h1>
          <p>Curated retrieval scopes for work that crosses documents and sources.</p>
        </div>
      </header>

      {projects.length > 0 ? (
        <div className="project-grid">
          {projects.map((project) => (
            <article className="project-card" key={project.id}>
              <header>
                <span className={`project-status ${project.status}`}>{titleCase(project.status)}</span>
                <FolderSimple aria-hidden="true" size={22} />
              </header>
              <h2>{project.name}</h2>
              <Markdown allowLinks={false} as="p" inline>
                {project.summary}
              </Markdown>
              <dl>
                <div>
                  <dt>Evidence</dt>
                  <dd>{project.documentIds.length || project.documents.length} documents</dd>
                </div>
                <div>
                  <dt>Sources</dt>
                  <dd>{project.sourceIds.length || "Inherited"}</dd>
                </div>
              </dl>
              <div className="project-card-actions">
                <button
                  className="secondary-button"
                  onClick={() => onAsk("What should I know about this project?", {
                    type: "project",
                    id: project.id,
                    label: project.name,
                  })}
                  type="button"
                >
                  Ask project
                </button>
                <button className="text-link" onClick={() => onOpenProject(project.id)} type="button">
                  Open scope <ArrowRight size={15} />
                </button>
              </div>
            </article>
          ))}
        </div>
      ) : (
        <section className="project-empty">
          <FolderSimple aria-hidden="true" size={28} />
          <div>
            <h2>No project scopes yet</h2>
            <p>
              Projects should group real documents and sources for a bounded body of work. None have been configured, so the UI does not manufacture one.
            </p>
          </div>
        </section>
      )}
    </main>
  );
}

export interface ProjectPageProps {
  answerDetail: AnswerDetail;
  onAnswerDetailChange: (detail: AnswerDetail) => void;
  onAsk: AskHandler;
  onBack: () => void;
  onOpenDocument: (id: string) => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  project: KnowledgeProject;
  scopes: readonly KnowledgeScope[];
}

export function ProjectPage({
  answerDetail,
  onAsk,
  onAnswerDetailChange,
  onBack,
  onOpenDocument,
  onScopeChange,
  project,
  scopes,
}: ProjectPageProps) {
  const scope: KnowledgeScope = {
    type: "project",
    id: project.id,
    label: project.name,
  };
  return (
    <main className="project-page">
      <button className="breadcrumb-back" onClick={onBack} type="button">
        <ArrowLeft size={16} /> Projects
      </button>
      <header className="project-hero">
        <div>
          <span className={`project-status ${project.status}`}>{titleCase(project.status)}</span>
          <h1>{project.name}</h1>
          <Markdown as="p" inline>{project.summary}</Markdown>
        </div>
        <FolderSimple aria-hidden="true" size={72} weight="duotone" />
      </header>

      <dl className="page-fact-strip project-facts">
        <div>
          <dt><UserCircle size={15} /> Owner</dt>
          <dd>{project.ownerName || "Not assigned"}</dd>
        </div>
        <div>
          <dt><FileText size={15} /> Documents</dt>
          <dd>{project.documents.length || project.documentIds.length}</dd>
        </div>
        <div>
          <dt><PlugsConnected size={15} /> Sources</dt>
          <dd>{project.sourceIds.length || "Inherited"}</dd>
        </div>
        <div>
          <dt><CalendarBlank size={15} /> Target</dt>
          <dd>{formatKnowledgeDate(project.targetDate, "Not scheduled")}</dd>
        </div>
      </dl>

      <AskComposer
        detail={answerDetail}
        initialQuestion=""
        onAsk={onAsk}
        onDetailChange={onAnswerDetailChange}
        onScopeChange={onScopeChange}
        scope={scope}
        scopes={scopes}
        suggestedQuestions={[
          "What changed recently in this project?",
          "Which evidence affects this project?",
          "Where are the largest knowledge gaps?",
        ]}
      />

      <section className="home-section project-evidence">
        <div className="section-heading-row">
          <div>
            <h2>Included evidence</h2>
            <p>Documents explicitly available to this project scope.</p>
          </div>
        </div>
        <div className="document-list">
          {project.documents.map((document, index) => (
            <button
              className="document-list-row"
              key={document.id}
              onClick={() => onOpenDocument(document.id)}
              type="button"
            >
              <span className="document-index">{String(index + 1).padStart(2, "0")}</span>
              <span className="catalog-row-icon"><DocumentIcon kind={document.kind} size={20} /></span>
              <span className="document-row-copy">
                <strong>{document.title}</strong>
                <small>{document.summary}</small>
              </span>
              <span className={`authority-chip ${document.authority}`}>{titleCase(document.authority)}</span>
              <ArrowRight aria-hidden="true" size={18} />
            </button>
          ))}
          {project.documents.length === 0 ? (
            <div className="knowledge-empty-row">
              <FileText aria-hidden="true" size={20} />
              <span>
                <strong>No evidence is attached yet</strong>
                <small>Add source-backed documents before relying on this scope for answers.</small>
              </span>
            </div>
          ) : null}
        </div>
      </section>
    </main>
  );
}
