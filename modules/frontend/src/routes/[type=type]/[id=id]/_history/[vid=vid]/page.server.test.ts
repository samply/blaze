import { describe, it, expect, vi } from 'vitest';
import { load } from './+page.server.js';

async function versionUrl(type: string): Promise<string> {
  const fetch = vi.fn<typeof globalThis.fetch>(async () =>
    Response.json({ resourceType: type, id: '0' })
  );

  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  await load({ fetch, params: { type, id: '0', vid: '2' } } as any);

  return String(fetch.mock.calls[0][0]);
}

describe('version page load test', () => {
  // The content of a Binary can be many megabytes and isn't shown anyway.
  it('loads the summary of a Binary version', async () => {
    expect(await versionUrl('Binary')).toBe('/fhir/Binary/0/_history/2?_summary=true');
  });

  it('loads versions of other resources completely', async () => {
    expect(await versionUrl('Patient')).toBe('/fhir/Patient/0/_history/2');
  });
});
