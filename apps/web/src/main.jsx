import React from "react";
import { createRoot } from "react-dom/client";
import "@fontsource-variable/inter";
import "@fontsource-variable/jetbrains-mono";
import "@fontsource-variable/newsreader";
import { App } from "./App.jsx";
import { applyBrandConfig, brandConfig } from "./branding.js";
import "./styles.css";
import "./lean.css";

applyBrandConfig(brandConfig);

const root = document.getElementById("root");
createRoot(root).render(
  <React.StrictMode>
    <App brand={brandConfig} />
  </React.StrictMode>,
);
