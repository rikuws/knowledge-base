import {
  Article,
  ChatCircleText,
  Code,
  FileText,
  MarkdownLogo,
  WarningCircle,
} from "@phosphor-icons/react";
import type { Icon, IconProps } from "@phosphor-icons/react";
import type { DocumentKind } from "../contracts";

const DOCUMENT_ICONS: Partial<Record<DocumentKind, Icon>> = {
  code: Code,
  conversation: ChatCircleText,
  issue: WarningCircle,
  markdown: MarkdownLogo,
  page: Article,
  "plain-text": FileText,
};

export interface DocumentIconProps {
  kind: DocumentKind;
  size?: IconProps["size"];
  weight?: IconProps["weight"];
}

export function DocumentIcon({
  kind,
  size = 20,
  weight = "regular",
}: DocumentIconProps) {
  const Icon = DOCUMENT_ICONS[kind] ?? FileText;
  return <Icon aria-hidden="true" size={size} weight={weight} />;
}
