import { defineConfig } from '@playwright/test';
import { join, resolve } from 'node:path';
import { availableParallelism, homedir } from 'node:os';
import { mkdirSync } from 'node:fs';

// macOS 27 refuses Firefox its Application Support folder unless the app that started the run
// has been granted access, and Firefox then exits with "Could not find profile folder". On macOS
// it gets a home folder of its own; the profile Playwright gives it is unchanged. Firefox marks
// the Downloads and Library folders it creates there undeletable, so the home is a fixed folder
// beside Playwright's browser cache, never one a build's temporary directory would remove.
const firefoxHome = join(homedir(), 'Library', 'Caches', 'playwright-firefox-home');
if (process.platform === 'darwin') mkdirSync(firefoxHome, { recursive: true });
const firefoxLaunch = process.platform === 'darwin'
  ? { env: { ...process.env, CFFIXED_USER_HOME: firefoxHome } }
  : {};

const reports = resolve(process.env.CEE_MCP_BROWSER_REPORT_DIR ?? 'reports');
const localWorkers = availableParallelism() >= 16 ? 12 : Math.min(4, availableParallelism());
export default defineConfig({
  testDir: './tests',
  globalSetup: './server.mjs',
  fullyParallel: true,
  forbidOnly: true,
  retries: 0,
  workers: Number(process.env.CEDAR_TEST_WORKERS ?? (process.env.CI ? 2 : localWorkers)),
  timeout: 30_000,
  expect: { timeout: 15_000 },
  outputDir: resolve(reports, 'artifacts'),
  reporter: [['json', { outputFile: `test-reports/cedar-playwright-${process.pid}.json` }], ['line'], ['json', { outputFile: resolve(reports, 'results.json') }]],
  use: { viewport: { width: 1400, height: 1000 }, trace: 'retain-on-failure', screenshot: 'only-on-failure' },
  projects: ['chromium', 'firefox', 'webkit'].map(browserName => ({
    name: browserName,
    use: { browserName, ...(browserName === 'firefox' ? { launchOptions: firefoxLaunch } : {}) },
  })),
});
