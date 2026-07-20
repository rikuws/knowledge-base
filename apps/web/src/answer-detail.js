export const DEFAULT_ANSWER_DETAIL = "balanced";

export const ANSWER_DETAIL_OPTIONS = Object.freeze([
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
]);

const ANSWER_DETAIL_VALUES = new Set(ANSWER_DETAIL_OPTIONS.map(({ value }) => value));

export function normalizeAnswerDetail(value) {
  return ANSWER_DETAIL_VALUES.has(value) ? value : DEFAULT_ANSWER_DETAIL;
}
