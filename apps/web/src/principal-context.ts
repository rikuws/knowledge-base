import type { KnowledgeBootstrap } from "./contracts";

interface BootstrapRuntime {
  runtime: Pick<KnowledgeBootstrap["runtime"], "principalContextRevision">;
}

export function bootstrapPrincipalContextRevision(
  bootstrap: BootstrapRuntime | null | undefined,
): string | undefined {
  const value = bootstrap?.runtime?.principalContextRevision;
  return typeof value === "string" && value.trim() ? value : undefined;
}

export function reconcilePrincipalContext(
  previousRevision: string | undefined,
  bootstrap: BootstrapRuntime | null | undefined,
): { revision: string | undefined; changed: boolean } {
  const revision = bootstrapPrincipalContextRevision(bootstrap);
  return {
    revision,
    changed:
      previousRevision !== undefined && previousRevision !== revision,
  };
}
