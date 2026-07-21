export function loadPermissionBearingRoute(client, route, options = {}) {
  if (route.name === "document") return client.getDocument(route.id, options);
  if (route.name === "project") return client.getProject(route.id, options);
  if (route.name === "answer") return client.getAnswer(route.id, options);
  if (route.name === "page") return client.getPage(route.id, options);
  return Promise.resolve(undefined);
}
