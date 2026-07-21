export type AnswerDetail = "brief" | "balanced" | "detailed" | "page";

export interface AnswerDetailOption {
  value: AnswerDetail;
  label: string;
  description: string;
}

export const DEFAULT_ANSWER_DETAIL: AnswerDetail = "balanced";
export const DEFAULT_PAGE_ANSWER_DETAIL: AnswerDetail = "page";

export const ANSWER_DETAIL_OPTIONS: readonly AnswerDetailOption[] = Object.freeze([
  {
    value: "brief",
    label: "Brief",
    description: "A focused answer with the context and caveats needed to use it.",
  },
  {
    value: "balanced",
    label: "Balanced",
    description: "A complete explanation with relevant reasoning, steps, and caveats.",
  },
  {
    value: "detailed",
    label: "Detailed",
    description: "A thorough answer with supported alternatives, edge cases, and limitations.",
  },
  {
    value: "page",
    label: "Page",
    description: "A structured wiki page with an introduction, headings, and rich Markdown.",
  },
]);

export function normalizeAnswerDetail(value: unknown): AnswerDetail {
  return value === "brief"
    || value === "balanced"
    || value === "detailed"
    || value === "page"
    ? value
    : DEFAULT_ANSWER_DETAIL;
}
