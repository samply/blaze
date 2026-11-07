import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Parameters } from 'fhir/r4';
import type { PageServerLoadEvent } from './$types';

const env = vi.hoisted(() => ({ ENABLE_PATIENT_DEMOGRAPHICS: true }));
vi.mock('$app/env/private', () => ({
  get ENABLE_PATIENT_DEMOGRAPHICS() {
    return env.ENABLE_PATIENT_DEMOGRAPHICS;
  }
}));

const { load } = await import('./+page.server.js');

const evaluateMeasureUrl = '/fhir/Measure/$evaluate-measure';

/** Loads the page from a backend holding `numPatients` patients. */
async function loadPage(numPatients: number) {
  const totals: Parameters = {
    resourceType: 'Parameters',
    parameter: [{ name: 'Patient', valueUnsignedInt: numPatients }]
  };
  const fetch = vi.fn(async (url: string) =>
    url === '/fhir/$totals'
      ? new Response(JSON.stringify(totals))
      : new Response(null, { status: 202, headers: { 'Content-Location': '/__async-status/id' } })
  );
  const data = await load({ fetch } as unknown as PageServerLoadEvent);
  return { data, urls: fetch.mock.calls.map(([url]) => url) };
}

describe('home page load test', () => {
  beforeEach(() => {
    env.ENABLE_PATIENT_DEMOGRAPHICS = true;
  });

  it('does not calculate the demographics if they are disabled', async () => {
    env.ENABLE_PATIENT_DEMOGRAPHICS = false;

    const { data, urls } = await loadPage(1);

    expect(data).toStrictEqual({
      resourceTypeTotals: [{ name: 'Patient', total: 1 }],
      demographics: undefined
    });
    expect(urls).toStrictEqual(['/fhir/$totals']);
  });

  it('does not calculate the demographics without patients', async () => {
    const { data, urls } = await loadPage(0);

    expect(data).toMatchObject({ demographics: undefined });
    expect(urls).toStrictEqual(['/fhir/$totals']);
  });

  it('starts the calculation of the demographics', async () => {
    const { data, urls } = await loadPage(1);

    expect(data).toMatchObject({ demographics: { calculating: true } });
    expect(urls).toStrictEqual(['/fhir/$totals', evaluateMeasureUrl]);
  });
});
