import { describe, expect, it } from "vitest";
import {
  isSafeSourceLocator,
  resolveRepositoryReference,
} from "./source-locator.js";

describe("source locators", () => {
  it("accepts privacy-preserving repository-relative locators", () => {
    expect(isSafeSourceLocator("payments-api/docs/overview.md")).toBe(true);
    expect(isSafeSourceLocator("järjestelmä/overview notes.md")).toBe(true);
  });

  it.each([
    "payments-api/overview.md\nopen -a Calculator",
    "/Users/example/payments-api/overview.md",
    "payments-api/../secrets.md",
    "payments-api/%2e%2e/secrets.md",
    "payments-api/%252e%252e/secrets.md",
    "payments-api/docs%2foverview.md",
    "https://example.com/overview.md",
    "payments-api\\overview.md",
    "payments-api/overview.md#purpose",
  ])("rejects unsafe or non-path locator %s", (locator) => {
    expect(isSafeSourceLocator(locator)).toBe(false);
  });

  it("resolves document and repository-root references without escaping", () => {
    expect(
      resolveRepositoryReference(
        "payments-api/docs/overview.md",
        "../architecture/overview.md#events",
      ),
    ).toBe("payments-api/architecture/overview.md");
    expect(
      resolveRepositoryReference(
        "payments-api/docs/overview.md",
        "/images/context.png",
      ),
    ).toBe("payments-api/images/context.png");
    expect(
      resolveRepositoryReference(
        "payments-api/docs/overview.md",
        "?view=compact",
      ),
    ).toBe("payments-api/docs/overview.md");
    expect(
      resolveRepositoryReference(
        "payments-api/docs/overview.md",
        "../../../../etc/passwd",
      ),
    ).toBeUndefined();
  });
});
