/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// The hosted terminal page (ADR 0026) calls /terminal/... on its own origin; Vite forwards it to the
// processor, so the processor needs no CORS configuration. Compose does the same with a proxy.
const processor = process.env.PROCESSOR_URL ?? "http://localhost:8082";

export default defineConfig({
  plugins: [react()],
  server: { port: 5174, proxy: { "/terminal": processor } },
  preview: { port: 5174, proxy: { "/terminal": processor } },
  test: {
    environment: "jsdom",
    setupFiles: ["src/test-setup.ts"],
    include: ["src/**/*.test.{ts,tsx}"],
  },
});
