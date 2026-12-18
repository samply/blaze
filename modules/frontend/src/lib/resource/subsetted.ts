import type { Bundle, BundleEntry } from 'fhir/r4';
import type { SummaryMode } from '#lib/summary.js';
import { omittedBinarySize } from '#lib/values/omitted-binary-size.js';

const subsettedSystem = 'http://terminology.hl7.org/CodeSystem/v3-ObservationValue';

/**
 * Whether the resource of the given bundle entry is a subsetted (summary)
 * representation, according to its SUBSETTED meta tag.
 */
export function isSubsetted(entry: BundleEntry): boolean {
  const tags = entry.resource?.meta?.tag;
  return tags?.filter((c) => c.system === subsettedSystem)[0]?.code === 'SUBSETTED';
}

/**
 * Whether `value` or one of its elements carries content the backend omitted.
 */
export function hasOmittedContent(value: unknown): boolean {
  if (Array.isArray(value)) {
    return value.some(hasOmittedContent);
  }
  if (typeof value === 'object' && value !== null) {
    return omittedBinarySize(value) !== undefined || Object.values(value).some(hasOmittedContent);
  }
  return false;
}

/**
 * The summary mode a bundle's resources reveal, or undefined if the bundle
 * gives no evidence of its summary mode.
 *
 * The backend tags every resource of a summary as subsetted, but also every
 * resource with omitted content. So a resource not subsetted reveals the full
 * mode, and a subsetted resource without omitted content the summary mode.
 *
 * Bundles without any resource, like `_summary=count` results or history
 * bundles of deletions only, give no evidence of their summary mode. Count is
 * never inferred, because an empty bundle is indistinguishable from an empty
 * result set.
 */
export function bundleSummaryMode(bundle: Bundle): SummaryMode | undefined {
  const entries = bundle.entry?.filter((entry) => entry.resource !== undefined) ?? [];
  if (!entries.every(isSubsetted)) return 'full';
  if (entries.some((entry) => !hasOmittedContent(entry.resource))) return 'summary';
  return undefined;
}
