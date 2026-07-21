import { expect, test, type Page, type Route } from "@playwright/test";

const browserErrors = new WeakMap<Page, string[]>();

test.beforeEach(async ({ page }) => {
  const errors: string[] = [];
  browserErrors.set(page, errors);
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("console", (message) => {
    if (message.type() === "error" && !message.text().includes("Failed to load resource")) {
      errors.push(message.text());
    }
  });
});

test.afterEach(async ({ page }) => {
  expect(browserErrors.get(page) ?? []).toEqual([]);
});

const document = {
  id: "rollback-guide",
  title: "Payments rollback guide",
  kind: "markdown",
  summary: "Recover the payments service safely.",
  bodyMarkdown: "# Payments rollback guide\n\nRecover the payments service safely.",
  authority: "authoritative",
  freshness: { status: "current", label: "Current" },
  sourceId: "payments-repository",
  sourceLocator: "payments/docs/rollback.md",
  tags: ["payments", "runbook"],
  relatedIds: [],
};

const project = {
  id: "payments",
  name: "Payments platform",
  summary: "Source-backed operating knowledge for payments.",
  status: "active",
  ownerName: "Platform team",
  documentIds: [document.id],
  sourceIds: ["payments-repository"],
  documents: [document],
};

const source = {
  id: "payments-repository",
  name: "Payments repository",
  kind: "repository",
  description: "Reviewed payments documentation.",
  status: "ready",
  health: "healthy",
  permission: "Source permissions enforced",
  documentCount: 1,
  authority: "authoritative",
};

const bootstrap = {
  workspace: {
    id: "workspace",
    name: "Engineering knowledge",
    description: "Permission-aware engineering knowledge.",
    generatedAt: "2026-07-21T08:00:00Z",
    productName: "Knowledge",
  },
  documents: [document],
  recentDocuments: [document],
  featuredDocuments: [document],
  projects: [project],
  sources: [source],
  suggestedQuestions: ["How do we recover payments?"],
  stats: {
    documentCount: 1,
    sourceCount: 1,
    projectCount: 1,
    authoritativeCount: 1,
    reviewCount: 0,
  },
  runtime: {
    mode: "live",
    principalContextRevision: "e2e-principal",
    sourceManagement: "allowed",
  },
};

const insufficientAnswer = {
  id: "answer-e2e",
  question: "What is the unsupported recovery procedure?",
  answerMarkdown: "## No supported procedure\n\nThe accessible evidence does not support one.",
  insufficientEvidence: true,
  scope: { type: "workspace", label: "All knowledge" },
  citations: [],
  followUps: [],
  createdAt: "2026-07-21T08:05:00Z",
  detail: "balanced",
  confidence: 0,
  warnings: [],
};

async function json(route: Route, body: unknown, status = 200) {
  await route.fulfill({
    status,
    contentType: "application/json",
    body: JSON.stringify(body),
  });
}

async function installLiveApi(page: Page) {
  await page.route("**/api/**", async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;

    if (request.method() === "GET" && path === "/api/bootstrap") {
      return json(route, bootstrap);
    }
    if (request.method() === "GET" && path === "/api/documents") {
      return json(route, { items: [document], total: 1 });
    }
    if (request.method() === "GET" && path === "/api/projects") {
      return json(route, { items: [project] });
    }
    if (request.method() === "GET" && path === "/api/pages") {
      return json(route, { items: [] });
    }
    if (request.method() === "POST" && path === "/api/ask") {
      return json(route, insufficientAnswer);
    }
    if (request.method() === "GET" && path === "/api/answers/answer-e2e") {
      return json(route, insufficientAnswer);
    }
    if (request.method() === "GET" && path === "/api/documents/rollback-guide") {
      return json(route, { document, related: [] });
    }

    return json(route, { message: `Unexpected e2e request: ${request.method()} ${path}` }, 500);
  });
}

test("moves through source-backed workspace routes", async ({ page }) => {
  await installLiveApi(page);
  await page.goto("/");

  await expect(page.getByRole("heading", { name: "Ask what your team knows." })).toBeVisible();
  await expect(page.getByText("Engineering knowledge", { exact: true }).first()).toBeVisible();

  await page.getByRole("button", { name: "Browse", exact: true }).click();
  await expect(page).toHaveURL(/\/browse$/u);
  await expect(page.getByText("Payments rollback guide", { exact: true })).toBeVisible();

  await page.getByRole("button", { name: "Projects", exact: true }).click();
  await expect(page).toHaveURL(/\/projects$/u);
  await expect(page.getByRole("heading", { name: "Payments platform" })).toBeVisible();

  await page.getByRole("button", { name: /Admin/u }).click();
  await expect(page).toHaveURL(/\/sources$/u);
  await expect(page.getByRole("heading", { name: "Sources" })).toBeVisible();
  await expect(page.getByText("Payments repository", { exact: true })).toBeVisible();
});

test("preserves explicit insufficient-evidence behavior", async ({ page }) => {
  await installLiveApi(page);
  await page.goto("/");

  await page.getByLabel("Question").fill("What is the unsupported recovery procedure?");
  await page.getByRole("button", { name: "Ask question" }).click();

  await expect(page).toHaveURL(/\/answers\/answer-e2e$/u);
  await expect(page.getByRole("heading", {
    name: "What is the unsupported recovery procedure?",
  })).toBeVisible();
  await expect(page.getByText("Insufficient evidence", { exact: true })).toBeVisible();
  await expect(page.getByText("No source excerpt met the evidence threshold for this question."))
    .toBeVisible();
});

test("shows an honest offline state and restores mobile navigation focus", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.route("**/api/**", (route) => route.abort("connectionfailed"));
  await page.goto("/");

  await expect(page.getByText("Local evidence mode.", { exact: true })).toBeVisible();
  await expect(page.getByText(/No local or sample knowledge has been loaded/u)).toBeVisible();

  const trigger = page.getByRole("button", { name: "Open navigation" });
  await trigger.click();
  await expect(page.getByRole("dialog", { name: "Workspace navigation" })).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog", { name: "Workspace navigation" })).toBeHidden();
  await expect(trigger).toBeFocused();
});
