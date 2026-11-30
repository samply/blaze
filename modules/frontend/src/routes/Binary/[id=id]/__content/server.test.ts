import { describe, it, expect, vi } from 'vitest';
import { GET } from './+server.js';

describe('Binary content endpoint test', () => {
  it('returns the raw content of the current version', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>(
      async () => new Response('pdf', { headers: { 'Content-Type': 'application/pdf' } })
    );

    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const response = await GET({ fetch, params: { id: '0' } } as any);

    expect(fetch.mock.calls[0][0]).toBe('/fhir/Binary/0');
    expect(response.headers.get('Content-Disposition')).toBe('attachment; filename="0.pdf"');
    expect(await response.text()).toBe('pdf');
  });
});
