import {
  Article,
  ChatCircleText,
  Code,
  FileText,
  MarkdownLogo,
  WarningCircle,
} from "@phosphor-icons/react";

const DOCUMENT_ICONS = {
  code: Code,
  conversation: ChatCircleText,
  issue: WarningCircle,
  markdown: MarkdownLogo,
  page: Article,
  "plain-text": FileText,
};

export function DocumentIcon({ kind, size = 20, weight = "regular" }) {
  const Icon = DOCUMENT_ICONS[kind] ?? FileText;
  return <Icon aria-hidden="true" size={size} weight={weight} />;
}
