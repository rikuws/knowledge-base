import { describe, expect, it } from "vitest";
import { reconcilePrincipalContext } from "./principal-context.js";

describe("principal context revision", () => {
  it("requires a permission-state reset when the opaque revision changes", () => {
    expect(
      reconcilePrincipalContext("context-a", {
        runtime: { principalContextRevision: "context-b" },
      }),
    ).toEqual({ revision: "context-b", changed: true });
  });

  it("fails closed when a previously available revision disappears", () => {
    expect(reconcilePrincipalContext("context-a", { runtime: {} })).toEqual({
      revision: undefined,
      changed: true,
    });
  });

  it("does not treat the first observed opaque revision as an identity change", () => {
    expect(
      reconcilePrincipalContext(undefined, {
        runtime: { principalContextRevision: "context-a" },
      }),
    ).toEqual({ revision: "context-a", changed: false });
  });
});
