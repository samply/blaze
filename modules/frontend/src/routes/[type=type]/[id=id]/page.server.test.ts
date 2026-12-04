import { describe, it, expect, vi } from 'vitest';
import { load } from './+page.server.js';

/**
 * A fetch that answers the resource request with an empty resource of `type`
 * and the CapabilityStatement request with 404.
 */
function fakeFetch(type: string) {
  return vi.fn<typeof globalThis.fetch>(async (input) =>
    String(input).endsWith('/metadata')
      ? new Response(null, { status: 404 })
      : Response.json({ resourceType: type, id: '0' })
  );
}

async function resourceUrl(type: string): Promise<string | undefined> {
  const fetch = fakeFetch(type);

  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  await load({ fetch, params: { type, id: '0' } } as any);

  return fetch.mock.calls.map(([input]) => String(input)).find((u) => !u.endsWith('/metadata'));
}

describe('resource page load test', () => {
  // The content of a Binary can be many megabytes and isn't shown anyway.
  it('loads the summary of a Binary', async () => {
    expect(await resourceUrl('Binary')).toBe('/fhir/Binary/0?_summary=true');
  });

  it('loads other resources completely', async () => {
    expect(await resourceUrl('Patient')).toBe('/fhir/Patient/0');
  });
});
