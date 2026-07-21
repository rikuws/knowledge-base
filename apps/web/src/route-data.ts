import type { DocumentDetailResponse, RequestOptions } from "./api-client";
import type {
  KnowledgeAnswer,
  KnowledgePage,
  KnowledgeProject,
} from "./contracts";

export type PermissionBearingRoute =
  | { name: "document"; id: string }
  | { name: "project"; id: string }
  | { name: "answer"; id: string }
  | { name: "page"; id: string };

interface PermissionRouteClient {
  getDocument(id: string, options?: RequestOptions): Promise<DocumentDetailResponse>;
  getProject(id: string, options?: RequestOptions): Promise<KnowledgeProject>;
  getAnswer(id: string, options?: RequestOptions): Promise<KnowledgeAnswer>;
  getPage(id: string, options?: RequestOptions): Promise<KnowledgePage>;
}

export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: { name: "document"; id: string },
  options?: RequestOptions,
): Promise<DocumentDetailResponse>;
export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: { name: "project"; id: string },
  options?: RequestOptions,
): Promise<KnowledgeProject>;
export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: { name: "answer"; id: string },
  options?: RequestOptions,
): Promise<KnowledgeAnswer>;
export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: { name: "page"; id: string },
  options?: RequestOptions,
): Promise<KnowledgePage>;
export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: PermissionBearingRoute,
  options?: RequestOptions,
): Promise<DocumentDetailResponse | KnowledgeProject | KnowledgeAnswer | KnowledgePage>;
export function loadPermissionBearingRoute(
  client: PermissionRouteClient,
  route: PermissionBearingRoute,
  options: RequestOptions = {},
): Promise<DocumentDetailResponse | KnowledgeProject | KnowledgeAnswer | KnowledgePage> {
  switch (route.name) {
    case "document":
      return client.getDocument(route.id, options);
    case "project":
      return client.getProject(route.id, options);
    case "answer":
      return client.getAnswer(route.id, options);
    case "page":
      return client.getPage(route.id, options);
  }
}
