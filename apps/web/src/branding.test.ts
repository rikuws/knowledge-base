// @vitest-environment jsdom

import { beforeEach, describe, expect, it } from "vitest";
import {
  applyBrandConfig,
  brandConfig,
  FINTRAFFIC_BRAND,
  loadBrandConfig,
  resolveBrandConfig,
} from "./branding";

describe("branding configuration", () => {
  beforeEach(() => {
    document.head.innerHTML = [
      '<meta name="theme-color" content="#ffffff">',
      '<link rel="icon" href="/favicon.svg">',
    ].join("");
    document.documentElement.removeAttribute("style");
  });

  it("uses Fintraffic branding by default", () => {
    expect(resolveBrandConfig()).toEqual(FINTRAFFIC_BRAND);
  });

  it("merges a partial company theme and ignores unsafe color values", () => {
    const config = resolveBrandConfig({
      title: "Acme Knowledge",
      documentTitle: "Acme Knowledge Base",
      logoSrc: "/acme.svg",
      showWorkspaceName: true,
      colors: {
        action: "#663399",
        canvas: "url(https://example.com/tracker)",
      },
    });

    expect(config.title).toBe("Acme Knowledge");
    expect(config.logoSrc).toBe("/acme.svg");
    expect(config.showWorkspaceName).toBe(true);
    expect(config.colors.action).toBe("#663399");
    expect(config.colors.canvas).toBe(FINTRAFFIC_BRAND.colors.canvas);
  });

  it("applies the title, favicon, theme color, and semantic CSS variables", () => {
    const config = resolveBrandConfig({
      title: "Acme",
      documentTitle: "Acme Search",
      faviconSrc: "/acme.svg",
      colors: { action: "#663399", canvas: "#FAFAFA" },
    });

    applyBrandConfig(config, document);

    expect(document.title).toBe("Acme Search");
    expect(document.querySelector('link[rel="icon"]')?.getAttribute("href")).toBe("/acme.svg");
    expect(document.querySelector('meta[name="theme-color"]')?.getAttribute("content")).toBe("#FAFAFA");
    expect(document.documentElement.style.getPropertyValue("--primary-strong")).toBe("#663399");
  });

  it("loads and normalizes replaceable deployment branding", async () => {
    const fetchImpl = async (url: string, options: RequestInit) => {
      expect(url).toBe("/brand-config.json");
      expect(options).toMatchObject({ cache: "no-store", credentials: "same-origin" });
      return {
        ok: true,
        json: async () => ({ title: "Acme", colors: { action: "#663399" } }),
      };
    };

    await expect(loadBrandConfig(fetchImpl)).resolves.toMatchObject({
      title: "Acme",
      colors: { action: "#663399" },
    });
  });

  it("keeps checked-in branding when deployment configuration is unavailable", async () => {
    await expect(loadBrandConfig(async () => ({
      ok: false,
      json: async () => ({ title: "Ignored" }),
    }))).resolves.toBe(brandConfig);
    await expect(loadBrandConfig(async () => {
      throw new Error("offline");
    })).resolves.toBe(brandConfig);
  });
});
