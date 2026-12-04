import type { PageServerLoad } from './$types';

import { backendUrl } from '#lib/backend.js';
import { historySummaryFromUrl } from '#lib/history.js';
import { fetchHistoryBundle } from '#lib/history.js';
import { redirectToSummaryState } from '#lib/summary.js';
import {
  customizedSummaryState,
  resourceTypeCustomization
} from '#lib/resource/type-customizations/index.js';

export const load: PageServerLoad = async ({ fetch, params, url }) => {
  const customization = resourceTypeCustomization(params.type);
  const requested = historySummaryFromUrl(url.searchParams);
  const summaryState = customizedSummaryState(customization, requested);
  redirectToSummaryState(url, requested, summaryState);
  const bundle = await fetchHistoryBundle(
    fetch,
    backendUrl(`/${params.type}/${params.id}/_history`),
    url.searchParams,
    `error while loading the ${params.type}/${params.id} history bundle`
  );

  return { summaryState, bundle: bundle };
};
