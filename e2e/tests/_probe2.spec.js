import { test } from '@playwright/test';

test('probe: does css resize set inline style width/height', async ({ page }) => {
  await page.setContent(`
    <div id="box" style="resize: both; overflow: hidden; width: 200px; height: 100px; border: 1px solid; box-sizing: border-box">
      <textarea id="ta" style="resize: both; width: 150px; height: 60px; box-sizing: border-box; border: 1px solid; padding: 6px 8px"></textarea>
    </div>
  `);
  const before = await page.evaluate(() => ({
    boxStyle: document.getElementById('box').getAttribute('style'),
    taStyle: document.getElementById('ta').getAttribute('style'),
  }));
  console.log('BEFORE ' + JSON.stringify(before));

  const box = page.locator('#box');
  const b = await box.boundingBox();
  await page.mouse.move(b.x + b.width - 3, b.y + b.height - 3);
  await page.mouse.down();
  await page.mouse.move(b.x + b.width + 60, b.y + b.height + 40, { steps: 5 });
  await page.mouse.up();
  await page.waitForTimeout(200);

  const ta = page.locator('#ta');
  const t = await ta.boundingBox();
  await page.mouse.move(t.x + t.width - 3, t.y + t.height - 3);
  await page.mouse.down();
  await page.mouse.move(t.x + t.width + 50, t.y + t.height + 30, { steps: 5 });
  await page.mouse.up();
  await page.waitForTimeout(200);

  const after = await page.evaluate(() => {
    const box = document.getElementById('box');
    const ta = document.getElementById('ta');
    return {
      boxInlineW: box.style.width, boxInlineH: box.style.height,
      boxOffset: box.offsetWidth + 'x' + box.offsetHeight,
      taInlineW: ta.style.width, taInlineH: ta.style.height,
      taOffset: ta.offsetWidth + 'x' + ta.offsetHeight,
      taContent: ta.clientHeight + 'x' + ta.clientWidth,
    };
  });
  console.log('AFTER ' + JSON.stringify(after));
});
