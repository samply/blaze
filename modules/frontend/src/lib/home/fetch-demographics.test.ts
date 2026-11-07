import { describe, it, expect, vi } from 'vitest';
import type { Bundle, BundleEntry, MeasureReport, Parameters } from 'fhir/r4';
import { demographicsMeasureUrl } from './demographics.js';
import { checkDemographics, startDemographics } from './fetch-demographics.js';

const report: MeasureReport = {
  resourceType: 'MeasureReport',
  status: 'complete',
  type: 'summary',
  measure: demographicsMeasureUrl,
  date: '2026-03-04T05:06:07Z',
  period: { start: '2026', end: '2026' },
  group: [{ population: [{ count: 42 }] }]
};

const calculatedAt = Date.parse('2026-03-04T05:06:07Z');

const forbidden = {
  resourceType: 'OperationOutcome' as const,
  issue: [{ severity: 'error' as const, code: 'forbidden' as const, diagnostics: 'Forbidden.' }]
};

function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/fhir+json' }
  });
}

function accepted(headers: Record<string, string>): Response {
  return new Response(null, { status: 202, headers });
}

function batchResponse(entry: BundleEntry): Response {
  const bundle: Bundle = { resourceType: 'Bundle', type: 'batch-response', entry: [entry] };
  return jsonResponse(200, bundle);
}

describe('startDemographics test', () => {
  it('posts the inline measure to $evaluate-measure asynchronously', async () => {
    const fetch = vi.fn(async () =>
      accepted({
        'Content-Location': 'https://blaze.localhost/fhir/__async-status/DD7MLX6H7OGJN7SD'
      })
    );

    expect(await startDemographics(fetch, 2026)).toStrictEqual({ jobId: 'DD7MLX6H7OGJN7SD' });

    const [url, init] = fetch.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/fhir/Measure/$evaluate-measure');
    expect(init.method).toBe('POST');
    expect(init.headers).toEqual({
      Accept: 'application/fhir+json',
      'Content-Type': 'application/fhir+json',
      Prefer: 'respond-async'
    });
    const body = JSON.parse(init.body as string) as Parameters;
    expect(body.parameter?.map((p) => p.name)).toEqual(['periodStart', 'periodEnd', 'measure']);
  });

  it('supports a synchronous response', async () => {
    const progress = await startDemographics(async () => jsonResponse(200, report), 2026);

    expect(progress).toMatchObject({ result: { value: { total: 42 }, calculatedAt } });
  });

  it('fails without status URL', async () => {
    await expect(startDemographics(async () => accepted({}), 2026)).rejects.toMatchObject({
      status: 502
    });
  });

  it('fails with the diagnostics of the OperationOutcome', async () => {
    await expect(
      startDemographics(async () => jsonResponse(403, forbidden), 2026)
    ).rejects.toMatchObject({ status: 403, body: { message: 'Forbidden.' } });
  });

  it('fails with a generic message without OperationOutcome', async () => {
    await expect(
      startDemographics(async () => new Response('Bad Gateway', { status: 502 }), 2026)
    ).rejects.toMatchObject({
      status: 502,
      body: { message: 'Error while evaluating the patient demographics.' }
    });
  });
});

describe('checkDemographics test', () => {
  it('requests the status of the job', async () => {
    const fetch = vi.fn(async () => accepted({ 'X-Progress': 'in-progress' }));

    expect(await checkDemographics(fetch, 'DD7MLX6H7OGJN7SD')).toStrictEqual({
      jobId: 'DD7MLX6H7OGJN7SD'
    });
    expect(fetch).toHaveBeenCalledWith('/fhir/__async-status/DD7MLX6H7OGJN7SD', {
      headers: { Accept: 'application/fhir+json' }
    });
  });

  it('returns the demographics together with the date of the report', async () => {
    const progress = await checkDemographics(
      async () => batchResponse({ response: { status: '200' }, resource: report }),
      'id'
    );

    expect(progress).toMatchObject({ result: { value: { total: 42 }, calculatedAt } });
  });

  it('keeps the job if the backend is temporarily unavailable', async () => {
    expect(
      await checkDemographics(async () => new Response('', { status: 503 }), 'id')
    ).toStrictEqual({ jobId: 'id' });
  });

  it('fails if the job does not exist anymore', async () => {
    await expect(
      checkDemographics(async () => new Response('', { status: 404 }), 'id')
    ).rejects.toMatchObject({ status: 404 });
  });

  it('fails with the diagnostics of a failed evaluation', async () => {
    await expect(
      checkDemographics(
        async () => batchResponse({ response: { status: '403', outcome: forbidden } }),
        'id'
      )
    ).rejects.toMatchObject({ status: 403, body: { message: 'Forbidden.' } });
  });

  it('fails without a report', async () => {
    await expect(
      checkDemographics(async () => batchResponse({ response: { status: '200' } }), 'id')
    ).rejects.toMatchObject({ status: 502 });
  });
});
