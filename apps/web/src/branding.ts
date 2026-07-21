const BRAND_COLOR_NAMES = [
  "canvas",
  "panel",
  "surface",
  "surfaceStrong",
  "text",
  "textSoft",
  "textMuted",
  "textFaint",
  "border",
  "borderStrong",
  "brandAccent",
  "action",
  "actionHover",
  "actionSoft",
  "actionText",
  "link",
  "success",
  "successSoft",
  "successText",
  "warning",
  "warningSoft",
  "warningText",
  "danger",
  "dangerSoft",
  "overlay",
  "shadow",
  "codeBackground",
  "codeBorder",
  "codeText",
  "codeTextSoft",
  "toastBackground",
  "toastText",
] as const;

export type BrandColorName = (typeof BRAND_COLOR_NAMES)[number];

const COLOR_PROPERTIES: Readonly<Record<BrandColorName, string>> = Object.freeze({
  canvas: "--bg",
  panel: "--panel",
  surface: "--surface",
  surfaceStrong: "--surface-strong",
  text: "--ink",
  textSoft: "--ink-soft",
  textMuted: "--muted",
  textFaint: "--faint",
  border: "--line",
  borderStrong: "--line-strong",
  brandAccent: "--primary",
  action: "--primary-strong",
  actionHover: "--primary-ink",
  actionSoft: "--primary-soft",
  actionText: "--primary-contrast",
  link: "--link",
  success: "--success",
  successSoft: "--success-soft",
  successText: "--success-ink",
  warning: "--warning",
  warningSoft: "--warning-soft",
  warningText: "--warning-ink",
  danger: "--danger",
  dangerSoft: "--danger-soft",
  overlay: "--overlay",
  shadow: "--shadow",
  codeBackground: "--code-bg",
  codeBorder: "--code-line",
  codeText: "--code-ink",
  codeTextSoft: "--code-ink-soft",
  toastBackground: "--toast-bg",
  toastText: "--toast-ink",
});

export type BrandColors = Record<BrandColorName, string>;

export interface BrandConfig {
  title: string;
  documentTitle: string;
  logoSrc: string;
  faviconSrc: string;
  showWorkspaceName: boolean;
  colors: BrandColors;
}

export interface BrandConfigFetchResponse {
  ok: boolean;
  json(): Promise<unknown>;
}

export type BrandConfigFetch = (
  url: string,
  options: RequestInit,
) => Promise<BrandConfigFetchResponse>;

declare global {
  var __KNOWLEDGE_BRAND__: unknown;
}

export const FINTRAFFIC_BRAND: Readonly<BrandConfig> = Object.freeze({
  title: "FinTraffic",
  documentTitle: "FinTraffic Knowledge",
  logoSrc: "/fintraffic-mark.svg",
  faviconSrc: "/fintraffic-mark.svg",
  showWorkspaceName: false,
  colors: Object.freeze({
    canvas: "#F6F6F6",
    panel: "#FFFFFF",
    surface: "#F6F6F6",
    surfaceStrong: "#CDCDD7",
    text: "#000000",
    textSoft: "#2C2C44",
    textMuted: "#505064",
    textFaint: "#9696AA",
    border: "#CDCDD7",
    borderStrong: "#9696AA",
    brandAccent: "#00FFCD",
    action: "#0034AC",
    actionHover: "#001C5B",
    actionSoft: "#EAFFF8",
    actionText: "#FFFFFF",
    link: "#0034AC",
    success: "#25A794",
    successSoft: "#EAFFF8",
    successText: "#005F61",
    warning: "#EEC200",
    warningSoft: "#FFFADB",
    warningText: "#6C3E05",
    danger: "#B40000",
    dangerSoft: "#FFF0ED",
    overlay: "rgb(0 0 0 / 42%)",
    shadow: "rgb(0 0 0 / 22%)",
    codeBackground: "#202647",
    codeBorder: "#505064",
    codeText: "#FFFFFF",
    codeTextSoft: "#CDCDD7",
    toastBackground: "#000000",
    toastText: "#FFFFFF",
  } satisfies BrandColors),
});

type JsonObject = Readonly<Record<string, unknown>>;

function isJsonObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function record(value: unknown): JsonObject {
  return isJsonObject(value) ? value : {};
}

function nonEmptyString(value: unknown, fallback: string): string {
  return typeof value === "string" && value.trim() ? value.trim() : fallback;
}

function assetSource(value: unknown, fallback: string): string {
  if (typeof value !== "string") return fallback;
  const source = value.trim();
  if (!source) return "";
  try {
    const url = new URL(source, globalThis.location?.href || "http://localhost/");
    return ["http:", "https:", "data:"].includes(url.protocol) ? source : fallback;
  } catch {
    return fallback;
  }
}

function cssColor(value: unknown): string {
  if (typeof value !== "string") return "";
  const color = value.trim();
  if (!color || /[;{}]|url\s*\(/i.test(color)) return "";
  if (typeof globalThis.CSS?.supports === "function") {
    return globalThis.CSS.supports("color", color) ? color : "";
  }
  return color;
}

export function resolveBrandConfig(
  candidate: unknown = globalThis.__KNOWLEDGE_BRAND__,
): BrandConfig {
  const source = record(candidate);
  const configuredColors = record(source["colors"]);
  const colors = { ...FINTRAFFIC_BRAND.colors };
  for (const name of BRAND_COLOR_NAMES) {
    const value = cssColor(configuredColors[name]);
    if (value) colors[name] = value;
  }

  return {
    title: nonEmptyString(source["title"], FINTRAFFIC_BRAND.title),
    documentTitle: nonEmptyString(source["documentTitle"], FINTRAFFIC_BRAND.documentTitle),
    logoSrc: assetSource(source["logoSrc"], FINTRAFFIC_BRAND.logoSrc),
    faviconSrc: assetSource(source["faviconSrc"], FINTRAFFIC_BRAND.faviconSrc),
    showWorkspaceName: source["showWorkspaceName"] === true,
    colors,
  };
}

export function applyBrandConfig(
  config: BrandConfig,
  documentValue: Document | undefined = globalThis.document,
): void {
  if (!documentValue) return;
  const root = documentValue.documentElement;
  for (const name of BRAND_COLOR_NAMES) {
    const property = COLOR_PROPERTIES[name];
    root.style.setProperty(property, config.colors[name]);
  }
  documentValue.title = config.documentTitle;
  const themeColor = documentValue.querySelector<HTMLMetaElement>(
    'meta[name="theme-color"]',
  );
  themeColor?.setAttribute("content", config.colors.canvas);
  const favicon = documentValue.querySelector<HTMLLinkElement>('link[rel="icon"]');
  if (favicon && config.faviconSrc) favicon.setAttribute("href", config.faviconSrc);
}

export const brandConfig: BrandConfig = resolveBrandConfig();

/** Load replaceable deployment branding without making app startup fragile. */
export async function loadBrandConfig(
  fetchImpl: BrandConfigFetch = globalThis.fetch,
): Promise<BrandConfig> {
  if (typeof fetchImpl !== "function") return brandConfig;
  try {
    const response = await fetchImpl("/brand-config.json", {
      cache: "no-store",
      credentials: "same-origin",
    });
    if (!response.ok) return brandConfig;
    const payload = await response.json();
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return brandConfig;
    }
    return resolveBrandConfig(payload);
  } catch {
    return brandConfig;
  }
}
