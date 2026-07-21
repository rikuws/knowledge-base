const IDENTIFIER_PATTERN = /^[A-Za-z0-9_-]{1,128}$/u;
const URL_SCHEME_PATTERN = /^[A-Za-z][A-Za-z0-9+.-]*:\/\//u;
const SCP_STYLE_GIT_URL_PATTERN = /^[^/@\s]+@[^:\s]+:/u;

export const SECRET_REFERENCE_PATTERN = /^[A-Z][A-Z0-9_]*$/u;

export const EMPTY_SOURCE_FORM = Object.freeze({
  accessGroups: "",
  accessRoles: "",
  accessServices: "",
  accessUsers: "",
  codeAllowGlobs: "",
  apiTokenSecretReference: "",
  baseUrl: "",
  channelIds: "",
  codeDenyGlobs: "",
  jiraProjectKeys: "",
  name: "",
  projectIds: [],
  root: "",
  siteId: "",
  siteName: "",
  spaceKeys: "",
  tokenSecretReference: "",
  usernameSecretReference: "",
  workspaceBaseUrl: "",
  workspaceId: "",
  workspaceName: "",
});

export function parseCommaOrNewlineList(value) {
  return [
    ...new Set(
      String(value || "")
        .split(/[,\r\n]+/u)
        .map((item) => item.trim())
        .filter(Boolean),
    ),
  ];
}

function parseLineList(value) {
  return [
    ...new Set(
      String(value || "")
        .split(/[\r\n]+/u)
        .map((item) => item.trim())
        .filter(Boolean),
    ),
  ];
}

function requiredText(value, label, maximumLength = 200) {
  const normalized = String(value || "").trim();
  if (!normalized) throw new Error(`${label} is required.`);
  if (normalized.length > maximumLength) {
    throw new Error(`${label} must be at most ${maximumLength} characters.`);
  }
  return normalized;
}

function absoluteRepositoryPath(value) {
  const normalized = requiredText(value, "Absolute repository path", 4_096);
  if (URL_SCHEME_PATTERN.test(normalized)) {
    throw new Error(
      "Enter a full absolute filesystem path on the backend host, not a repository URL.",
    );
  }
  if (normalized.startsWith("~")) {
    throw new Error(
      "Absolute repository path must be fully expanded; replace ~ with the complete path.",
    );
  }
  if (!normalized.startsWith("/")) {
    throw new Error(
      SCP_STYLE_GIT_URL_PATTERN.test(normalized)
        ? "Enter a full absolute filesystem path on the backend host, not a repository URL."
        : "Absolute repository path must be a full path on the backend host (for example, /Users/name/repository).",
    );
  }
  return normalized;
}

function identifier(value, label) {
  const normalized = requiredText(value, label, 128);
  if (!IDENTIFIER_PATTERN.test(normalized)) {
    throw new Error(
      `${label} may contain only letters, numbers, underscores, and hyphens.`,
    );
  }
  return normalized;
}

function allowlist(value, label) {
  const entries = parseCommaOrNewlineList(value);
  if (entries.length === 0) throw new Error(`${label} requires at least one entry.`);
  if (entries.length > 100) throw new Error(`${label} accepts at most 100 entries.`);
  for (const entry of entries) identifier(entry, label);
  return entries;
}

function secretReference(value, label) {
  const normalized = requiredText(value, label, 128);
  if (!SECRET_REFERENCE_PATTERN.test(normalized)) {
    throw new Error(
      `${label} must be an uppercase environment variable name, never a credential value.`,
    );
  }
  return normalized;
}

function optionalUrl(value) {
  const normalized = String(value || "").trim();
  return normalized || undefined;
}

export function buildSourceAccessRequest(values) {
  const access = {
    users: parseCommaOrNewlineList(values.accessUsers),
    groups: parseCommaOrNewlineList(values.accessGroups),
    roles: parseCommaOrNewlineList(values.accessRoles),
    services: parseCommaOrNewlineList(values.accessServices),
  };
  for (const [kind, principals] of Object.entries(access)) {
    if (principals.length > 100) {
      throw new Error(`Explicit ${kind} access accepts at most 100 entries.`);
    }
    if (principals.some((principal) => principal.length > 256)) {
      throw new Error(`Explicit ${kind} access entries must be at most 256 characters.`);
    }
  }
  const distinctPrincipals = new Set(Object.values(access).flat());
  if (distinctPrincipals.size > 400) {
    throw new Error("Source access accepts at most 400 distinct principals.");
  }
  return access;
}

export function buildSourceConnectionRequest(type, values) {
  const projectIds = [
    ...new Set((values.projectIds || []).map((value) => String(value).trim()).filter(Boolean)),
  ];
  const access = buildSourceAccessRequest(values);

  if (type === "repository") {
    return {
      name: requiredText(values.name, "Source name", 200),
      root: absoluteRepositoryPath(values.root),
      projectIds,
      codeAllowGlobs: parseLineList(values.codeAllowGlobs),
      codeDenyGlobs: parseLineList(values.codeDenyGlobs),
      access,
    };
  }

  if (type === "slack") {
    const workspaceBaseUrl = optionalUrl(values.workspaceBaseUrl);
    return {
      workspaceId: identifier(values.workspaceId, "Workspace ID"),
      workspaceName: requiredText(values.workspaceName, "Workspace name", 200),
      channelIds: allowlist(values.channelIds, "Slack channel IDs"),
      tokenSecretReference: secretReference(
        values.tokenSecretReference,
        "Slack token secret reference",
      ),
      projectIds,
      ...(workspaceBaseUrl ? { workspaceBaseUrl } : {}),
      access,
    };
  }

  if (type === "confluence") {
    return {
      siteId: identifier(values.siteId, "Site ID"),
      siteName: requiredText(values.siteName, "Site name", 200),
      baseUrl: requiredText(values.baseUrl, "Confluence base URL", 2_048),
      spaceKeys: allowlist(values.spaceKeys, "Confluence space keys"),
      usernameSecretReference: secretReference(
        values.usernameSecretReference,
        "Username secret reference",
      ),
      apiTokenSecretReference: secretReference(
        values.apiTokenSecretReference,
        "API token secret reference",
      ),
      projectIds,
      access,
    };
  }

  if (type === "jira") {
    return {
      siteId: identifier(values.siteId, "Site ID"),
      siteName: requiredText(values.siteName, "Site name", 200),
      baseUrl: requiredText(values.baseUrl, "Jira base URL", 2_048),
      projectKeys: allowlist(values.jiraProjectKeys, "Jira project keys"),
      usernameSecretReference: secretReference(
        values.usernameSecretReference,
        "Username secret reference",
      ),
      apiTokenSecretReference: secretReference(
        values.apiTokenSecretReference,
        "API token secret reference",
      ),
      projectIds,
      access,
    };
  }

  throw new Error("Select a supported source type.");
}
