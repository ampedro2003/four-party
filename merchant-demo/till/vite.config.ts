/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import { defineConfig, type ProxyOptions } from "vite";
import { allowed } from "./src/proxy";

// The till's server side (ADR 0027): /api goes to the processor with the merchant's key added, for
// the three calls the till makes and nothing else. The key never reaches the browser.
const processor = process.env.PROCESSOR_URL ?? "http://localhost:8082";
const key = process.env.MERCHANT_API_KEY ?? "sk_dev_coffee_corner_change_me";

const api: ProxyOptions = {
  target: processor,
  rewrite: (path) => path.replace(/^\/api/, ""),
  // Replaces whatever Authorization the browser sent.
  headers: { Authorization: `Bearer ${key}` },
  bypass: (req, res) => {
    if (allowed(req.method, req.url)) return undefined;
    res?.writeHead(404, { "Content-Type": "application/json" });
    res?.end('{"code":"NOT_FOUND","message":"Not available through the till."}');
    return false;
  },
};

export default defineConfig({
  plugins: [react()],
  server: { port: 5175, proxy: { "/api": api } },
  preview: { port: 5175, proxy: { "/api": api } },
  test: {
    environment: "jsdom",
    setupFiles: ["src/test-setup.ts"],
    include: ["src/**/*.test.{ts,tsx}"],
  },
});
