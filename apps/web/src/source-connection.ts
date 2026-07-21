const IDENTIFIER_PATTERN = /^[A-Za-z0-9_-]{1,128}$/u;
const URL_SCHEME_PATTERN = /^[A-Za-z][A-Za-z0-9+.-]*:\/\//u;
const SCP_STYLE_GIT_URL_PATTERN = /^[^/@\s]+@[^:\s]+:/u;

export const SECRET_REFERENCE_PATTERN = /^[A-Z][A-Z0-9_]*$/u;

export type SourceConnectionType = "repository" | "slack" | "confluence" | "jira";

export interface SourceFormValues {
  accessGroups: string;
  accessRoles: string;
  accessServices: string;
  accessUsers: string;
  codeAllowGlobs: string;
  apiTokenSecretReference: string;
  baseUrl: string;
  channelIds: string;
  codeDenyGlobs: string;
  jiraProjectKeys: string;
  name: string;
  projectIds: string[];
  root: string;
  siteId: string;
  siteName: string;
  spaceKeys: string;
  tokenSecretReference: string;
  usernameSecretReference: string;
  workspaceBaseUrl: string;
  workspaceId: string;
  workspaceName: string;
}

export type SourceAccessFormValues = Pick<
  SourceFormValues,
  "accessGroups" | "accessRoles" | "accessServices" | "accessUsers"
>;

export interface SourceAccessRequest {
  users: string[];
  groups: string[];
  roles: string[];
  services: string[];
}

interface BaseSourceConnectionRequest {
  projectIds: string[];
  access: SourceAccessRequest;
}

export interface RepositorySourceRequest extends BaseSourceConnectionRequest {
  name: string;
  root: string;
  codeAllowGlobs: string[];
  codeDenyGlobs: string[];
}

export interface SlackSourceRequest extends BaseSourceConnectionRequest {
  workspaceId: string;
  workspaceName: string;
  channelIds: string[];
  tokenSecretReference: string;
  workspaceBaseUrl?: string;
}

export interface ConfluenceSourceRequest extends BaseSourceConnectionRequest {
  siteId: string;
  siteName: string;
  baseUrl: string;
  spaceKeys: string[];
  usernameSecretReference: string;
  apiTokenSecretReference: string;
}

export interface JiraSourceRequest extends BaseSourceConnectionRequest {
  siteId: string;
  siteName: string;
  baseUrl: string;
  projectKeys: string[];
  usernameSecretReference: string;
  apiTokenSecretReference: string;
}

export type SourceConnectionRequest =
  | RepositorySourceRequest
  | SlackSourceRequest
  | ConfluenceSourceRequest
  | JiraSourceRequest;

export const EMPTY_SOURCE_FORM: Readonly<SourceFormValues> = Object.freeze({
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

export function parseCommaOrNewlineList(value: string): string[] {
  return [
    ...new Set(
      value
        .split(/[,\r\n]+/u)
        .map((item) => item.trim())
        .filter(Boolean),
    ),
  ];
}

function parseLineList(value: string): string[] {
  return [
    ...new Set(
      value
        .split(/[\r\n]+/u)
        .map((item) => item.trim())
        .filter(Boolean),
    ),
  ];
}

function requiredText(
  value: string,
  label: string,
  maximumLength = 200,
): string {
  const normalized = value.trim();
  if (!normalized) throw new Error(`${label} is required.`);
  if (normalized.length > maximumLength) {
    throw new Error(`${label} must be at most ${maximumLength} characters.`);
  }
  return normalized;
}

function absoluteRepositoryPath(value: string): string {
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

function identifier(value: string, label: string): string {
  const normalized = requiredText(value, label, 128);
  if (!IDENTIFIER_PATTERN.test(normalized)) {
    throw new Error(
      `${label} may contain only letters, numbers, underscores, and hyphens.`,
    );
  }
  return normalized;
}

function allowlist(value: string, label: string): string[] {
  const entries = parseCommaOrNewlineList(value);
  if (entries.length === 0) throw new Error(`${label} requires at least one entry.`);
  if (entries.length > 100) throw new Error(`${label} accepts at most 100 entries.`);
  for (const entry of entries) identifier(entry, label);
  return entries;
}

function secretReference(value: string, label: string): string {
  const normalized = requiredText(value, label, 128);
  if (!SECRET_REFERENCE_PATTERN.test(normalized)) {
    throw new Error(
      `${label} must be an uppercase environment variable name, never a credential value.`,
    );
  }
  return normalized;
}

function optionalUrl(value: string): string | undefined {
  const normalized = value.trim();
  return normalized || undefined;
}

export function buildSourceAccessRequest(
  values: SourceAccessFormValues,
): SourceAccessRequest {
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

export function buildSourceConnectionRequest(
  type: "repository",
  values: SourceFormValues,
): RepositorySourceRequest;
export function buildSourceConnectionRequest(
  type: "slack",
  values: SourceFormValues,
): SlackSourceRequest;
export function buildSourceConnectionRequest(
  type: "confluence",
  values: SourceFormValues,
): ConfluenceSourceRequest;
export function buildSourceConnectionRequest(
  type: "jira",
  values: SourceFormValues,
): JiraSourceRequest;
export function buildSourceConnectionRequest(
  type: SourceConnectionType,
  values: SourceFormValues,
): SourceConnectionRequest;
export function buildSourceConnectionRequest(
  type: SourceConnectionType,
  values: SourceFormValues,
): SourceConnectionRequest {
  const projectIds = [...new Set(values.projectIds.map((value) => value.trim()).filter(Boolean))];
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

  return assertNever(type);
}

function assertNever(value: never): never {
  throw new Error(`Unsupported source type: ${String(value)}`);
}
