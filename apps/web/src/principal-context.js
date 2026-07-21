export function bootstrapPrincipalContextRevision(bootstrap) {
  const value = bootstrap?.runtime?.principalContextRevision;
  return typeof value === "string" && value.trim() ? value : undefined;
}

export function reconcilePrincipalContext(previousRevision, bootstrap) {
  const revision = bootstrapPrincipalContextRevision(bootstrap);
  return {
    revision,
    changed:
      previousRevision !== undefined && previousRevision !== revision,
  };
}
