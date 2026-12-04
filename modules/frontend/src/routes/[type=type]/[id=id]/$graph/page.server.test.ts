import { describe, it, expect, vi } from 'vitest';
import { load } from './+page.server.js';

async function resourceUrl(type: string): Promise<string> {
  const fetch = vi.fn<typeof globalThis.fetch>(async (input) =>
    String(input).includes('/GraphDefinition')
      ? Response.json({ resourceType: 'Bundle', type: 'searchset' })
      : Response.json({ resourceType: type, id: '0' })
  );
  const url = new URL(`https://blaze.localhost/fhir/${type}/0/$graph`);

  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  await load({ fetch, params: { type, id: '0' }, url } as any);

  return String(fetch.mock.calls[0][0]);
}

describe('$graph page load test', () => {
  // The content of a Binary can be many megabytes and isn't shown anyway.
  it('loads the summary of a Binary', async () => {
    expect(await resourceUrl('Binary')).toBe('/fhir/Binary/0?_summary=true');
  });

  it('loads other resources completely', async () => {
    expect(await resourceUrl('Patient')).toBe('/fhir/Patient/0');
  });
});
