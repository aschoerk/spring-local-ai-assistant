// Minimal static file server for the UI tests.
//
// Serves src/main/resources/static (the same files Spring Boot serves) on
// 127.0.0.1:4173. The /api/* endpoints are mocked inside the Playwright tests
// with page.route(), so no Java process or network access is needed.
//
// The Angular UI (ui/) is built into src/main/resources/static/angular and served
// under /angular/, exactly where Spring Boot serves it. Build it first with
// `npm run build` in ui/. "/" serves the same index file, as IndexController does.
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(new URL('.', import.meta.url));
const staticRoot = resolve(here, '..', 'src', 'main', 'resources', 'static');
const angularRoot = resolve(staticRoot, 'angular');
const port = Number(process.env.E2E_PORT || 4173);

const types = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
};

async function send(res, file) {
  const body = await readFile(file);
  res.writeHead(200, {
    'Content-Type': types[extname(file)] || 'application/octet-stream',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

async function sendAngularIndex(res) {
  const html = await readFile(join(angularRoot, 'index.html'), 'utf8');
  res.writeHead(200, {
    'Content-Type': 'text/html; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(html);
}

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, `http://127.0.0.1:${port}`);
    const pathname = decodeURIComponent(url.pathname);

    // "/" is the chat page, the Angular bundle's index file, as IndexController serves it.
    if (pathname === '/') {
      await sendAngularIndex(res);
      return;
    }

    // Keep requests inside the static directory.
    const file = normalize(join(staticRoot, pathname));
    if (!file.startsWith(staticRoot)) {
      res.writeHead(403).end('forbidden');
      return;
    }
    if (pathname.startsWith('/angular/') && !extname(pathname)) {
      // Angular's client-side router: unknown paths without an extension get index.html.
      // The bundle is built with base href="/angular/", so no rewriting is needed.
      await sendAngularIndex(res);
      return;
    }
    if (!existsSync(file)) {
      res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }).end('not found');
      return;
    }
    await send(res, file);
  } catch {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('not found');
  }
});

server.listen(port, '127.0.0.1', () => {
  console.log(`static server listening on http://127.0.0.1:${port}`);
});
