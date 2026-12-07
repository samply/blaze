import { describe, it, expect, vi } from 'vitest';
import { isRedirect } from '@sveltejs/kit';
import { load } from './+page.server.js';

/**
 * A fetch that answers the CapabilityStatement request with an empty
 * CapabilityStatement and the search with an empty searchset.
 */
function fakeFetch() {
  return vi.fn<typeof globalThis.fetch>(async (input) =>
    String(input).endsWith('/metadata')
      ? Response.json({ resourceType: 'CapabilityStatement' })
      : Response.json({ resourceType: 'Bundle', type: 'searchset' })
  );
}

async function loadSearch(type: string, query: string) {
  const url = new URL(`https://blaze.localhost/fhir/${type}${query}`);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  return (await load({ fetch: fakeFetch(), params: { type }, url } as any)) as any;
}

describe('search page load test', () => {
  // The content of a Binary can be many megabytes, so Binaries are only
  // searched as summary.
  it('redirects the full search of Binaries to their summary', async () => {
    const e = await loadSearch('Binary', '?_count=10').catch((e: unknown) => e);

    expect(isRedirect(e)).toBe(true);
    expect((e as { location: string }).location).toBe('/fhir/Binary?_count=10&_summary=true');
  });

  it('fixes the summary mode of Binaries', async () => {
    const data = await loadSearch('Binary', '?_summary=true');

    expect(data.summaryState).toEqual({ mode: 'summary', fixed: true });
  });

  it('searches other types completely', async () => {
    const data = await loadSearch('Patient', '');

    expect(data.summaryState).toEqual({ mode: 'full' });
  });
});
