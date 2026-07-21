import { Lexer, marked } from "marked";
import { useMemo } from "react";
import { resolveRepositoryReference } from "../source-locator.js";

const MARKDOWN_OPTIONS = {
  async: false,
  gfm: true,
};

const WEB_PROTOCOLS = new Set(["http:", "https:"]);
const ACTION_PROTOCOLS = new Set(["mailto:", "tel:"]);

function markdownDestination(value) {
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

function visibleTokenText(tokens) {
  return tokens
    .map((token) => {
      const children = tokenChildren(token);
      if (children.length > 0) return visibleTokenText(children);
      if (token.type === "image") return token.text ?? "";
      return tokenText(token);
    })
    .join("");
}

function headingSlug(token) {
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

function assignHeadingIds(tokens) {
  const counts = new Map();
  const visit = (items) => {
    for (const token of items) {
      if (token.type === "heading") {
        const base = headingSlug(token);
        const count = counts.get(base) ?? 0;
        counts.set(base, count + 1);
        token.knowledgeHeadingId = count === 0 ? base : `${base}-${count}`;
      }
      if (Array.isArray(token.tokens)) visit(token.tokens);
      if (Array.isArray(token.items)) {
        token.items.forEach((item) => visit(item.tokens ?? []));
      }
    }
  };
  visit(tokens);
}

function tokenChildren(token) {
  return Array.isArray(token?.tokens) ? token.tokens : [];
}

function tokenText(token) {
  if (typeof token?.text === "string") return token.text;
  return typeof token?.raw === "string" ? token.raw : "";
}

function InlineTokens({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  tokens,
}) {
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

function InlineToken({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  token,
}) {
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

  if (token.type === "checkbox") {
    return (
      <input
        aria-label={token.checked ? "Completed task" : "Incomplete task"}
        checked={Boolean(token.checked)}
        disabled
        type="checkbox"
      />
    );
  }

  if (token.type === "link") {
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

  if (token.type === "image") {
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

function MarkdownBlocks({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  tokens,
}) {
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

function MarkdownList({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  token,
}) {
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

function MarkdownTable({
  allowImages,
  allowLinks,
  onRepositoryReference,
  sourceLocator,
  token,
}) {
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

function MarkdownBlock({
  allowImages,
  allowLinks,
  headingOffset,
  onRepositoryReference,
  sourceLocator,
  token,
}) {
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

  if (token.type === "heading") {
    const Heading = `h${Math.min(Math.max(token.depth + headingOffset, 1), 6)}`;
    return <Heading id={token.knowledgeHeadingId}>{inlineChildren()}</Heading>;
  }

  if (token.type === "list") {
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

  if (token.type === "code") {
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

  if (token.type === "table") {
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
}) {
  const source = String(children ?? "");
  const { omittedTitleId, tokens } = useMemo(() => {
    let parsedTokens = inline
      ? Lexer.lexInline(source, MARKDOWN_OPTIONS)
      : marked.lexer(source, MARKDOWN_OPTIONS);
    let leadingTitleId;
    if (!inline) assignHeadingIds(parsedTokens);
    if (!inline && omitLeadingTitle) {
      const titleIndex = parsedTokens.findIndex(
        (token) => token.type !== "space",
      );
      if (
        titleIndex >= 0 &&
        parsedTokens[titleIndex]?.type === "heading" &&
        parsedTokens[titleIndex]?.depth === 1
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
