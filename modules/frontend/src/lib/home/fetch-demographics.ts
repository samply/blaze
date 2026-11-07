import type { Bundle, MeasureReport, OperationOutcome } from 'fhir/r4';
import { error } from '@sveltejs/kit';
import { backendUrl } from '#lib/backend.js';
import type { Progress } from '#lib/server/async-cache.js';
import { demographicsParameters, parseDemographics, type Demographics } from './demographics.js';

function fail(status: number, outcome?: OperationOutcome): never {
  error(
    status,
    outcome?.issue?.[0]?.diagnostics ?? 'Error while evaluating the patient demographics.'
  );
}

async function operationOutcome(res: Response): Promise<OperationOutcome | undefined> {
  try {
    return (await res.json()) as OperationOutcome;
  } catch {
    return undefined;
  }
}

/** Returns the demographics of `report` as calculated at the date of it. */
function completed(report: MeasureReport): Progress<Demographics> {
  return {
    result: {
      value: parseDemographics(report),
      calculatedAt: report.date ? Date.parse(report.date) : Date.now()
    }
  };
}

/** Returns the last path segment of the status URL of an asynchronous request. */
function jobId(res: Response): string | undefined {
  return res.headers.get('Content-Location')?.split('/').at(-1);
}

/**
 * Starts the evaluation of the patient demographics measure inline via an
 * asynchronous `$evaluate-measure` request.
 *
 * Fails with the diagnostics of the OperationOutcome returned by the backend.
 */
export async function startDemographics(
  fetch: typeof window.fetch,
  year: number
): Promise<Progress<Demographics>> {
  const res = await fetch(backendUrl('/Measure/$evaluate-measure'), {
    method: 'POST',
    headers: {
      Accept: 'application/fhir+json',
      'Content-Type': 'application/fhir+json',
      Prefer: 'respond-async'
    },
    body: JSON.stringify(demographicsParameters(year))
  });

  if (!res.ok) {
    fail(res.status, await operationOutcome(res));
  }

  // the backend is free to respond synchronously
  if (res.status !== 202) {
    return completed((await res.json()) as MeasureReport);
  }

  return { jobId: jobId(res) ?? fail(502) };
}

/**
 * Checks the asynchronous request started by `startDemographics`.
 *
 * Fails if the evaluation failed or the request doesn't exist anymore.
 */
export async function checkDemographics(
  fetch: typeof window.fetch,
  jobId: string
): Promise<Progress<Demographics>> {
  const res = await fetch(backendUrl(`/__async-status/${jobId}`), {
    headers: { Accept: 'application/fhir+json' }
  });

  // the job survives a temporary unavailability of the backend
  if (res.status === 202 || res.status >= 500) {
    return { jobId };
  }

  if (!res.ok) {
    fail(res.status, await operationOutcome(res));
  }

  const entry = ((await res.json()) as Bundle).entry?.[0];

  if (entry?.response?.status.startsWith('2') && entry.resource) {
    return completed(entry.resource as MeasureReport);
  }

  const status = Number(entry?.response?.status);
  fail(status >= 400 ? status : 502, entry?.response?.outcome as OperationOutcome | undefined);
}
