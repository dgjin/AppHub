import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import path from 'path';
import {defineConfig} from 'vite';

export default defineConfig(() => {
  return {
    plugins: [react(), tailwindcss()],
    resolve: {
      alias: {
        '@': path.resolve(__dirname, '.'),
      },
    },
    server: {
      // Same-origin proxy to the local Spring backend. The browser only ever
      // calls relative /api/v1 paths; no CORS is opened on the API side.
      // APPHUB_API_PROXY_TARGET lets the isolated CI E2E stack point at its own
      // API port; unset, it is the canonical local backend.
      proxy: {
        '/api/v1': {
          target: process.env.APPHUB_API_PROXY_TARGET ?? 'http://127.0.0.1:8081',
          changeOrigin: false,
        },
      },
      // HMR is disabled in AI Studio via DISABLE_HMR env var.
      // Do not modifyâfile watching is disabled to prevent flickering during agent edits.
      hmr: process.env.DISABLE_HMR !== 'true',
      // Disable file watching when DISABLE_HMR is true to save CPU during agent edits.
      watch: process.env.DISABLE_HMR === 'true' ? null : {},
    },
  };
});
