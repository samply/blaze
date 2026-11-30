import type { Component } from 'svelte';
import type { FhirResource } from 'fhir/r4';
import { summaryQuery, type SummaryState } from '#lib/summary.js';

import { binary } from './binary/index.js';

/**
 * The props of the header of the resource card on the page of a resource or
 * of one of its versions.
 */
export interface HeaderProps {
  resource: FhirResource;
  id: string;
  /** The version id, if the page shows a version. */
  vid?: string;
}

/**
 * How the pages of resources treat resources of a specific type, unlike the
 * generic way they treat all other resources.
 */
export interface ResourceTypeCustomization {
  /**
   * Set if resources of the type are only loaded as summary, because they
   * can contain large elements. Applies to the read of a resource or version
   * and to the search and history of the type or a resource.
   */
  summaryOnly?: boolean;

  /** A component rendered in the header of the resource card. */
  Header?: Component<HeaderProps>;
}

const customizations: Record<string, ResourceTypeCustomization> = {
  Binary: binary
};

/**
 * Returns the customization of resources of `type`, which is empty if they
 * are treated in the generic way.
 */
export function resourceTypeCustomization(type: string): ResourceTypeCustomization {
  return Object.hasOwn(customizations, type) ? customizations[type] : {};
}

/**
 * Returns the summary state resources are loaded with under `customization`,
 * given the `requested` one: summary, fixed so that it can't be changed, if
 * they are only loaded as summary, and `requested` otherwise.
 */
export function customizedSummaryState(
  customization: ResourceTypeCustomization,
  requested: SummaryState
): SummaryState {
  return customization.summaryOnly ? { mode: 'summary', fixed: true } : requested;
}

/**
 * Returns the `_summary` query param of the read of a single resource or
 * version under `customization`, which requests no summary mode itself.
 */
export function readSummaryQuery(customization: ResourceTypeCustomization): string | undefined {
  return summaryQuery(customizedSummaryState(customization, {}));
}
