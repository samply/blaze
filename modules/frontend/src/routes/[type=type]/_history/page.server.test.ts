import { describe, it, expect, vi } from 'vitest';
import { isRedirect } from '@sveltejs/kit';
import { load } from './+page.server.js';

async function loadHistory(type: string, query: string) {
  const fetch = vi.fn<typeof globalThis.fetch>(async () =>
    Response.json({ resourceType: 'Bundle', type: 'history' })
  );
  const url = new URL(`https://blaze.localhost/fhir/${type}/_history${query}`);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  return (await load({ fetch, params: { type }, url } as any)) as any;
}

describe('type history page load test', () => {
  // The content of a Binary can be many megabytes, so the history of Binaries
  // is only loaded as summary.
  it('redirects the full history of Binaries to its summary', async () => {
    const e = await loadHistory('Binary', '').catch((e: unknown) => e);

    expect(isRedirect(e)).toBe(true);
    expect((e as { location: string }).location).toBe('/fhir/Binary/_history?_summary=true');
  });

  it('fixes the summary mode of Binaries', async () => {
    const data = await loadHistory('Binary', '?_summary=true');

    expect(data.summaryState).toEqual({ mode: 'summary', fixed: true });
  });

  it('loads the history of other types completely', async () => {
    const data = await loadHistory('Patient', '');

    expect(data.summaryState).toEqual({ mode: 'full' });
  });
});
