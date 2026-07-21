const COLOR_PROPERTIES = Object.freeze({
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

export const FINTRAFFIC_BRAND = Object.freeze({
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
  }),
});

function nonEmptyString(value, fallback) {
  return typeof value === "string" && value.trim() ? value.trim() : fallback;
}

function assetSource(value, fallback) {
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

function cssColor(value) {
  if (typeof value !== "string") return "";
  const color = value.trim();
  if (!color || /[;{}]|url\s*\(/i.test(color)) return "";
  if (typeof globalThis.CSS?.supports === "function") {
    return globalThis.CSS.supports("color", color) ? color : "";
  }
  return color;
}

export function resolveBrandConfig(candidate = globalThis.__KNOWLEDGE_BRAND__) {
  const source = candidate && typeof candidate === "object" ? candidate : {};
  const configuredColors = source.colors && typeof source.colors === "object"
    ? source.colors
    : {};
  const colors = { ...FINTRAFFIC_BRAND.colors };
  for (const name of Object.keys(COLOR_PROPERTIES)) {
    const value = cssColor(configuredColors[name]);
    if (value) colors[name] = value;
  }

  return {
    title: nonEmptyString(source.title, FINTRAFFIC_BRAND.title),
    documentTitle: nonEmptyString(source.documentTitle, FINTRAFFIC_BRAND.documentTitle),
    logoSrc: assetSource(source.logoSrc, FINTRAFFIC_BRAND.logoSrc),
    faviconSrc: assetSource(source.faviconSrc, FINTRAFFIC_BRAND.faviconSrc),
    showWorkspaceName: source.showWorkspaceName === true,
    colors,
  };
}

export function applyBrandConfig(config, documentValue = globalThis.document) {
  if (!documentValue) return;
  const root = documentValue.documentElement;
  for (const [name, property] of Object.entries(COLOR_PROPERTIES)) {
    root.style.setProperty(property, config.colors[name]);
  }
  documentValue.title = config.documentTitle;
  const themeColor = documentValue.querySelector('meta[name="theme-color"]');
  themeColor?.setAttribute("content", config.colors.canvas);
  const favicon = documentValue.querySelector('link[rel="icon"]');
  if (favicon && config.faviconSrc) favicon.setAttribute("href", config.faviconSrc);
}

export const brandConfig = resolveBrandConfig();
