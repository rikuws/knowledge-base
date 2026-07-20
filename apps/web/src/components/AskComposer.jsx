import { ArrowRight, Sparkle } from "@phosphor-icons/react";
import { useEffect, useId, useState } from "react";
import {
  ANSWER_DETAIL_OPTIONS,
  DEFAULT_ANSWER_DETAIL,
  normalizeAnswerDetail,
} from "../answer-detail.js";
import { scopeKey } from "../knowledge-utils.js";

export function AskComposer({
  autoFocus = false,
  compact = false,
  detail = DEFAULT_ANSWER_DETAIL,
  disabled = false,
  initialQuestion = "",
  label = "Ask with evidence",
  onAsk,
  onDetailChange = () => {},
  onScopeChange,
  pendingLabel = "Finding evidence…",
  placeholder = "Ask how something works, why it changed, or how to respond…",
  scope,
  scopes,
  submitLabel = "Ask question",
  suggestedQuestions = [],
  textareaLabel = "Question",
}) {
  const [question, setQuestion] = useState(initialQuestion);
  const detailControlId = useId();
  const selectedDetail = normalizeAnswerDetail(detail);

  useEffect(() => setQuestion(initialQuestion), [initialQuestion]);

  function submit(event) {
    event.preventDefault();
    if (!question.trim() || disabled) return;
    onAsk(question.trim(), scope, selectedDetail);
  }

  return (
    <div className={`ask-composer ${compact ? "is-compact" : ""}`}>
      <form onSubmit={submit}>
        <div className="ask-composer-label">
          <Sparkle aria-hidden="true" size={17} weight="fill" />
          <span>{label}</span>
        </div>
        <textarea
          aria-label={textareaLabel}
          autoFocus={autoFocus}
          disabled={disabled}
          onChange={(event) => setQuestion(event.target.value)}
          onKeyDown={(event) => {
            if ((event.metaKey || event.ctrlKey) && event.key === "Enter") {
              submit(event);
            }
          }}
          placeholder={placeholder}
          rows={compact ? 2 : 3}
          value={question}
        />
        <div className="ask-composer-actions">
          <div className="ask-composer-preferences">
            {scopes.length > 1 ? (
              <label className="scope-select">
                <span>Scope</span>
                <select
                  aria-label="Knowledge scope"
                  disabled={disabled}
                  onChange={(event) => {
                    const selected = scopes.find(
                      (item) => scopeKey(item) === event.target.value,
                    );
                    if (selected) onScopeChange(selected);
                  }}
                  value={scopeKey(scope)}
                >
                  {scopes.map((item) => (
                    <option key={scopeKey(item)} value={scopeKey(item)}>
                      {item.type === "project" ? `Project · ${item.label}` : item.label}
                    </option>
                  ))}
                </select>
              </label>
            ) : (
              <span className="scope-context">Searching {scope.label}</span>
            )}
            <fieldset className="answer-detail-control" disabled={disabled}>
              <legend className="sr-only">Answer detail</legend>
              <span aria-hidden="true" className="answer-detail-label">Detail</span>
              <div className="answer-detail-options">
                {ANSWER_DETAIL_OPTIONS.map((option) => (
                  <label className="answer-detail-option" key={option.value}>
                    <input
                      aria-label={`${option.label}. ${option.description}`}
                      checked={selectedDetail === option.value}
                      name={`${detailControlId}-answer-detail`}
                      onChange={() => onDetailChange(option.value)}
                      type="radio"
                      value={option.value}
                    />
                    <span title={option.description}>{option.label}</span>
                  </label>
                ))}
              </div>
            </fieldset>
          </div>
          <button
            className="primary-button ask-submit"
            disabled={disabled || !question.trim()}
            type="submit"
          >
            {disabled ? pendingLabel : submitLabel}
            <ArrowRight aria-hidden="true" size={17} />
          </button>
        </div>
      </form>

      {!compact && suggestedQuestions.length > 0 ? (
        <div className="suggested-questions">
          <span>Try asking</span>
          <div>
            {suggestedQuestions.slice(0, 3).map((suggestion) => (
              <button
                disabled={disabled}
                key={suggestion}
                onClick={() => setQuestion(suggestion)}
                type="button"
              >
                {suggestion}
              </button>
            ))}
          </div>
        </div>
      ) : null}
    </div>
  );
}
