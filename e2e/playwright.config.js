import { defineConfig, devices } from '@playwright/test';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { homedir, tmpdir, userInfo } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const port = Number(process.env.E2E_PORT || 4173);

/**
 * Finds the directory Playwright's browsers are installed in.
 *
 * Playwright looks in $PLAYWRIGHT_BROWSERS_PATH, and without it in
 * $HOME/.cache/ms-playwright. Under the runPlaywright tool $HOME points at the
 * app's run directory (an empty tmpfs), while the browsers are installed under
 * the real user's home, so the default lookup fails with "Executable doesn't
 * exist". The candidates below are checked in order and the first one holding
 * the browser revision this Playwright version expects is used; the result is
 * exported through PLAYWRIGHT_BROWSERS_PATH, which the test workers inherit.
 */
function resolveBrowsersPath() {
  const here = fileURLToPath(new URL('.', import.meta.url));
  const browsersJson = join(here, 'node_modules', 'playwright-core', 'browsers.json');
  let revision = null;
  try {
    const browsers = JSON.parse(readFileSync(browsersJson, 'utf8')).browsers;
    const shell = browsers.find((b) => b.name === 'chromium-headless-shell');
    revision = shell ? shell.revision : null;
  } catch {
    // No browsers.json: any chromium_headless_shell-* directory will do.
  }

  const hasBrowser = (dir) => {
    if (!existsSync(dir)) return false;
    try {
      const entries = readdirSync(dir);
      const shellDir = revision
        ? entries.includes(`chromium_headless_shell-${revision}`) && `chromium_headless_shell-${revision}`
        : entries.find((e) => e.startsWith('chromium_headless_shell-'));
      if (!shellDir) return false;
      // The directory alone is not enough: the binary inside it has to be there too.
      return existsSync(join(dir, shellDir, 'chrome-headless-shell-linux64', 'chrome-headless-shell'));
    } catch {
      return false;
    }
  };

  const candidates = [];
  if (process.env.PLAYWRIGHT_BROWSERS_PATH) candidates.push(process.env.PLAYWRIGHT_BROWSERS_PATH);
  if (process.env.XDG_CACHE_HOME) candidates.push(join(process.env.XDG_CACHE_HOME, 'ms-playwright'));
  candidates.push(join(homedir(), '.cache', 'ms-playwright'));
  try {
    // os.userInfo() reads /etc/passwd, so this is the real home even when $HOME
    // was replaced by a sandbox tmpfs.
    candidates.push(join(userInfo().homedir, '.cache', 'ms-playwright'));
  } catch {
    // No passwd entry for this uid.
  }
  candidates.push(join(tmpdir(), 'pw-browsers'));
  candidates.push('/ms-playwright');

  for (const dir of candidates) {
    if (hasBrowser(dir)) return dir;
  }
  return null;
}

const browsersPath = resolveBrowsersPath();
if (browsersPath) {
  process.env.PLAYWRIGHT_BROWSERS_PATH = browsersPath;
}

export default defineConfig({
  testDir: './tests',
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  reporter: [['list'], ['html', { open: 'never' }]],
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  projects: [
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'] },
    },
  ],
  webServer: {
    command: 'node static-server.mjs',
    url: `http://127.0.0.1:${port}/`,
    reuseExistingServer: !process.env.CI,
    timeout: 30_000,
  },
});
