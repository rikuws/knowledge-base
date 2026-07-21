import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { dialogTabTarget } from "../dialog-focus";
import { ConnectSourceDialog } from "./ConnectSourceDialog";

const projects = [
  {
    id: "project-1",
    name: "Platform",
    summary: "Shared platform knowledge.",
  },
];

describe("ConnectSourceDialog", () => {
  it("renders an accessible repository form with project and explicit access fields", () => {
    const markup = renderToStaticMarkup(
      <ConnectSourceDialog
        isOpen
        onClose={() => {}}
        onSubmit={() => {}}
        projects={projects}
      />,
    );

    expect(markup).toContain('role="dialog"');
    expect(markup).toContain('aria-modal="true"');
    expect(markup).toContain("Local repository");
    expect(markup).toContain("Absolute path on the backend host");
    expect(markup).toContain("Clone the repository first");
    expect(markup).toContain("URLs, file:// paths, and ~ are not expanded");
    expect(markup).toContain("KNOWLEDGE_ALLOWED_REPOSITORY_ROOTS");
    expect(markup).toContain("Code allow globs");
    expect(markup).toContain("Code deny globs");
    expect(markup).toContain("CocoIndex code discovery only");
    expect(markup).toContain("**/*.kt");
    expect(markup).toContain("**/*.css");
    expect(markup).toContain("Platform");
    expect(markup).toContain("Explicit read access");
    expect(markup).toContain("Users");
    expect(markup).toContain("Groups");
    expect(markup).toContain("Roles");
    expect(markup).toContain("Services");
    expect(markup).toContain("readable only by its installer");
    expect(markup).toContain("do not receive evidence read access");
  });

  it("labels Slack secret inputs as environment variable names and never password values", () => {
    const markup = renderToStaticMarkup(
      <ConnectSourceDialog
        initialType="slack"
        isOpen
        onClose={() => {}}
        onSubmit={() => {}}
      />,
    );

    expect(markup).toContain("Channel ID allowlist");
    expect(markup).toContain("Bot token secret reference");
    expect(markup).toContain("Environment variable name for a dedicated bot token only");
    expect(markup).toContain("Never enter the token value or use a personal user token");
    expect(markup).toContain("This demo does not use a Socket Mode app token");
    expect(markup).toContain("private channels are supported");
    expect(markup).toContain("shared Slack Connect channels are rejected");
    expect(markup).toContain("immediately queues an initial sync");
    expect(markup).toContain("bounded thread content");
    expect(markup).toContain("remote GitHub Copilot inference");
    expect(markup).toContain("ingestion-time distillation");
    expect(markup).toContain('pattern="[A-Z][A-Z0-9_]*"');
    expect(markup).not.toContain('type="password"');
  });

  it("renders Confluence allowlists and both secret references", () => {
    const markup = renderToStaticMarkup(
      <ConnectSourceDialog
        initialType="confluence"
        isOpen
        onClose={() => {}}
        onSubmit={() => {}}
      />,
    );

    expect(markup).toContain("Confluence base URL");
    expect(markup).toContain("Space key allowlist");
    expect(markup).toContain("Username secret reference");
    expect(markup).toContain("API token secret reference");
  });

  it("renders a Jira project allowlist separately from knowledge projects", () => {
    const markup = renderToStaticMarkup(
      <ConnectSourceDialog
        initialType="jira"
        isOpen
        onClose={() => {}}
        onSubmit={() => {}}
        projects={projects}
      />,
    );

    expect(markup).toContain("Jira base URL");
    expect(markup).toContain("Jira project key allowlist");
    expect(markup).toContain('name="jiraProjectKeys"');
    expect(markup).toContain("One to 100 Jira project keys");
    expect(markup).toContain("Knowledge projects");
    expect(markup).toContain("Username secret reference");
    expect(markup).toContain("API token secret reference");
  });

  it("states that access updates replace the complete explicit reader set", () => {
    const markup = renderToStaticMarkup(
      <ConnectSourceDialog
        intent="access"
        isOpen
        onClose={() => {}}
        onSubmit={() => {}}
        source={{ id: "repo-1", name: "Product repository" }}
      />,
    );

    expect(markup).toContain("Set read access for Product repository");
    expect(markup).toContain("Submitting replaces explicit reader mappings");
    expect(markup).toContain("Replace read access");
    expect(markup).not.toContain("Absolute path on the backend host");
  });

  it("wraps keyboard focus within its dialog controls", () => {
    const first = { id: "first" };
    const last = { id: "last" };

    expect(dialogTabTarget([first, last], last, false)).toBe(first);
    expect(dialogTabTarget([first, last], first, true)).toBe(last);
  });
});
