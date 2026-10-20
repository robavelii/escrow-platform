/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// The console calls admin-api on its own origin: in development Vite forwards /admin/v1 to the backend, in production
// the same host serves both behind Cloudflare Access (README.md). No CORS, and the Access cookie covers both.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      "/admin/v1": { target: process.env.ADMIN_API ?? "http://localhost:8080", changeOrigin: false },
    },
  },
  // One internal bundle, mostly antd and Refine; it is served once per operator session.
  build: { sourcemap: false, chunkSizeWarningLimit: 2000 },
  test: {
    environment: "jsdom",
    globals: true,
    setupFiles: ["src/test/setup.ts"],
  },
});
