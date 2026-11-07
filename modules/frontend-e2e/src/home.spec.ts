import { expect, test } from '@playwright/test';

/**
 * End-to-end coverage of the patient demographics on the home page with login,
 * where the frontend has to call `$evaluate-measure` with the access token of
 * the user. The values of the charts are tested in `no-auth/home.spec.ts`.
 */

test.beforeEach('Sign In', async ({ page }) => {
  await page.goto('/fhir');

  // Blaze Sign-In Page
  await expect(page).toHaveTitle('Sign-In - Blaze');
  await page.getByRole('button', { name: 'Sign in with Keycloak' }).click();

  // Keycloak Sign-In Page
  await expect(page).toHaveTitle('Sign in to Keycloak');
  await page.getByLabel('Username or email').fill('john');
  await page.getByLabel('Password', { exact: true }).fill('insecure');
  await page.getByRole('button', { name: 'Sign In' }).click();

  await expect(page).toHaveTitle('Home - Blaze');
});

test('the patient demographics are shown', async ({ page }) => {
  await expect(page.getByRole('heading', { name: 'Patients by Age and Gender' })).toBeVisible();
  await expect(page.getByRole('table', { name: 'Patients by age class and gender' })).toBeVisible();
  await expect(page.getByText(/Calculated over \d+ patients by/)).toBeVisible();
});

// The test data contains one patient having neither a gender nor a birth date.
test('the number of patients missing in the pyramid is shown', async ({ page }) => {
  await expect(
    page.getByText('1 patient not shown, with gender missing (1) or with unknown age (1).')
  ).toBeVisible();
});
