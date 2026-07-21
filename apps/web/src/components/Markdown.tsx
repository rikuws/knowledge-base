import {
  Lexer,
  marked,
  type MarkedOptions,
  type MarkedToken,
  type Token,
  type Tokens,
} from "marked";
import { useMemo, type ElementType } from "react";
import { resolveRepositoryReference } from "../source-locator";

declare module "marked" {
  namespace Tokens {
    interface Heading {
      knowledgeHeadingId?: string;
    }
  }
}

const MARKDOWN_OPTIONS: MarkedOptions = {
  async: false,
  gfm: true,
};

const HEADING_TAGS: readonly ["h1", "h2", "h3", "h4", "h5", "h6"] = [
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
];

const WEB_PROTOCOLS = new Set(["http:", "https:"]);
const ACTION_PROTOCOLS = new Set(["mailto:", "tel:"]);

type MarkdownDestination =
  | { href: string; kind: "action" | "anchor" | "external" | "repository" };

export interface RepositoryReference {
  kind: "image" | "link";
  locator: string;
  title: string;
}

type RepositoryReferenceHandler = (reference: RepositoryReference) => void;

function markdownDestination(value: unknown): MarkdownDestination | undefined {
  const candidate = String(value ?? "").trim();
  if (!candidate) return undefined;
  if (
    [...candidate].some((character) => {
      const codePoint = character.codePointAt(0) ?? 0;
      return codePoint < 0x20 || codePoint === 0x7f;
    }) ||
    candidate.startsWith("//")
  ) {
    return undefined;
  }
  if (candidate.startsWith("#")) {
    return { href: candidate, kind: "anchor" };
  }

  const scheme = /^([a-z][a-z\d+.-]*:)/iu.exec(candidate)?.[1]?.toLowerCase();
  if (!scheme) return { href: candidate, kind: "repository" };
  if (!WEB_PROTOCOLS.has(scheme) && !ACTION_PROTOCOLS.has(scheme)) {
    return undefined;
  }
  if (WEB_PROTOCOLS.has(scheme) && !/^https?:\/\//iu.test(candidate)) {
    return undefined;
  }
  try {
    const parsed = new globalThis.URL(candidate);
    if (WEB_PROTOCOLS.has(parsed.protocol) && !parsed.hostname)
      return undefined;
    return {
      href: WEB_PROTOCOLS.has(parsed.protocol) ? parsed.href : candidate,
      kind: WEB_PROTOCOLS.has(parsed.protocol) ? "external" : "action",
    };
  } catch {
    return undefined;
  }
}

function isKnownToken<T extends MarkedToken["type"]>(
  token: Token,
  type: T,
): token is Extract<MarkedToken, { type: T }> {
  return token.type === type;
}

function visibleTokenText(tokens: readonly Token[]): string {
  return tokens
    .map((token) => {
      const children = tokenChildren(token);
      if (children.length > 0) return visibleTokenText(children);
      if (token.type === "image") return token.text ?? "";
      return tokenText(token);
    })
    .join("");
}

function headingSlug(token: Tokens.Heading): string {
  const value = visibleTokenText(tokenChildren(token)) || token.text;
  return (
    String(value ?? "")
      .normalize("NFKC")
      .toLowerCase()
      .trim()
      .replace(/[^\p{L}\p{M}\p{N}\p{Pc}\- ]/gu, "")
      .replace(/ /g, "-")
      .replace(/^-+|-+$/g, "") || "section"
  );
}

function assignHeadingIds(tokens: Token[]): void {
  const counts = new Map<string, number>();
  const visit = (items: Token[]): void => {
    for (const token of items) {
      if (isKnownToken(token, "heading")) {
        const base = headingSlug(token);
        const count = counts.get(base) ?? 0;
        counts.set(base, count + 1);
        token.knowledgeHeadingId = count === 0 ? base : `${base}-${count}`;
      }
      const children = tokenChildren(token);
      if (children.length > 0) visit(children);
      if (isKnownToken(token, "list")) {
        token.items.forEach((item) => visit(item.tokens));
      }
    }
  };
  visit(tokens);
}

function tokenChildren(token: Token): Token[] {
  return "tokens" in token && Array.isArray(token.tokens) ? token.tokens : [];
}

function tokenText(token: Token): string {
  if ("text" in token && typeof token.text === "string") return token.text;
  return typeof token.raw === "string" ? token.raw : "";
}

interface MarkdownRenderOptions {
  allowImages: boolean;
  allowLinks: boolean;
  onRepositoryReference: RepositoryReferenceHandler | undefined;
  sourceLocator: string | undefined;
}

interface InlineTokensProps extends MarkdownRenderOptions {
  tokens: readonly Token[];
}

function InlineTokens({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  tokens,
}: InlineTokensProps) {
  return tokens.map((token, index) => (
    <InlineToken
      allowImages={allowImages}
      allowLinks={allowLinks}
      key={`${token.type}-${index}`}
      onRepositoryReference={onRepositoryReference}
      sourceLocator={sourceLocator}
      token={token}
    />
  ));
}

interface InlineTokenProps extends MarkdownRenderOptions {
  token: Token;
}

function InlineToken({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  token,
}: InlineTokenProps) {
  const children = tokenChildren(token);
  const renderChildren = () => (
    <InlineTokens
      allowImages={allowImages}
      allowLinks={allowLinks}
      onRepositoryReference={onRepositoryReference}
      sourceLocator={sourceLocator}
      tokens={children}
    />
  );

  if (token.type === "text" || token.type === "escape") {
    return tokenText(token);
  }

  if (token.type === "strong") {
    return <strong>{renderChildren()}</strong>;
  }

  if (token.type === "em") {
    return <em>{renderChildren()}</em>;
  }

  if (token.type === "del") {
    return <del>{renderChildren()}</del>;
  }

  if (token.type === "codespan") {
    return <code>{tokenText(token)}</code>;
  }

  if (token.type === "br") {
    return <br />;
  }

  if (isKnownToken(token, "checkbox")) {
    return (
      <input
        aria-label={token.checked ? "Completed task" : "Incomplete task"}
        checked={Boolean(token.checked)}
        disabled
        type="checkbox"
      />
    );
  }

  if (isKnownToken(token, "link")) {
    const destination = markdownDestination(token.href);
    const content = renderChildren();
    if (!destination || !allowLinks) {
      return <span className="markdown-link-text">{content}</span>;
    }
    if (destination.kind === "repository") {
      const locator = resolveRepositoryReference(
        sourceLocator,
        destination.href,
      );
      if (locator && onRepositoryReference) {
        return (
          <button
            className="markdown-repository-link"
            onClick={() =>
              onRepositoryReference({
                kind: "link",
                locator,
                title: token.text || "Referenced file",
              })
            }
            title={`Repository file: ${locator}`}
            type="button"
          >
            {content}
          </button>
        );
      }
      return (
        <span
          className="markdown-link-text markdown-relative-link"
          title={`Repository-relative link: ${destination.href}`}
        >
          {content}
        </span>
      );
    }

    const isExternal = destination.kind === "external";
    return (
      <a
        href={destination.href}
        rel={isExternal ? "noreferrer noopener" : undefined}
        target={isExternal ? "_blank" : undefined}
        title={token.title ?? undefined}
      >
        {content}
      </a>
    );
  }

  if (isKnownToken(token, "image")) {
    const destination = markdownDestination(token.href);
    const label = token.text || "Image";
    if (!destination) return label;
    if (destination.kind === "repository") {
      const locator = resolveRepositoryReference(
        sourceLocator,
        destination.href,
      );
      if (locator && onRepositoryReference) {
        return (
          <button
            className="markdown-image-fallback markdown-repository-image"
            onClick={() =>
              onRepositoryReference({
                kind: "image",
                locator,
                title: label,
              })
            }
            title={`Repository image: ${locator}`}
            type="button"
          >
            <span>{label}</span> <code>{locator}</code>
          </button>
        );
      }
      return (
        <span className="markdown-image-fallback">
          {label} <code>{destination.href}</code>
        </span>
      );
    }
    if (destination.kind !== "external") {
      return <span className="markdown-image-fallback">{label}</span>;
    }
    return (
      <span
        className="markdown-image-fallback markdown-external-image"
        title="External image not loaded"
      >
        External image not loaded: {label}
      </span>
    );
  }

  if (token.type === "html") {
    return tokenText(token);
  }

  if (children.length > 0) {
    return renderChildren();
  }

  return tokenText(token);
}

interface MarkdownBlocksProps extends MarkdownRenderOptions {
  headingOffset: number;
  tokens: readonly Token[];
}

function MarkdownBlocks({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  tokens,
}: MarkdownBlocksProps) {
  return tokens.map((token, index) => (
    <MarkdownBlock
      allowImages={allowImages}
      allowLinks={allowLinks}
      headingOffset={headingOffset}
      key={`${token.type}-${index}`}
      onRepositoryReference={onRepositoryReference}
      sourceLocator={sourceLocator}
      token={token}
    />
  ));
}

interface MarkdownListProps extends MarkdownRenderOptions {
  headingOffset: number;
  token: Tokens.List;
}

function MarkdownList({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  token,
}: MarkdownListProps) {
  const List = token.ordered ? "ol" : "ul";
  const parsedStart = Number.parseInt(String(token.start), 10);
  const start =
    token.ordered && Number.isFinite(parsedStart) ? parsedStart : undefined;

  return (
    <List start={start}>
      {token.items.map((item, index) => (
        <li className={item.task ? "markdown-task" : undefined} key={index}>
          {item.task ? (
            <input
              aria-label={item.checked ? "Completed task" : "Incomplete task"}
              checked={Boolean(item.checked)}
              disabled
              type="checkbox"
            />
          ) : null}
          <MarkdownBlocks
            allowImages={allowImages}
            allowLinks={allowLinks}
            headingOffset={headingOffset}
            onRepositoryReference={onRepositoryReference}
            sourceLocator={sourceLocator}
            tokens={(item.tokens ?? []).filter(
              (itemToken) => itemToken.type !== "checkbox",
            )}
          />
        </li>
      ))}
    </List>
  );
}

interface MarkdownTableProps extends MarkdownRenderOptions {
  token: Tokens.Table;
}

function MarkdownTable({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  token,
}: MarkdownTableProps) {
  return (
    <div className="markdown-table-scroll">
      <table>
        <thead>
          <tr>
            {token.header.map((cell, index) => (
              <th key={index} style={{ textAlign: cell.align ?? undefined }}>
                <InlineTokens
                  allowImages={allowImages}
                  allowLinks={allowLinks}
                  onRepositoryReference={onRepositoryReference}
                  sourceLocator={sourceLocator}
                  tokens={cell.tokens ?? []}
                />
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {token.rows.map((row, rowIndex) => (
            <tr key={rowIndex}>
              {row.map((cell, cellIndex) => (
                <td
                  key={cellIndex}
                  style={{ textAlign: cell.align ?? undefined }}
                >
                  <InlineTokens
                    allowImages={allowImages}
                    allowLinks={allowLinks}
                    onRepositoryReference={onRepositoryReference}
                    sourceLocator={sourceLocator}
                    tokens={cell.tokens ?? []}
                  />
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

interface MarkdownBlockProps extends MarkdownRenderOptions {
  headingOffset: number;
  token: Token;
}

function MarkdownBlock({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  token,
}: MarkdownBlockProps) {
  const children = tokenChildren(token);
  const inlineChildren = () => (
    <InlineTokens
      allowImages={allowImages}
      allowLinks={allowLinks}
      onRepositoryReference={onRepositoryReference}
      sourceLocator={sourceLocator}
      tokens={children}
    />
  );

  if (token.type === "space" || token.type === "def") return null;

  if (token.type === "paragraph") {
    return <p>{inlineChildren()}</p>;
  }

  if (isKnownToken(token, "heading")) {
    const headingLevel = Math.min(
      Math.max(token.depth + headingOffset, 1),
      HEADING_TAGS.length,
    );
    const Heading = HEADING_TAGS[headingLevel - 1] ?? "h6";
    return <Heading id={token.knowledgeHeadingId}>{inlineChildren()}</Heading>;
  }

  if (isKnownToken(token, "list")) {
    return (
      <MarkdownList
        allowImages={allowImages}
        allowLinks={allowLinks}
        headingOffset={headingOffset}
        onRepositoryReference={onRepositoryReference}
        sourceLocator={sourceLocator}
        token={token}
      />
    );
  }

  if (isKnownToken(token, "code")) {
    return (
      <pre>
        <code className={token.lang ? `language-${token.lang}` : undefined}>
          {token.text}
        </code>
      </pre>
    );
  }

  if (token.type === "blockquote") {
    return (
      <blockquote>
        <MarkdownBlocks
          allowImages={allowImages}
          allowLinks={allowLinks}
          headingOffset={headingOffset}
          onRepositoryReference={onRepositoryReference}
          sourceLocator={sourceLocator}
          tokens={children}
        />
      </blockquote>
    );
  }

  if (isKnownToken(token, "table")) {
    return (
      <MarkdownTable
        allowImages={allowImages}
        allowLinks={allowLinks}
        onRepositoryReference={onRepositoryReference}
        sourceLocator={sourceLocator}
        token={token}
      />
    );
  }

  if (token.type === "hr") return <hr />;

  if (token.type === "html") {
    return <p className="markdown-raw-html">{tokenText(token)}</p>;
  }

  if (token.type === "text") {
    return children.length > 0 ? inlineChildren() : tokenText(token);
  }

  if (children.length > 0) {
    return (
      <MarkdownBlocks
        allowImages={allowImages}
        allowLinks={allowLinks}
        headingOffset={headingOffset}
        onRepositoryReference={onRepositoryReference}
        sourceLocator={sourceLocator}
        tokens={children}
      />
    );
  }

  return tokenText(token) ? <p>{tokenText(token)}</p> : null;
}

export interface MarkdownProps {
  allowImages?: boolean;
  allowLinks?: boolean;
  as?: ElementType;
  children?: unknown;
  className?: string;
  headingOffset?: number;
  inline?: boolean;
  onRepositoryReference?: RepositoryReferenceHandler;
  omitLeadingTitle?: boolean;
  sourceLocator?: string;
}

export function Markdown({
  allowImages,
  allowLinks = true,
  as: Wrapper = "div",
  children,
  className = "",
  headingOffset = 0,
  inline = false,
  onRepositoryReference,
  omitLeadingTitle = false,
  sourceLocator,
}: MarkdownProps) {
  const source = String(children ?? "");
  const { omittedTitleId, tokens } = useMemo(() => {
    let parsedTokens = inline
      ? Lexer.lexInline(source, MARKDOWN_OPTIONS)
      : marked.lexer(source, MARKDOWN_OPTIONS);
    let leadingTitleId: string | undefined;
    if (!inline) assignHeadingIds(parsedTokens);
    if (!inline && omitLeadingTitle) {
      const titleIndex = parsedTokens.findIndex(
        (token) => token.type !== "space",
      );
      if (
        titleIndex >= 0 &&
        parsedTokens[titleIndex] &&
        isKnownToken(parsedTokens[titleIndex], "heading") &&
        parsedTokens[titleIndex].depth === 1
      ) {
        leadingTitleId = parsedTokens[titleIndex].knowledgeHeadingId;
        parsedTokens = parsedTokens.filter((_, index) => index !== titleIndex);
      }
    }
    return { omittedTitleId: leadingTitleId, tokens: parsedTokens };
  }, [inline, omitLeadingTitle, source]);

  if (!source.trim()) return null;
  const imagesEnabled = allowImages === true;
  const classes = ["markdown", inline ? "markdown-inline" : "", className]
    .filter(Boolean)
    .join(" ");

  return (
    <Wrapper className={classes}>
      {omittedTitleId ? (
        <span
          aria-hidden="true"
          className="markdown-title-anchor"
          id={omittedTitleId}
        />
      ) : null}
      {inline ? (
        <InlineTokens
          allowImages={imagesEnabled}
          allowLinks={allowLinks}
          onRepositoryReference={onRepositoryReference}
          sourceLocator={sourceLocator}
          tokens={tokens}
        />
      ) : (
        <MarkdownBlocks
          allowImages={imagesEnabled}
          allowLinks={allowLinks}
          headingOffset={headingOffset}
          onRepositoryReference={onRepositoryReference}
          sourceLocator={sourceLocator}
          tokens={tokens}
        />
      )}
    </Wrapper>
  );
}
