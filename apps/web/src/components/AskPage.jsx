import { Sparkle } from "@phosphor-icons/react";
import { AskComposer } from "./AskComposer.jsx";
import { StatePanel } from "./StatePanel.jsx";

export function AskPage({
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
}) {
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
      </header>

      {error ? (
        <StatePanel
          actionLabel="Ask again"
          description={error}
          kind="error"
          onAction={() => onAsk(question, scope)}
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
