import { readFile } from 'node:fs/promises';
import type { Page } from '@playwright/test';
import { expect, test } from '@playwright/test';

// The Binary `text` is uploaded by `upload-no-auth.sh`.

// Its content can be many megabytes, so the page loads only its metadata.
test('the Binary page shows the metadata without the content', async ({ page }) => {
  await page.goto('/fhir/Binary/text?__tab=json');

  await expect(page).toHaveTitle(/Binary\/text/);
  await expect(page.getByText('"text/plain"')).toBeVisible();
  await expect(page.getByText('SUBSETTED')).toBeVisible();
  await expect(page.getByText('SGVsbG8gQmxhemUK')).toHaveCount(0);
});

// Full Binaries would load their content, so the search and the histories of
// Binaries offer only the summary.
for (const path of ['/fhir/Binary', '/fhir/Binary/_history', '/fhir/Binary/text/_history']) {
  test(`${path} shows only the summary`, async ({ page }) => {
    await page.goto(path);

    await expect(page).toHaveURL(`${path}?_summary=true`);
    await expect(page.getByText('Summary mode')).toBeVisible();
    await expect(page.getByRole('link', { name: 'Full' })).toHaveCount(0);
    await expect(page.getByRole('link', { name: 'Show all elements' })).toHaveCount(0);
  });
}

/**
 * Clicks the download link on `page` and expects the content of the Binary
 * `text` to be saved, while the page stays open.
 */
async function expectDownload(page: Page): Promise<void> {
  const url = page.url();
  const link = page.getByRole('link', { name: /Download/ });
  await expect(link).toContainText('text/plain');

  const downloadPromise = page.waitForEvent('download');
  await link.click();
  const download = await downloadPromise;

  expect(download.suggestedFilename()).toBe('text.txt');
  expect(await readFile(await download.path(), 'utf8')).toBe('Hello Blaze\n');
  expect(page.url()).toBe(url);
}

/** Returns the version id of the Binary `text`, read from its JSON view. */
async function versionId(page: Page): Promise<string> {
  await page.goto('/fhir/Binary/text?__tab=json');
  const json = await page.locator('pre code').textContent();
  return JSON.parse(json!).meta.versionId;
}

test('the Binary page offers the content as download', async ({ page }) => {
  await page.goto('/fhir/Binary/text');

  await expectDownload(page);
});

// The download link loads the content as document, so an error is shown as
// page instead of failing the download silently.
test('the content of a missing Binary shows an error page', async ({ page }) => {
  const response = await page.goto('/fhir/Binary/missing/__content');

  expect(response?.status()).toBe(404);
  await expect(page.getByText('The Binary with ID missing was not found.')).toBeVisible();
});

test('the Binary version page offers the content of the version as download', async ({ page }) => {
  const vid = await versionId(page);
  await page.goto(`/fhir/Binary/text/_history/${vid}`);

  await expect(page.getByRole('link', { name: /Download/ })).toHaveAttribute(
    'href',
    `/fhir/Binary/text/_history/${vid}/__content`
  );
  await expectDownload(page);
});
