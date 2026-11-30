import type { Locator, Page } from '@playwright/test';
import { expect, test } from '@playwright/test';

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

async function expectActiveNavLink(page: Page, name: string): Promise<void> {
  const overviewLink = page.getByRole('link', { name: name });
  await expect(overviewLink).toBeVisible();
  await expect(overviewLink).toContainClass('border-indigo-500');
  await expect(overviewLink).toHaveAttribute('aria-current', 'page');
}

async function expectInActiveNavLink(page: Page, name: string): Promise<void> {
  const overviewLink = page.getByRole('link', { name: name });
  await expect(overviewLink).toBeVisible();
  await expect(overviewLink).toContainClass('border-transparent');
  await expect(overviewLink).not.toHaveAttribute('aria-current', 'page');
}

async function expectBadge(badge: Locator): Promise<void> {
  await expect(badge).toBeVisible();
  await expect(badge, 'toHaveBgColor').toHaveClass(/bg-.+/);
  await expect(badge, 'toHaveRoundedBorders').toHaveCSS('border-radius', /\d+px/);
  await expect(badge, 'toHaveTooltip').toHaveAttribute('title');
}

test('Home Page', async ({ page }) => {
  await expect(page).toHaveTitle('Home - Blaze');
  await expect(page.getByRole('heading', { name: 'Resource Types' })).toBeVisible();

  await expect(page.getByRole('link', { name: 'AllergyIntolerance' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'CarePlan' })).toBeVisible();
});

test('History Page', async ({ page }) => {
  await page.getByRole('link', { name: 'History', exact: true }).click();

  await expect(page).toHaveTitle('History - Blaze');
  await expectBadge(
    page
      .getByRole('note')
      .filter({ hasText: /Total: \d+/ })
      .first()
  );
  await expectBadge(page.getByRole('note').filter({ hasText: 'subsetted' }).first());
});

test('Metadata Page', async ({ page }) => {
  await page.getByRole('link', { name: 'Metadata', exact: true }).click();

  await expect(page).toHaveTitle('Metadata - Blaze');
  await expectActiveNavLink(page, 'Interactions');
  await expectInActiveNavLink(page, 'Json');

  await expect(page.getByRole('heading', { name: 'Blaze' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Account' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'ActivityDefinition' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Encounter' })).toBeVisible();

  await page.getByRole('link', { name: 'Encounter' }).click();

  await expect(page).toHaveTitle('Encounter - Metadata - Blaze');
  await expect(page.getByRole('heading', { name: 'Encounter' })).toBeVisible();
  await expect(page.getByRole('link', { name: 'Resources' })).toBeVisible();
  await expect(page.getByText('Supported Profiles', { exact: true })).toBeVisible();
  await expect(page.getByRole('link', { name: 'KontaktGesundheitseinrichtung' })).toBeVisible();
  await expect(page.getByText('Search Parameters')).toBeVisible();
  await expect(page.getByText('(date) – date')).toBeVisible();

  await page.getByRole('link', { name: 'Resources' }).click();

  await expect(page).toHaveTitle('Encounter - Blaze');
  await expectBadge(page.getByRole('note').filter({ hasText: /Total: \d+/ }));
});

test.describe('Admin', () => {
  const goToAdmin = async (page: Page) => {
    await page.getByRole('link', { name: 'Admin', exact: true }).click();
  };

  test('Overview', async ({ page }) => {
    await goToAdmin(page);

    await expect(page).toHaveTitle('Overview - Admin - Blaze');
    await expectActiveNavLink(page, 'Overview');
    await expectInActiveNavLink(page, 'Databases');

    await expect(page.getByRole('heading', { name: 'Settings' })).toBeVisible();
    await expect(page.getByRole('heading', { name: 'Features' })).toBeVisible();

    await expect(page.getByText('JAVA_TOOL_OPTIONS')).toBeVisible();
  });

  test.describe('Databases', () => {
    const goToDatabases = async (page: Page) => {
      await goToAdmin(page);
      await page.getByRole('link', { name: 'Databases', exact: true }).click();
    };

    test('Overview', async ({ page }) => {
      await goToDatabases(page);

      await expect(page).toHaveTitle('Databases - Admin - Blaze');
      await expectInActiveNavLink(page, 'Overview');
      await expectActiveNavLink(page, 'Databases');

      await expect(page.getByRole('link', { name: 'Index' })).toBeVisible();
      await expect(page.getByRole('link', { name: 'Transaction' })).toBeVisible();
      await expect(page.getByRole('link', { name: 'Resource' })).toBeVisible();
    });

    test.describe('Index', () => {
      const goToIndexDatabase = async (page: Page) => {
        await goToDatabases(page);
        await page.getByRole('link', { name: 'Index', exact: true }).click();
      };

      test('Overview', async ({ page }) => {
        await goToIndexDatabase(page);

        await expect(page).toHaveTitle('Index Database - Admin - Blaze');
        await expectInActiveNavLink(page, 'Overview');
        await expectActiveNavLink(page, 'Databases');

        await expect(page.getByRole('heading', { name: 'Index' })).toBeVisible();
        await expect(page.locator('dl').getByText('File System Usage')).toBeVisible();
        await expect(page.locator('dl').getByText('Usable Space')).toBeVisible();
        await expect(page.locator('dl').getByText('Block Cache Usage')).toBeVisible();
        await expect(page.locator('dl').getByText('Compactions')).toBeVisible();

        await expect(page.getByRole('heading', { name: 'Column Families' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: 'Name' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: '# Keys' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: 'File Size' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: 'Memtable Size' })).toBeVisible();

        for (const name of ['ResourceAsOfIndex', 'ResourceValueIndex', 'SearchParamValueIndex']) {
          await expect(page.getByRole('link', { name: name, exact: true })).toBeVisible();
        }
      });

      test('ResourceAsOfIndex Column Family', async ({ page }) => {
        await goToIndexDatabase(page);
        await page.getByRole('link', { name: 'ResourceAsOfIndex', exact: true }).click();

        await expect(page).toHaveTitle(
          'ResourceAsOfIndex Column Family - Index Database - Admin - Blaze'
        );
        await expectInActiveNavLink(page, 'Overview');
        await expectActiveNavLink(page, 'Databases');

        await expect(
          page.getByRole('heading', { name: 'Index - ResourceAsOfIndex' })
        ).toBeVisible();
        await expect(page.locator('dl').getByText('File System Usage')).toBeVisible();
        await expect(page.locator('dl').getByText('# Files')).toBeVisible();

        await expect(page.getByRole('heading', { name: 'Levels' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: 'Level' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: '# Files' })).toBeVisible();
        await expect(page.getByRole('columnheader', { name: 'Size' })).toBeVisible();
      });
    });
  });

  test.describe('Jobs', () => {
    const goToJobs = async (page: Page) => {
      await goToAdmin(page);
      await page.getByRole('link', { name: 'Jobs', exact: true }).click();
    };

    test('Overview', async ({ page }) => {
      await goToJobs(page);

      await expect(page).toHaveTitle('Jobs - Admin - Blaze');
      await expect(page.getByText('All Jobs')).toBeVisible();
      await expect(page.getByRole('link', { name: 'New Job' })).toBeVisible();
    });

    test('Create Compact a Database Column Family Job and wait unit completed', async ({
      page
    }) => {
      await goToJobs(page);
      await page.getByRole('link', { name: 'New Job', exact: true }).click();

      await expect(page).toHaveTitle('Create New Job - Admin - Blaze');
      await page.getByRole('link', { name: 'Compact a Database Column Family' }).click();

      const database = 'Index';
      const columnFamily = 'ResourceAsOfIndex';

      await page.getByLabel('Database').selectOption(database);
      await page.getByLabel('Column Family').selectOption(columnFamily);
      await page.getByRole('button', { name: 'Submit New Job' }).click();

      await expect(page).toHaveTitle(/Job #\d+ - Admin - Blaze/);
      await expect(page.getByRole('heading', { name: /Job #\d+/ })).toBeVisible();
      await expect(page.getByText('Status')).toBeVisible();
      await expect(page.getByText('Compact a Database Column Family')).toBeVisible();
      await expect(page.getByText('Database ' + database)).toBeVisible();
      await expect(page.getByText('Column Family ' + columnFamily)).toBeVisible();

      // may appear later
      await expect(page.getByText('Processing Duration')).toBeVisible({ timeout: 50000 });
      await expect(page.getByText('Status completed')).toBeVisible({ timeout: 50000 });
    });

    test('Create (Re)Index a Search Parameter Job and wait unit completed', async ({ page }) => {
      await goToJobs(page);
      await page.getByRole('link', { name: 'New Job', exact: true }).click();

      await expect(page).toHaveTitle('Create New Job - Admin - Blaze');
      await page.getByRole('link', { name: '(Re)Index a Search Parameter' }).click();

      await expect(page).toHaveTitle('Create New (Re)Index a Search Parameter Job - Admin - Blaze');

      const searchParamUrl = 'http://hl7.org/fhir/SearchParameter/Resource-profile';

      await page.getByLabel('Search Param URL').fill(searchParamUrl);
      await page.getByRole('button', { name: 'Submit New Job' }).click();

      await expect(page).toHaveTitle(/Job #\d+ - Admin - Blaze/);
      await expect(page.getByRole('heading', { name: /Job #\d+/ })).toBeVisible();
      await expect(page.getByText('Status')).toBeVisible();
      await expect(page.getByText('Type (Re)Index a Search')).toBeVisible();
      await expect(page.getByText('Search Param URL ' + searchParamUrl)).toBeVisible();

      // may appear later
      await expect(page.getByText('Total Resources')).toBeVisible({ timeout: 30000 });
      await expect(page.getByText('Resources Processed')).toBeVisible({ timeout: 50000 });
      await expect(page.getByText('Processing Duration')).toBeVisible({ timeout: 50000 });
      await expect(page.getByText('Status completed')).toBeVisible({ timeout: 50000 });
    });

    test('Cancel Job Creation', async ({ page }) => {
      await goToJobs(page);
      await page.getByRole('link', { name: 'New Job', exact: true }).click();

      await expect(page).toHaveTitle('Create New Job - Admin - Blaze');
      await page.getByRole('link', { name: '(Re)Index a Search Parameter' }).click();

      await expect(page).toHaveTitle('Create New (Re)Index a Search Parameter Job - Admin - Blaze');
      await page.getByRole('link', { name: 'Cancel' }).click();

      await expect(page).toHaveTitle('Jobs - Admin - Blaze');
    });
  });
});

test('Patients Page', async ({ page }) => {
  await page.getByRole('link', { name: 'Patient' }).click();

  await expect(page).toHaveTitle('Patient - Blaze');
  await expect(page.getByTitle('Patient History')).toBeVisible();
  await expect(page.getByTitle('Patient Metadata')).toBeVisible();
  await expectBadge(page.getByRole('note').filter({ hasText: 'subsetted' }).first());
  await expectBadge(page.getByRole('note').filter({ hasText: /Total: \d+/ }));
  await expectBadge(page.getByRole('note').filter({ hasText: 'Time:' }));

  await page.getByTitle('Patient Metadata').click();
  await expect(page).toHaveTitle('Patient - Metadata - Blaze');
  await expect(page.getByRole('heading', { name: 'Patient' })).toBeVisible();

  await page.goBack();
  await expect(page).toHaveTitle('Patient - Blaze');

  // Go to next page
  await page.getByRole('link', { name: 'Next' }).first().click();
  await expect(page.getByText('Non-First Page')).toBeVisible();
});

/**
 * Paging through search results.
 *
 * Blaze sends a `first` link only on search result pages having a predecessor,
 * a `previous` link on every page but the first (as long as the predecessor is
 * one of the last ten pages) and a `next` link while a further page exists. The result header has to offer all of them, so that
 * paging works in both directions instead of being a one-way street. A control
 * without a link is shown as disabled rather than dropped, so the group keeps
 * its size while paging. The first control is disabled on the first page,
 * because the server sends no first link there.
 *
 * The pages are identified by the link target of their first result rather
 * than by the browser URL: paging URLs carry an opaque page id, and the
 * `first` link is a page URL as well — so the URL says nothing about which
 * page is shown, while the first result does.
 */
test.describe('Search Result Paging', () => {
  type PagingLink = 'First' | 'Previous' | 'Next';

  /** The paging control with the given name while it is enabled, hence a link. */
  function pagingLink(page: Page, name: PagingLink): Locator {
    return page.getByRole('link', { name: name, exact: true });
  }

  /** The paging control with the given name while it is disabled, hence a button. */
  function disabledPagingControl(page: Page, name: PagingLink): Locator {
    return page.getByRole('button', { name: name, exact: true });
  }

  /** The title link of the first result, which identifies the current page. */
  function firstResultLink(page: Page): Locator {
    return page.locator('main h3 a').first();
  }

  async function firstResultHref(page: Page): Promise<string> {
    const href = await firstResultLink(page).getAttribute('href');
    expect(href).not.toBeNull();
    return href as string;
  }

  /**
   * Follows the given paging link and waits until a different page is shown.
   *
   * Waits for hydration first: a click landing before hydration races the
   * client-side load of the page it happens on, which aborts the navigation
   * the click triggers.
   */
  async function followPagingLink(page: Page, name: PagingLink): Promise<void> {
    const href = await firstResultHref(page);
    await page.waitForLoadState('networkidle');
    await pagingLink(page, name).click();
    await expect(firstResultLink(page)).not.toHaveAttribute('href', href);
  }

  /** Opens the Patient search result, which has more than two pages. */
  async function goToPatients(page: Page): Promise<void> {
    await page.goto('/fhir/Patient');
    await expect(page).toHaveTitle('Patient - Blaze');
    await expect(pagingLink(page, 'Next')).toBeVisible();
  }

  test('the first page disables the first and the previous control', async ({ page }) => {
    await goToPatients(page);

    await expect(disabledPagingControl(page, 'First')).toBeDisabled();
    await expect(disabledPagingControl(page, 'Previous')).toBeDisabled();
  });

  test('a later page offers first, previous and next', async ({ page }) => {
    await goToPatients(page);
    await followPagingLink(page, 'Next');

    await expect(pagingLink(page, 'First')).toBeVisible();
    await expect(pagingLink(page, 'Previous')).toBeVisible();
    await expect(pagingLink(page, 'Next')).toBeVisible();
  });

  test('the previous link goes back one page', async ({ page }) => {
    await goToPatients(page);
    const firstPage = await firstResultHref(page);

    await followPagingLink(page, 'Next');
    const secondPage = await firstResultHref(page);
    await followPagingLink(page, 'Next');

    await followPagingLink(page, 'Previous');
    await expect(firstResultLink(page)).toHaveAttribute('href', secondPage);

    await followPagingLink(page, 'Previous');
    await expect(firstResultLink(page)).toHaveAttribute('href', firstPage);
    await expect(disabledPagingControl(page, 'Previous')).toBeDisabled();
  });

  test('the first link goes back to the first page', async ({ page }) => {
    await goToPatients(page);
    const firstPage = await firstResultHref(page);

    await followPagingLink(page, 'Next');
    await followPagingLink(page, 'Next');

    await followPagingLink(page, 'First');
    await expect(firstResultLink(page)).toHaveAttribute('href', firstPage);
    await expect(disabledPagingControl(page, 'Previous')).toBeDisabled();
  });
});

test('Patient Page', async ({ page }) => {
  await page.getByRole('link', { name: 'Patient' }).click();

  await expect(page).toHaveTitle('Patient - Blaze');
  await expectBadge(page.getByRole('note').filter({ hasText: /Total: \d+/ }));
  await page.getByLabel('Search Param', { exact: true }).selectOption('identifier');
  await page.getByLabel('Search Value').fill('fcd31792-91d8-982e-8e28-ef1eb284e260');
  await page.getByRole('button', { name: 'Search', exact: true }).click();

  await expectBadge(page.getByRole('note').filter({ hasText: /Total: 1$/ }));
  await page.getByRole('link', { name: 'Patient/', exact: false }).first().click();

  await expect(page).toHaveTitle(/Patient\/\w+ - Blaze/);
  await expect(page.getByTitle('Go to resource history')).toBeVisible();

  await expectBadge(page.getByRole('note').filter({ hasText: 'official' }));
  await expectBadge(page.getByRole('note').filter({ hasText: 'phone' }));
  await expectBadge(page.getByRole('note').filter({ hasText: 'home' }));
});

// The Patient is uploaded from `test-data/Patient-data-absent-reason.json` by `upload.sh`.
test('Patient Page shows the data absent reason of a primitive value', async ({ page }) => {
  await page.goto('/fhir/Patient/data-absent-reason');

  await expect(page).toHaveTitle('Patient/data-absent-reason - Blaze');

  const birthDate = page.getByRole('listitem').filter({ hasText: 'BirthDate' });
  await expectBadge(birthDate.getByRole('note').filter({ hasText: 'absent: unknown' }));
  await expect(birthDate.getByRole('note')).toHaveAttribute('title', 'Data absent reason');
  await expect(birthDate).not.toContainText('(has extensions)');
});

// The Patient is uploaded from `test-data/Patient-birth-time.json` by `upload.sh`.
test('Patient Page shows the extensions of primitive values', async ({ page }) => {
  await page.goto('/fhir/Patient/birth-time');

  await expect(page).toHaveTitle('Patient/birth-time - Blaze');
  await expectActiveNavLink(page, 'Normal');

  const birthDate = page.getByRole('listitem').filter({ hasText: 'BirthDate' });
  await expect(birthDate.locator('time[datetime="2020-01-02"]')).toBeVisible();
  await expect(birthDate).toContainText('(has extensions)');

  await page.getByRole('link', { name: 'Json' }).click();

  await expectActiveNavLink(page, 'Json');
  const json = page.locator('pre');
  await expect(json).toContainText('"_birthDate"');
  await expect(json).toContainText('"http://hl7.org/fhir/StructureDefinition/patient-birthTime"');
  await expect(json).toContainText('"2020-01-02T10:28:45+01:00"');

  // extensions of primitive values in arrays, here the second given name
  await expect(json).toContainText('"_given"');
  await expect(json).toContainText(
    '"http://hl7.org/fhir/StructureDefinition/iso21090-EN-qualifier"'
  );
  await expect(json).toContainText('"CL"');
});

/**
 * Selecting `_include` or `_revinclude` as the search param swaps the plain
 * value input for a dropdown populated from the server's CapabilityStatement
 * (`searchInclude` / `searchRevInclude` for the resource type). Each dropdown
 * must be wired to its own endpoint and its own response field — mixing them
 * up leaves the dropdown silently empty instead of failing loudly, which is
 * exactly what happened to `_include` before this test existed.
 *
 * Asserting via `selectOption` rather than counting matching `<option>`s
 * proves, that a value can be picked at all — and avoids ambiguity from includes
 * that share a prefix (e.g. `Patient:general-practitioner` and
 * `Patient:general-practitioner:Practitioner`).
 */
test('Patient Page _include value dropdown offers the searchInclude values', async ({ page }) => {
  await page.getByRole('link', { name: 'Patient' }).click();
  await expect(page).toHaveTitle('Patient - Blaze');

  await page.getByLabel('Search Param', { exact: true }).selectOption('_include');

  const searchValue = page.getByLabel('Search Value');
  await searchValue.selectOption('Patient:general-practitioner');
  await expect(searchValue).toHaveValue('Patient:general-practitioner');
});

test('Patient Page _revinclude value dropdown offers the searchRevInclude values', async ({
  page
}) => {
  await page.getByRole('link', { name: 'Patient' }).click();
  await expect(page).toHaveTitle('Patient - Blaze');

  await page.getByLabel('Search Param', { exact: true }).selectOption('_revinclude');

  const searchValue = page.getByLabel('Search Value');
  await searchValue.selectOption('Encounter:patient');
  await expect(searchValue).toHaveValue('Encounter:patient');
});

test('Patients History Page', async ({ page }) => {
  await page.getByRole('link', { name: 'Patient' }).click();
  await expect(page).toHaveTitle('Patient - Blaze');
  await page.getByTitle('Patient History').click();

  await expect(page).toHaveTitle('History - Patient - Blaze');
  await expectBadge(page.getByRole('note').filter({ hasText: /Total: \d+/ }));
  await expectBadge(page.getByRole('note').filter({ hasText: 'subsetted' }).first());
});

test('Signing in after sign out goes to the Keycloak Sign-In Page', async ({ page }) => {
  await page.getByRole('button', { name: 'Open user menu' }).click();
  await page.getByRole('menuitem', { name: 'Sign out' }).click();

  // Blaze Sign-In Page
  await expect(page).toHaveTitle('Sign-In - Blaze');
  await page.getByRole('button', { name: 'Sign in with Keycloak' }).click();

  // Keycloak Sign-In Page
  await expect(page).toHaveTitle('Sign in to Keycloak');
});

test('Query Plan', async ({ page }) => {
  await page.getByRole('link', { name: 'Encounter' }).click();

  await expect(page).toHaveTitle('Encounter - Blaze');
  await expectBadge(page.getByRole('note').filter({ hasText: /Total: \d+/ }));

  // Conduct search with query: class=http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP
  await page.getByLabel('Search Param', { exact: true }).selectOption('class');
  await page
    .getByLabel('Search Value')
    .fill('http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP');
  await page.getByRole('button', { name: 'Search Options' }).click();
  await page.getByLabel('Show Plan', { exact: true }).click();
  await page.getByRole('button', { name: 'Search', exact: true }).click();

  // assert type query with scan by status and no seeks
  await expect(page.getByText('Query Plan')).toBeVisible({ timeout: 30000 });
  {
    const typeItem = page.locator('li', { hasText: 'Query Type' });
    await expect(typeItem).toBeVisible();
    await expect(typeItem).toContainText('type');

    const scansItem = page.locator('li', { hasText: 'Scans (ordered)' });
    await expect(scansItem).toBeVisible();
    await expect(scansItem).toContainText('class');

    const seeksItem = page.locator('li', { hasText: 'Seeks' });
    await expect(seeksItem).toBeVisible();
    await expect(seeksItem).toContainText('-');
  }

  // Conduct search with query: class=http://terminology.hl7.org/CodeSystem/v3-ActCode|IMP, date=2021 and patient=Foo
  await page.getByRole('button', { name: 'add new search param' }).click();
  await page.getByLabel('Search Param', { exact: true }).nth(1).selectOption('date');
  await page.getByLabel('Search Value').nth(1).fill('2021');

  await page.getByRole('button', { name: 'add new search param' }).nth(1).click();
  await page.getByLabel('Search Param', { exact: true }).nth(2).selectOption('patient');
  await page.getByLabel('Search Value').nth(2).fill('Foo');

  await page.getByRole('button', { name: 'Search', exact: true }).click();

  // assert compartment query plan with no scans and two seeks
  await expect(page.getByText('Query Plan')).toBeVisible({ timeout: 30000 });
  {
    const typeItem = page.locator('li', { hasText: 'Query Type' });
    await expect(typeItem).toBeVisible();
    await expect(typeItem).toContainText('compartment');

    const scansItem = page.locator('li', { hasText: 'Scans' });
    await expect(scansItem).toBeVisible();
    await expect(scansItem).toContainText('class');

    const seeksItem = page.locator('li', { hasText: 'Seeks' });
    await expect(seeksItem).toBeVisible();
    await expect(seeksItem).toContainText('date');
  }
});
