import { useCallback, useEffect, useState } from "react";
import type { KnowledgeScope } from "./contracts";

export type RouteView = "page" | "agent";
export type RouteName =
  | "home"
  | "ask"
  | "answer"
  | "page-new"
  | "page"
  | "pages"
  | "browse"
  | "document"
  | "project"
  | "projects"
  | "sources"
  | "not-found";

interface BaseRoute {
  name: RouteName;
  view: RouteView;
  key: string;
}

export type Route =
  | (BaseRoute & { name: "home" })
  | (BaseRoute & { name: "ask"; canonicalize?: true })
  | (BaseRoute & { name: "answer"; id: string })
  | (BaseRoute & { name: "page-new"; view: "page" })
  | (BaseRoute & { name: "page"; id: string; view: "page" })
  | (BaseRoute & { name: "pages"; view: "page" })
  | (BaseRoute & { name: "browse"; kind: string })
  | (BaseRoute & { name: "document"; id: string })
  | (BaseRoute & { name: "project"; id: string })
  | (BaseRoute & { name: "projects" })
  | (BaseRoute & { name: "sources" })
  | (BaseRoute & { name: "not-found"; path: string });

export interface NavigateOptions {
  replace?: boolean;
}

export type Navigate = (target: string, options?: NavigateOptions) => void;

function decoded(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

export function parseRoute(pathname = "/", search = ""): Route {
  const normalizedPath =
    pathname.length > 1 ? pathname.replace(/\/+$/u, "") : pathname;
  const parts = normalizedPath.split("/").filter(Boolean).map(decoded);
  const section = parts[0];
  const id = parts[1];
  const query = new URLSearchParams(search);
  const view = query.get("view") === "agent" ? "agent" : "page";

  if (parts.length === 0) return { name: "home", view, key: `home:${view}` };
  if (section === "ask") {
    return {
      name: "ask",
      view,
      key: "ask",
      ...(query.toString() ? { canonicalize: true } : {}),
    };
  }
  if (section === "answers" && id) {
    return { name: "answer", id, view, key: `answer:${id}:${view}` };
  }
  if (section === "pages" && id === "new" && parts.length === 2) {
    return { name: "page-new", view: "page", key: "page-new" };
  }
  if (section === "pages" && id) {
    return { name: "page", id, view: "page", key: `page:${id}` };
  }
  if (section === "pages") return { name: "pages", view: "page", key: "pages" };
  if (section === "browse") {
    const kind = id || query.get("kind") || "knowledge";
    return { name: "browse", kind, view, key: `browse:${kind}` };
  }
  if (section === "documents" && id) {
    return {
      name: "document",
      id,
      view,
      key: `document:${id}:${view}`,
    };
  }
  if (section === "projects" && id) {
    return { name: "project", id, view, key: `project:${id}` };
  }
  if (section === "projects") return { name: "projects", view, key: "projects" };
  if (section === "sources") return { name: "sources", view, key: "sources" };
  return { name: "not-found", path: normalizedPath, view, key: `404:${normalizedPath}` };
}

function browserLocation(): Route {
  if (typeof window === "undefined") return parseRoute();
  return parseRoute(window.location.pathname, window.location.search);
}

export function useHistoryRouter(): { navigate: Navigate; route: Route } {
  const [route, setRoute] = useState<Route>(browserLocation);

  useEffect(() => {
    function handleLocation() {
      setRoute(browserLocation());
    }
    window.addEventListener("popstate", handleLocation);
    return () => window.removeEventListener("popstate", handleLocation);
  }, []);

  const navigate = useCallback<Navigate>((target, { replace = false } = {}) => {
    const current = `${window.location.pathname}${window.location.search}`;
    if (target === current && !replace) return;
    window.history[replace ? "replaceState" : "pushState"]({}, "", target);
    setRoute(browserLocation());
    const reduceMotion = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
    window.scrollTo?.({ top: 0, behavior: reduceMotion ? "auto" : "smooth" });
  }, []);

  return { navigate, route };
}

export function documentPath(id: string, view: RouteView = "page"): string {
  return `/documents/${encodeURIComponent(id)}${view === "agent" ? "?view=agent" : ""}`;
}

export function answerPath(id: string, view: RouteView = "page"): string {
  return `/answers/${encodeURIComponent(id)}${view === "agent" ? "?view=agent" : ""}`;
}

export function pagePath(id: string): string {
  return `/pages/${encodeURIComponent(id)}`;
}

export function buildAskPath(_question?: string, _scope?: KnowledgeScope): string {
  return "/ask";
}
