import { describe, expect, it } from "vitest";
import {
  buildSourceAccessRequest,
  buildSourceConnectionRequest,
  EMPTY_SOURCE_FORM,
  parseCommaOrNewlineList,
} from "./source-connection.js";

describe("source connection requests", () => {
  it("deduplicates comma and newline allowlists while preserving order", () => {
    expect(parseCommaOrNewlineList("C1, C2\nC1\r\nC3")).toEqual([
      "C1",
      "C2",
      "C3",
    ]);
  });

  it("limits repository globs to the CocoIndex code discovery contract", () => {
    const request = buildSourceConnectionRequest("repository", {
      ...EMPTY_SOURCE_FORM,
      codeAllowGlobs: "**/*.kt\n**/*.css\n**/*.kt",
      codeDenyGlobs: "**/build/**\n**/node_modules/**",
      name: "Product repository",
      root: "/srv/repositories/product",
    });

    expect(request).toMatchObject({
      codeAllowGlobs: ["**/*.kt", "**/*.css"],
      codeDenyGlobs: ["**/build/**", "**/node_modules/**"],
    });
    expect(request).not.toHaveProperty("allowGlobs");
    expect(request).not.toHaveProperty("denyGlobs");
  });

  it.each([
    ["relative/repository", "must be a full path on the backend host"],
    ["./repository", "must be a full path on the backend host"],
    ["~/Dev/repository", "fully expanded"],
    ["https://github.com/acme/repository.git", "not a repository URL"],
    ["git@github.com:acme/repository.git", "not a repository URL"],
    ["file:///Users/name/repository", "not a repository URL"],
  ])("rejects a non-local repository path %s", (root, message) => {
    expect(() =>
      buildSourceConnectionRequest("repository", {
        ...EMPTY_SOURCE_FORM,
        name: "Product repository",
        root,
      }),
    ).toThrow(message);
  });

  it("trims and preserves a full repository path on the backend host", () => {
    expect(
      buildSourceConnectionRequest("repository", {
        ...EMPTY_SOURCE_FORM,
        name: "Product repository",
        root: "  /Users/name/Dev/product  ",
      }).root,
    ).toBe("/Users/name/Dev/product");
  });

  it("builds the exact Slack contract using a secret reference name", () => {
    const request = buildSourceConnectionRequest("slack", {
      ...EMPTY_SOURCE_FORM,
      accessGroups: "engineering, platform",
      accessRoles: "incident-reader",
      channelIds: "C123\nC456, C123",
      projectIds: ["project-one", "project-one"],
      tokenSecretReference: "SLACK_BOT_TOKEN",
      workspaceBaseUrl: "https://acme.slack.com/",
      workspaceId: "W123",
      workspaceName: "Acme",
    });

    expect(request).toEqual({
      workspaceId: "W123",
      workspaceName: "Acme",
      channelIds: ["C123", "C456"],
      tokenSecretReference: "SLACK_BOT_TOKEN",
      projectIds: ["project-one"],
      workspaceBaseUrl: "https://acme.slack.com/",
      access: {
        users: [],
        groups: ["engineering", "platform"],
        roles: ["incident-reader"],
        services: [],
      },
    });
  });

  it("builds the exact Jira contract with a distinct upstream project allowlist", () => {
    const request = buildSourceConnectionRequest("jira", {
      ...EMPTY_SOURCE_FORM,
      accessGroups: "engineering",
      apiTokenSecretReference: "ATLASSIAN_API_TOKEN",
      baseUrl: "https://acme.atlassian.net",
      jiraProjectKeys: "ENG\nOPS, ENG",
      projectIds: ["knowledge-platform", "knowledge-platform"],
      siteId: "acme",
      siteName: "Acme",
      usernameSecretReference: "ATLASSIAN_EMAIL",
    });

    expect(request).toEqual({
      siteId: "acme",
      siteName: "Acme",
      baseUrl: "https://acme.atlassian.net",
      projectKeys: ["ENG", "OPS"],
      usernameSecretReference: "ATLASSIAN_EMAIL",
      apiTokenSecretReference: "ATLASSIAN_API_TOKEN",
      projectIds: ["knowledge-platform"],
      access: {
        users: [],
        groups: ["engineering"],
        roles: [],
        services: [],
      },
    });
  });

  it("rejects credential-like text instead of sending it as a secret reference", () => {
    expect(() =>
      buildSourceConnectionRequest("slack", {
        ...EMPTY_SOURCE_FORM,
        channelIds: "C123",
        tokenSecretReference: "xoxb-not-an-environment-name",
        workspaceId: "W123",
        workspaceName: "Acme",
      }),
    ).toThrow("environment variable name, never a credential value");
  });

  it("builds explicit read mappings for access updates", () => {
    expect(
      buildSourceAccessRequest({
        accessUsers: "user-1\nuser-2",
        accessGroups: "engineering",
        accessRoles: "knowledge-reader",
        accessServices: "answer-agent",
      }),
    ).toEqual({
      users: ["user-1", "user-2"],
      groups: ["engineering"],
      roles: ["knowledge-reader"],
      services: ["answer-agent"],
    });
  });
});
