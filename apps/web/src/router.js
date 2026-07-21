import { useCallback, useEffect, useState } from "react";

function decoded(value) {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

export function parseRoute(pathname = "/", search = "") {
  const normalizedPath =
    pathname.length > 1 ? pathname.replace(/\/+$/u, "") : pathname;
  const parts = normalizedPath.split("/").filter(Boolean).map(decoded);
  const query = new URLSearchParams(search);
  const view = query.get("view") === "agent" ? "agent" : "page";

  if (parts.length === 0) return { name: "home", view, key: `home:${view}` };
  if (parts[0] === "ask") {
    return {
      name: "ask",
      view,
      key: "ask",
      ...(query.toString() ? { canonicalize: true } : {}),
    };
  }
  if (parts[0] === "answers" && parts[1]) {
    return { name: "answer", id: parts[1], view, key: `answer:${parts[1]}:${view}` };
  }
  if (parts[0] === "pages" && parts[1] === "new" && parts.length === 2) {
    return { name: "page-new", view: "page", key: "page-new" };
  }
  if (parts[0] === "pages" && parts[1]) {
    return { name: "page", id: parts[1], view: "page", key: `page:${parts[1]}` };
  }
  if (parts[0] === "pages") return { name: "pages", view: "page", key: "pages" };
  if (parts[0] === "browse") {
    const kind = parts[1] || query.get("kind") || "knowledge";
    return { name: "browse", kind, view, key: `browse:${kind}` };
  }
  if (parts[0] === "documents" && parts[1]) {
    return {
      name: "document",
      id: parts[1],
      view,
      key: `document:${parts[1]}:${view}`,
    };
  }
  if (parts[0] === "projects" && parts[1]) {
    return { name: "project", id: parts[1], view, key: `project:${parts[1]}` };
  }
  if (parts[0] === "projects") return { name: "projects", view, key: "projects" };
  if (parts[0] === "sources") return { name: "sources", view, key: "sources" };
  return { name: "not-found", path: normalizedPath, view, key: `404:${normalizedPath}` };
}

function browserLocation() {
  if (typeof window === "undefined") return parseRoute();
  return parseRoute(window.location.pathname, window.location.search);
}

export function useHistoryRouter() {
  const [route, setRoute] = useState(browserLocation);

  useEffect(() => {
    function handleLocation() {
      setRoute(browserLocation());
    }
    window.addEventListener("popstate", handleLocation);
    return () => window.removeEventListener("popstate", handleLocation);
  }, []);

  const navigate = useCallback((target, { replace = false } = {}) => {
    const current = `${window.location.pathname}${window.location.search}`;
    if (target === current && !replace) return;
    window.history[replace ? "replaceState" : "pushState"]({}, "", target);
    setRoute(browserLocation());
    const reduceMotion = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
    window.scrollTo?.({ top: 0, behavior: reduceMotion ? "auto" : "smooth" });
  }, []);

  return { navigate, route };
}

export function documentPath(id, view = "page") {
  return `/documents/${encodeURIComponent(id)}${view === "agent" ? "?view=agent" : ""}`;
}

export function answerPath(id, view = "page") {
  return `/answers/${encodeURIComponent(id)}${view === "agent" ? "?view=agent" : ""}`;
}

export function pagePath(id) {
  return `/pages/${encodeURIComponent(id)}`;
}

export function buildAskPath() {
  return "/ask";
}
