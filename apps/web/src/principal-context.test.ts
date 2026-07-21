import { describe, expect, it } from "vitest";
import type { KnowledgeRuntime } from "./contracts";
import { reconcilePrincipalContext } from "./principal-context";

type PrincipalContextRuntime = Pick<KnowledgeRuntime, "principalContextRevision">;

const contextARuntime = {
  principalContextRevision: "context-a",
} satisfies PrincipalContextRuntime;
const contextBRuntime = {
  principalContextRevision: "context-b",
} satisfies PrincipalContextRuntime;
const missingRevisionRuntime = {} satisfies PrincipalContextRuntime;

describe("principal context revision", () => {
  it("requires a permission-state reset when the opaque revision changes", () => {
    expect(
      reconcilePrincipalContext("context-a", {
        runtime: contextBRuntime,
      }),
    ).toEqual({ revision: "context-b", changed: true });
  });

  it("fails closed when a previously available revision disappears", () => {
    expect(
      reconcilePrincipalContext("context-a", { runtime: missingRevisionRuntime }),
    ).toEqual({ revision: undefined, changed: true });
  });

  it("does not treat the first observed opaque revision as an identity change", () => {
    expect(
      reconcilePrincipalContext(undefined, {
        runtime: contextARuntime,
      }),
    ).toEqual({ revision: "context-a", changed: false });
  });
});
