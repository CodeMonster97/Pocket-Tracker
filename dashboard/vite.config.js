import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

// Local dev server proxies /api and /healthz so the browser only talks to
// localhost:5173 (no CORS setup needed). By default it proxies to the deployed
// Render backend; override with VITE_DEV_API_TARGET in dashboard/.env.local,
// e.g. http://localhost:8080 for a local backend.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const target = env.VITE_DEV_API_TARGET || 'https://pocket-tracker-yk2f.onrender.com';
  const proxy = {
    target,
    changeOrigin: true,
    configure(proxyServer) {
      // A transient TLS/connect failure to Render (or a sleeping free instance)
      // should return a JSON error rather than an empty 500 response.
      proxyServer.on('error', (err, req, res) => {
        console.error(`[vite] proxy error ${req.method} ${req.url}: ${err.message}`);
        if (res && typeof res.writeHead === 'function' && !res.headersSent) {
          res.writeHead(502, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              error: {
                code: 'UPSTREAM_UNAVAILABLE',
                message: 'Cannot reach the backend right now. Check your connection and try again.',
              },
            })
          );
        }
      });
    },
  };
  return {
    // Relative asset paths so the same build works when served by Vite/web
    // and when loaded from disk by the Electron desktop shell.
    base: './',
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        '/api': proxy,
        '/healthz': proxy,
      },
    },
    build: {
      outDir: 'dist',
      sourcemap: false,
      target: 'es2020',
    },
  };
});
