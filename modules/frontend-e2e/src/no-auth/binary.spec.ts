import { readFile } from 'node:fs/promises';
import type { Locator, Page } from '@playwright/test';
import { expect, test } from '@playwright/test';

// The Binaries `text` (12 bytes) and `large` (65537 bytes, one more than the
// default MAX_BINARY_SIZE of the frontend) and the Library `large-content` with
// an attachment of 65537 bytes are uploaded by `upload-no-auth.sh`.

const largeContent = 'a'.repeat(65537);

function dataRow(page: Page): Locator {
  return page.getByRole('listitem').filter({ hasText: /^\s*Data\s/ });
}

/**
 * Clicks the download link named `size` in the Data row of `page` and expects
 * `content` to be saved as `fileName`, while the page stays open.
 */
async function expectDownload(
  page: Page,
  size: string,
  fileName: string,
  content: string
): Promise<void> {
  const url = page.url();

  const downloadPromise = page.waitForEvent('download');
  await dataRow(page).getByRole('link', { name: size }).click();
  const download = await downloadPromise;

  expect(download.suggestedFilename()).toBe(fileName);
  expect(await readFile(await download.path(), 'utf8')).toBe(content);
  expect(page.url()).toBe(url);
}

/** Returns the version id of the Binary with `id`, read from its JSON view. */
async function versionId(page: Page, id: string): Promise<string> {
  await page.goto(`/fhir/Binary/${id}?__tab=json`);
  const json = await page.getByRole('code').textContent();
  return JSON.parse(json!).meta.versionId;
}

test('the Binary page shows small content', async ({ page }) => {
  await page.goto('/fhir/Binary/text');

  await expect(dataRow(page)).toHaveText(/12 B \(download\)/);
  await expect(dataRow(page).getByRole('note')).toHaveCount(0);
});

test('the Binary page offers small content as download', async ({ page }) => {
  await page.goto('/fhir/Binary/text');

  await expectDownload(page, '12 B', 'text.txt', 'Hello Blaze\n');
});

test('the Binary page shows the size of omitted content', async ({ page }) => {
  await page.goto('/fhir/Binary/large');

  await expect(dataRow(page)).toHaveText(/64 KiB \(download\)/);
  await expect(dataRow(page).getByRole('note')).toHaveCount(0);
});

test("the Binary page doesn't load omitted content, not even in the JSON view", async ({
  page
}) => {
  await page.goto('/fhir/Binary/large?__tab=json');

  await expect(page.getByText('omitted-binary-size')).toBeVisible();
  await expect(page.getByText('YWFh')).toHaveCount(0);
});

test('the Binary page offers omitted content as download', async ({ page }) => {
  await page.goto('/fhir/Binary/large');

  await expectDownload(page, '64 KiB', 'large.txt', largeContent);
});

test('the Binary version page offers omitted content of the version as download', async ({
  page
}) => {
  const vid = await versionId(page, 'large');
  await page.goto(`/fhir/Binary/large/_history/${vid}`);

  await expect(dataRow(page).getByRole('link', { name: '64 KiB' })).toHaveAttribute(
    'href',
    `/fhir/Binary/large/_history/${vid}?_format=application%2Foctet-stream`
  );
  await expectDownload(page, '64 KiB', 'large.txt', largeContent);
});

test('the Binary URL with a non-FHIR format returns the content as attachment', async ({
  request
}) => {
  const response = await request.get('/fhir/Binary/text?_format=text/plain');

  expect(response.status()).toBe(200);
  expect(response.headers()['content-disposition']).toBe('attachment; filename="text.txt"');
  expect(await response.text()).toBe('Hello Blaze\n');
});

// The download link loads the content as document, so an error is shown as
// page instead of failing the download silently.
test('the content of a missing Binary shows the error page of the version', async ({ page }) => {
  const response = await page.goto(
    '/fhir/Binary/missing/_history/1?_format=application/octet-stream'
  );

  expect(response?.status()).toBe(404);
  await expect(
    page.getByText('The Binary with ID missing and version 1 was not found.')
  ).toBeVisible();
});

test('the history of a Binary marks a version with omitted content as subsetted', async ({
  page
}) => {
  await page.goto('/fhir/Binary/large/_history');

  await expect(page.getByRole('note').filter({ hasText: 'subsetted' })).toHaveAttribute(
    'title',
    'Large binary content is omitted.'
  );
});

// There is no endpoint for the content of a single attachment.
test('the Library page shows the size of omitted attachment data without link', async ({
  page
}) => {
  await page.goto('/fhir/Library/large-content');

  const contentRow = page.getByRole('listitem').filter({ hasText: /^\s*Content\s/ });
  await expect(contentRow).toHaveText(/text\/plain\s*64 KiB/);
  await expect(contentRow.getByRole('note')).toHaveText('omitted');
  await expect(contentRow.getByRole('link')).toHaveCount(0);
});
