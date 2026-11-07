import type { Parameters } from 'fhir/r4';
import { backendUrl } from '#lib/backend.js';
import { error } from '@sveltejs/kit';
import { ENABLE_PATIENT_DEMOGRAPHICS } from '$app/env/private';
import type { PageServerLoad } from './$types';
import { patientTotal, resourceTypeTotals } from '#lib/home/resource-type-totals.js';
import { checkDemographics, startDemographics } from '#lib/home/fetch-demographics.js';
import type { Demographics } from '#lib/home/demographics.js';
import { createAsyncCache } from '#lib/server/async-cache.js';

const minute = 60 * 1000;

const demographicsCache = createAsyncCache<Demographics>({
  maxAge: 60 * minute,
  retryDelay: 5 * minute
});

export const load: PageServerLoad = async ({ fetch }) => {
  const res = await fetch(backendUrl('/$totals'), { headers: { Accept: 'application/fhir+json' } });

  if (!res.ok) {
    error(res.status, 'error while executing the $totals operation');
  }

  const totals = resourceTypeTotals((await res.json()) as Parameters);

  return {
    resourceTypeTotals: totals,
    demographics:
      ENABLE_PATIENT_DEMOGRAPHICS && patientTotal(totals) > 0
        ? await demographicsCache.get({
            start: () => startDemographics(fetch, new Date().getFullYear()),
            check: (jobId) => checkDemographics(fetch, jobId)
          })
        : undefined
  };
};
