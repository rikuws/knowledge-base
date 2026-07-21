import { CheckCircle, Eye, Question, WarningCircle } from "@phosphor-icons/react";
import { knowledgeState } from "../knowledge-utils.js";

const ICONS = {
  authoritative: CheckCircle,
  observed: Eye,
  review: WarningCircle,
  unknown: Question,
};

export function KnowledgeStateBadge({ value }) {
  const state = knowledgeState(value);
  const Icon = ICONS[state.key] || Question;

  return (
    <span className={`knowledge-state is-${state.tone}`}>
      <Icon
        aria-hidden="true"
        size={16}
        weight={state.key === "authoritative" ? "fill" : "regular"}
      />
      {state.label}
    </span>
  );
}
