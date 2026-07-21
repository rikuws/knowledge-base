import { Sparkle } from "@phosphor-icons/react";
import type { AnswerDetail } from "../answer-detail";
import type { KnowledgeScope } from "../contracts";
import { AskComposer } from "./AskComposer";
import type { AskHandler } from "./AskComposer";
import { StatePanel } from "./StatePanel";

export interface AskPageProps {
  answerSynthesis?: string;
  answerDetail: AnswerDetail;
  error: string;
  loading: boolean;
  onAsk: AskHandler;
  onAnswerDetailChange: (detail: AnswerDetail) => void;
  onScopeChange: (scope: KnowledgeScope) => void;
  question: string;
  scope: KnowledgeScope;
  scopes: readonly KnowledgeScope[];
  suggestedQuestions: readonly string[];
}

export function AskPage({
  answerSynthesis,
  answerDetail,
  error,
  loading,
  onAsk,
  onAnswerDetailChange,
  onScopeChange,
  question,
  scope,
  scopes,
  suggestedQuestions,
}: AskPageProps) {
  return (
    <main className="ask-page">
      <header className="ask-page-header">
        <span className="answer-kicker">
          <Sparkle aria-hidden="true" size={18} weight="fill" /> Ask the knowledge base
        </span>
        <h1>{question || "Start with a question"}</h1>
        <p>
          Retrieval stays inside the selected scope and your existing source permissions. Every supported answer includes inspectable evidence.
        </p>
        {answerSynthesis?.startsWith("copilot-cli:") ? (
          <p role="note">
            <strong>Demo inference:</strong> the local organization-sanctioned GitHub Copilot CLI sends your question and permission-filtered evidence to remote GitHub Copilot inference. Citations and evidence sufficiency are still validated here.
          </p>
        ) : null}
      </header>

      {error ? (
        <StatePanel
          actionLabel="Ask again"
          description={error}
          kind="error"
          onAction={() => void onAsk(question, scope, answerDetail)}
          title="The answer could not be prepared"
        />
      ) : loading ? (
        <section aria-busy="true" aria-live="polite" className="answer-loading">
          <div className="retrieval-pulse" />
          <div>
            <strong>Searching {scope.label}</strong>
            <span>Checking permissions, ranking evidence, and preparing citations…</span>
          </div>
          <div className="answer-skeleton">
            <span />
            <span />
            <span />
          </div>
        </section>
      ) : (
        <AskComposer
          autoFocus
          detail={answerDetail}
          initialQuestion={question}
          onAsk={onAsk}
          onDetailChange={onAnswerDetailChange}
          onScopeChange={onScopeChange}
          scope={scope}
          scopes={scopes}
          suggestedQuestions={suggestedQuestions}
        />
      )}
    </main>
  );
}
