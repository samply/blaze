import type { PageServerLoad } from './$types';

import { fetchBundleWithDuration, fetchSearchMetadata } from './util.js';
import { redirectToSummaryState, summaryFromUrl } from '#lib/summary.js';
import {
  customizedSummaryState,
  resourceTypeCustomization
} from '#lib/resource/type-customizations/index.js';

export const load: PageServerLoad = async ({ fetch, params, url }) => {
  const customization = resourceTypeCustomization(params.type);
  const requested = summaryFromUrl(url.searchParams);
  const summaryState = customizedSummaryState(customization, requested);
  redirectToSummaryState(url, requested, summaryState);

  return {
    summaryState,
    searchMetadata: await fetchSearchMetadata(fetch, params.type),
    streamed: {
      start: Date.now(),
      bundle: fetchBundleWithDuration(fetch, params, url)
    }
  };
};
