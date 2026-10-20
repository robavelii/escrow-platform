import type { NextConfig } from "next";

// A static site: no Node server in production. Pages are client components that call core-api on the same origin
// (README.md). In development, /v1 is forwarded to the backend.
const config: NextConfig = {
  output: "export",
  images: { unoptimized: true },
  trailingSlash: true,
  reactStrictMode: true,
  poweredByHeader: false,
  ...(process.env.NODE_ENV === "development" && {
    async rewrites() {
      return [{ source: "/v1/:path*", destination: `${process.env.CORE_API ?? "http://localhost:8080"}/v1/:path*` }];
    },
  }),
};

export default config;
