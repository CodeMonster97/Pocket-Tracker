// Copies the built React dashboard into desktop/renderer so Electron can load
// it from disk (and so the packager includes it in the asar).
import { cpSync, existsSync, mkdirSync, rmSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '..');
const src = resolve(root, '..', 'dashboard', 'dist');
const dest = resolve(root, 'renderer');

if (!existsSync(resolve(src, 'index.html'))) {
  console.error('Dashboard build not found at dashboard/dist. Run "npm run build:dashboard" first.');
  process.exit(1);
}

rmSync(dest, { recursive: true, force: true });
mkdirSync(dest, { recursive: true });
cpSync(src, dest, { recursive: true });
console.log(`Staged dashboard build into ${dest}`);
