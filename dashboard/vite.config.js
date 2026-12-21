import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

// Local dev server proxies /api and /healthz so the browser only talks to
// localhost:5173 (no CORS setup needed). By default it proxies to the deployed
// Render backend; override with VITE_DEV_API_TARGET in dashboard/.env.local,
// e.g. http://localhost:8080 for a local backend.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const target = env.VITE_DEV_API_TARGET || 'https://pocket-tracker-yk2f.onrender.com';
  return {
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        '/api': { target, changeOrigin: true },
        '/healthz': { target, changeOrigin: true },
      },
    },
    build: {
      outDir: 'dist',
      sourcemap: false,
      target: 'es2020',
    },
  };
});
