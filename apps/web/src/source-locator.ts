const URI_SCHEME = /^[a-z][a-z\d+.-]*:/iu;

function hasControlCharacters(value: string): boolean {
  return [...value].some((character) => {
    const codePoint = character.codePointAt(0) ?? 0;
    return codePoint < 0x20 || codePoint === 0x7f;
  });
}

function decodedPath(value: string): string | undefined {
  let decoded = value;
  for (let index = 0; index < 5; index += 1) {
    try {
      const next = decodeURIComponent(decoded);
      if (next === decoded) return decoded;
      decoded = next;
    } catch {
      return undefined;
    }
  }
  return /%[\da-f]{2}/iu.test(decoded) ? undefined : decoded;
}

export function isSafeSourceLocator(value: unknown): value is string {
  if (typeof value !== "string" || value.length === 0 || value.length > 2048) {
    return false;
  }
  if (
    value.trim() !== value ||
    hasControlCharacters(value) ||
    value.startsWith("/") ||
    value.includes("\\") ||
    value.includes("?") ||
    value.includes("#") ||
    URI_SCHEME.test(value)
  ) {
    return false;
  }

  const decoded = decodedPath(value);
  if (
    !decoded ||
    hasControlCharacters(decoded) ||
    decoded.startsWith("/") ||
    decoded.includes("\\") ||
    decoded.includes("?") ||
    decoded.includes("#") ||
    URI_SCHEME.test(decoded) ||
    decoded.split("/").length !== value.split("/").length
  ) {
    return false;
  }
  const segments = decoded.split("/");
  return (
    segments.length >= 2 &&
    segments.every(
      (segment) => segment.length > 0 && segment !== "." && segment !== "..",
    )
  );
}

export function resolveRepositoryReference(
  sourceLocator: unknown,
  reference: unknown,
): string | undefined {
  if (!isSafeSourceLocator(sourceLocator) || typeof reference !== "string") {
    return undefined;
  }
  const candidate = reference.trim();
  if (
    !candidate ||
    hasControlCharacters(candidate) ||
    candidate.startsWith("#") ||
    candidate.startsWith("//") ||
    candidate.includes("\\") ||
    URI_SCHEME.test(candidate)
  ) {
    return undefined;
  }

  const hashIndex = candidate.indexOf("#");
  const queryIndex = candidate.indexOf("?");
  const suffixIndex = [hashIndex, queryIndex]
    .filter((index) => index >= 0)
    .sort((left, right) => left - right)[0];
  const rawPath =
    suffixIndex === undefined ? candidate : candidate.slice(0, suffixIndex);
  if (!rawPath) return sourceLocator;
  const decoded = decodedPath(rawPath);
  if (decoded === undefined || hasControlCharacters(decoded)) return undefined;

  const sourceSegments = sourceLocator.split("/");
  const repository = sourceSegments[0];
  const resolved = decoded.startsWith("/")
    ? [repository]
    : sourceSegments.slice(0, -1);

  for (const segment of decoded.replace(/^\/+/, "").split("/")) {
    if (!segment || segment === ".") continue;
    if (segment === "..") {
      if (resolved.length <= 1) return undefined;
      resolved.pop();
      continue;
    }
    resolved.push(segment);
  }

  const locator = resolved.join("/");
  return isSafeSourceLocator(locator) ? locator : undefined;
}
