import type { APIRequestContext, Locator, Page } from '@playwright/test';
import { expect, test } from '@playwright/test';

/**
 * End-to-end coverage of the charts on the home page.
 *
 * All expected values are determined through the FHIR API of the backend,
 * independently of `$evaluate-measure`, instead of being fixed in the tests,
 * because the age of the patients in the test data changes over time. That's
 * possible only in the deployment without login, where the tests can use the
 * API without an access token.
 */

const ageClassLabels = [
  '0–9',
  '10–19',
  '20–29',
  '30–39',
  '40–49',
  '50–59',
  '60–69',
  '70–79',
  '80–89',
  '90+'
];

interface Patient {
  gender?: string;
  birthDate?: string;
}

interface Bundle {
  total?: number;
  link?: { relation: string; url: string }[];
  entry?: { resource: Patient }[];
}

interface ResourceTypeTotal {
  name: string;
  total: number;
}

async function fetchFhir<T>(request: APIRequestContext, url: string): Promise<T> {
  const response = await request.get(url, { headers: { Accept: 'application/fhir+json' } });
  expect(response.status()).toBe(200);
  return (await response.json()) as T;
}

async function fetchTotals(request: APIRequestContext): Promise<ResourceTypeTotal[]> {
  const { parameter } = await fetchFhir<{
    parameter: { name: string; valueUnsignedInt: number }[];
  }>(request, '/fhir/$totals');
  return parameter.map(({ name, valueUnsignedInt }) => ({ name, total: valueUnsignedInt }));
}

async function fetchTotal(request: APIRequestContext, type: string): Promise<number> {
  const { total } = await fetchFhir<Bundle>(request, `/fhir/${type}?_summary=count`);
  return total!;
}

/** Fetches all patients by following the next links. */
async function fetchPatients(request: APIRequestContext): Promise<Patient[]> {
  const patients: Patient[] = [];
  let url: string | undefined = '/fhir/Patient?_elements=gender,birthDate';
  while (url) {
    const bundle: Bundle = await fetchFhir<Bundle>(request, url);
    patients.push(...(bundle.entry ?? []).map((entry) => entry.resource));
    url = bundle.link?.find((link) => link.relation === 'next')?.url;
  }
  return patients;
}

/** Returns the age in full years at the current date in UTC. */
function age(birthDate: string): number {
  const today = new Date().toISOString().slice(0, 10);
  const years = Number(today.slice(0, 4)) - Number(birthDate.slice(0, 4));
  return today.slice(5) < birthDate.slice(5) ? years - 1 : years;
}

function countPatients(patients: Patient[], gender: string, ageClassIndex: number): number {
  return patients.filter(
    (patient) =>
      patient.gender === gender &&
      patient.birthDate !== undefined &&
      Math.min(Math.floor(age(patient.birthDate) / 10), 9) === ageClassIndex
  ).length;
}

/**
 * Returns the index of the age class with the largest difference between male
 * and female patients, so that mixing up the genders can't go unnoticed.
 */
function mostUnbalancedAgeClassIndex(patients: Patient[]): number {
  const differences = ageClassLabels.map((_, index) =>
    Math.abs(countPatients(patients, 'male', index) - countPatients(patients, 'female', index))
  );
  return differences.indexOf(Math.max(...differences));
}

function formatNumber(value: number): string {
  return new Intl.NumberFormat('en').format(value);
}

function formatShare(value: number, total: number): string {
  return new Intl.NumberFormat('en', { style: 'percent', maximumFractionDigits: 1 }).format(
    value / total
  );
}

function stat(page: Page, title: string): Locator {
  return page
    .getByRole('term')
    .filter({ hasText: new RegExp(`^${title}$`) })
    .locator('xpath=following-sibling::dd');
}

/** The table carrying the values of the pyramid for assistive technologies. */
function demographicsTable(page: Page): Locator {
  return page.getByRole('table', { name: 'Patients by age class and gender' });
}

/** The half of a row of the pyramid, which holds the bar and shows the tooltip. */
function pyramidHalf(page: Page, ageClassLabel: string, gender: 'male' | 'female'): Locator {
  return page
    .locator('div')
    .getByText(ageClassLabel, { exact: true })
    .and(page.locator('div'))
    .locator(`xpath=${gender === 'male' ? 'preceding' : 'following'}-sibling::div[1]`);
}

test.beforeEach(async ({ page }) => {
  await page.goto('/fhir');
  await expect(page).toHaveTitle('Home - Blaze');
});

test('the stats show the number of resources, resource types and patients', async ({
  page,
  request
}) => {
  const totals = await fetchTotals(request);

  await expect(stat(page, 'Resources')).toHaveText(
    formatNumber(totals.reduce((sum, { total }) => sum + total, 0))
  );
  await expect(stat(page, 'Resource Types')).toHaveText(formatNumber(totals.length));
  await expect(stat(page, 'Patients')).toHaveText(
    formatNumber(await fetchTotal(request, 'Patient'))
  );
});

test('the resource types are ranked by their total count', async ({ page, request }) => {
  const totals = await fetchTotals(request);
  const sum = totals.reduce((sum, { total }) => sum + total, 0);
  const ranked = totals.toSorted((a, b) => b.total - a.total || a.name.localeCompare(b.name));
  const rows = page
    .getByRole('table')
    .filter({ has: page.getByRole('columnheader', { name: 'Total Count' }) })
    .locator('tbody')
    .getByRole('row');

  await expect(rows).toHaveText(
    ranked.map(
      ({ name, total }) =>
        new RegExp(`^\\s*${name}\\s*${formatNumber(total)}\\s*${formatShare(total, sum)}\\s*$`)
    )
  );
});

test('the pyramid shows the number of patients per age class and gender', async ({
  page,
  request
}) => {
  const patients = await fetchPatients(request);
  expect(patients.length).toBeGreaterThan(0);

  await expect(page.getByRole('heading', { name: 'Patients by Age and Gender' })).toBeVisible();

  const rows = demographicsTable(page).locator('tbody').getByRole('row');
  await expect(rows).toHaveCount(ageClassLabels.length);
  for (const [index, label] of ageClassLabels.entries()) {
    const row = rows.nth(index);
    await expect(row.getByRole('rowheader')).toHaveText(label);
    await expect(row.getByRole('cell')).toHaveText([
      String(countPatients(patients, 'male', index)),
      String(countPatients(patients, 'female', index))
    ]);
  }

  await expect(
    page.getByText(`Calculated over ${formatNumber(patients.length)} patients by`)
  ).toBeVisible();
});

for (const gender of ['male', 'female'] as const) {
  test(`hovering a ${gender} bar shows its count and share`, async ({ page, request }) => {
    const patients = await fetchPatients(request);
    const index = mostUnbalancedAgeClassIndex(patients);
    const count = countPatients(patients, gender, index);
    const half = pyramidHalf(page, ageClassLabels[index], gender);
    const title = `${gender === 'male' ? 'Male' : 'Female'}, ${ageClassLabels[index]} years`;

    await expect(half).toBeVisible();
    await expect(page.getByText(title)).toHaveCount(0);

    // hovering has no effect until the page is hydrated
    await expect(async () => {
      await page.mouse.move(0, 0);
      await half.hover();
      await expect(half.getByText(title)).toBeVisible({ timeout: 500 });
    }).toPass();
    await expect(half).toContainText(
      `${formatNumber(count)} (${formatShare(count, patients.length)})`
    );

    await page.mouse.move(0, 0);
    await expect(page.getByText(title)).toHaveCount(0);
  });
}

// The demographics are cached for an hour, so a reload doesn't calculate them
// again.
test('a reload shows the same demographics together with their age', async ({ page }) => {
  const lastUpdated = page.getByText(/Last updated (now|.+ ago)\./);
  const time = lastUpdated.locator('time');

  await expect(lastUpdated).toBeVisible();
  const calculatedAt = await time.getAttribute('datetime');

  await page.reload();

  await expect(lastUpdated).toBeVisible();
  await expect(time).toHaveAttribute('datetime', calculatedAt!);
});

test('the CQL can be shown', async ({ page }) => {
  const cql = page.getByText('AgeInYears()');

  await expect(cql).toBeHidden();
  await page.getByText('Show CQL').click();
  await expect(cql).toBeVisible();
});

test('calculating the pyramid persists nothing', async ({ page, request }) => {
  await expect(page.getByText('Calculated over')).toBeVisible();

  for (const type of ['Measure', 'Library', 'MeasureReport']) {
    expect(await fetchTotal(request, type), type).toBe(0);
  }
});

test('a resource type links to its resources', async ({ page }) => {
  await page.getByRole('link', { name: 'Observation', exact: true }).click();

  await expect(page).toHaveTitle('Observation - Blaze');
  await expect(page).toHaveURL(/\/fhir\/Observation\?_summary=true$/);
});
