import { CheckCircle, Eye, Question, WarningCircle } from "@phosphor-icons/react";
import type { Icon } from "@phosphor-icons/react";
import type { KnowledgeDocument, KnowledgeSource } from "../contracts";
import { knowledgeState } from "../knowledge-utils";
import type { KnowledgeState } from "../knowledge-utils";

const ICONS: Record<KnowledgeState["key"], Icon> = {
  authoritative: CheckCircle,
  observed: Eye,
  review: WarningCircle,
  unknown: Question,
};

export interface KnowledgeStateBadgeProps {
  value:
    | Pick<KnowledgeDocument, "authority" | "freshness">
    | Pick<KnowledgeSource, "authority">;
}

export function KnowledgeStateBadge({ value }: KnowledgeStateBadgeProps) {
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
