import { defineConfig } from "vite";
import solid from "vite-plugin-solid";

export default defineConfig({
  plugins: [solid()],
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: "http://127.0.0.1:8766",
        changeOrigin: true,
        // The server answers only its own pages. Requests from the dev server's pages count as
        // that; any other Origin is passed on unchanged, and refused there.
        bypass: (request) => {
          if (request.headers.origin === `http://${request.headers.host}`) {
            delete request.headers.origin;
          }
        },
      },
    },
  },
  build: {
    outDir: "../src/main/resources/static",
    emptyOutDir: true,
  },
});
