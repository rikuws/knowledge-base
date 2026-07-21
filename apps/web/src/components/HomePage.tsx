import { ArrowRight, LockKey, Quotes, ShieldCheck } from "@phosphor-icons/react";
import type { AnswerDetail } from "../answer-detail";
import type { KnowledgePageSummary, KnowledgeScope } from "../contracts";
import { AskComposer } from "./AskComposer";
import type { AskHandler } from "./AskComposer";
import { SavedPageList } from "./PagesPage";

type PageListStatus = "error" | "idle" | "loading" | "ready";

interface HomeWorkspace {
  name: string;
}

export interface HomePageProps {
  answerDetail: AnswerDetail;
  onAnswerDetailChange: (detail: AnswerDetail) => void;
  onAsk: AskHandler;
  onCreatePage: () => void;
  onOpenPage: (id: string) => void;
  onRetryPages: () => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  pages: readonly KnowledgePageSummary[];
  pagesError: string;
  pagesStatus: PageListStatus;
  scope: KnowledgeScope;
  scopes: readonly KnowledgeScope[];
  suggestedQuestions: readonly string[];
  workspace: HomeWorkspace;
}

export function HomePage({
  answerDetail,
  onAsk,
  onAnswerDetailChange,
  onCreatePage,
  onOpenPage,
  onScopeChange,
  pages,
  pagesError,
  pagesStatus,
  onRetryPages,
  scope,
  scopes,
  suggestedQuestions,
  workspace,
}: HomePageProps) {
  return (
    <main className="home-page lean-home-page">
      <header className="home-header retrieval-home-header lean-home-header">
        <div className="home-hero-copy">
          <span className="home-date">{workspace.name}</span>
          <h1>Ask what your team knows.</h1>
          <p>
            Get a focused answer grounded in the documents, conversations, and
            code you are allowed to access.
          </p>
          <AskComposer
            detail={answerDetail}
            initialQuestion=""
            onAsk={onAsk}
            onDetailChange={onAnswerDetailChange}
            onScopeChange={onScopeChange}
            scope={scope}
            scopes={scopes}
            suggestedQuestions={suggestedQuestions}
          />
          <ul aria-label="Answer guarantees" className="answer-guarantees home-trust-row">
            <li><Quotes aria-hidden="true" size={17} /> Sources cited</li>
            <li><LockKey aria-hidden="true" size={17} /> Access respected</li>
            <li><ShieldCheck aria-hidden="true" size={17} /> Uncertain answers stop</li>
          </ul>
        </div>
      </header>

      <section className="home-section home-pages">
        <div className="section-heading-row">
          <div>
            <h2>Pages</h2>
            <p>Generate a cited answer once, then return to it whenever you need it.</p>
          </div>
          <button className="text-link" onClick={onCreatePage} type="button">
            Create page <ArrowRight aria-hidden="true" size={15} />
          </button>
        </div>
        {pagesStatus === "loading" ? (
          <div aria-busy="true" className="page-list-state" role="status">
            Loading your pages…
          </div>
        ) : pagesStatus === "error" ? (
          <div className="page-list-state is-error" role="alert">
            <span>{pagesError}</span>
            <button className="secondary-button" onClick={onRetryPages} type="button">
              Try again
            </button>
          </div>
        ) : (
          <SavedPageList limit={5} onOpenPage={onOpenPage} pages={pages} />
        )}
      </section>
    </main>
  );
}
