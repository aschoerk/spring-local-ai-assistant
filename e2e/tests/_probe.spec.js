import { test } from '@playwright/test';
import { createState, installCdnRoutes, mockApi, waitForApp } from './helpers.js';

test.use({ viewport: { width: 1400, height: 1000 } });

test('probe: real page resize areas', async ({ page }) => {
  await installCdnRoutes(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  const frame = page.locator('div.resize.overflow-hidden').first();
  const ta = page.getByPlaceholder(/Ask something/);
  const aside = page.locator('aside');

  console.log('FRAME ' + JSON.stringify(await frame.boundingBox()));
  console.log('TA ' + JSON.stringify(await ta.boundingBox()));
  console.log('ASIDE ' + JSON.stringify(await aside.boundingBox()));

  // Drag the textarea's bottom-right corner.
  const t = await ta.boundingBox();
  await page.mouse.move(t.x + t.width - 4, t.y + t.height - 4);
  await page.mouse.down();
  await page.mouse.move(t.x + t.width - 200, t.y + t.height + 60, { steps: 6 });
  await page.mouse.up();
  await page.waitForTimeout(150);
  console.log('TA AFTER ' + JSON.stringify(await ta.boundingBox()));
  console.log('TA STYLE ' + await ta.evaluate((el) => el.style.cssText));

  // Drag the frame's bottom-right corner.
  const f = await frame.boundingBox();
  await page.mouse.move(f.x + f.width - 4, f.y + f.height - 4);
  await page.mouse.down();
  await page.mouse.move(f.x + f.width - 150, f.y + f.height + 80, { steps: 6 });
  await page.mouse.up();
  await page.waitForTimeout(150);
  console.log('FRAME AFTER ' + JSON.stringify(await frame.boundingBox()));
  console.log('FRAME STYLE ' + await frame.evaluate((el) => el.style.cssText));
});
