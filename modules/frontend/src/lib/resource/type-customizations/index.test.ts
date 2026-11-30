import { describe, it, expect } from 'vitest';
import type { SummaryState } from '#lib/summary.js';
import {
  customizedSummaryState,
  readSummaryQuery,
  resourceTypeCustomization
} from '#lib/resource/type-customizations/index.js';

describe('resourceTypeCustomization test', () => {
  // The content of a Binary can be many megabytes and isn't shown anyway.
  it('loads Binaries only as summary', () => {
    expect(resourceTypeCustomization('Binary').summaryOnly).toBe(true);
  });

  it('renders a header for a Binary', () => {
    expect(resourceTypeCustomization('Binary').Header).toBeDefined();
  });

  it('has an empty customization for other types', () => {
    expect(resourceTypeCustomization('Patient')).toEqual({});
  });

  it('has an empty customization for properties of plain objects', () => {
    expect(resourceTypeCustomization('constructor')).toEqual({});
  });
});

describe('customizedSummaryState test', () => {
  it.each([{ mode: 'full' }, { mode: 'count' }, { mode: 'summary' }, {}] as SummaryState[])(
    'fixes %o to summary if only loaded as summary',
    (requested) => {
      expect(customizedSummaryState({ summaryOnly: true }, requested)).toEqual({
        mode: 'summary',
        fixed: true
      });
    }
  );

  it.each([{ mode: 'full' }, { mode: 'count' }, {}] as SummaryState[])(
    'keeps %o without customization',
    (requested) => {
      expect(customizedSummaryState({}, requested)).toBe(requested);
    }
  );
});

describe('readSummaryQuery test', () => {
  it('reads as summary if only loaded as summary', () => {
    expect(readSummaryQuery({ summaryOnly: true })).toBe('_summary=true');
  });

  it('reads completely without customization', () => {
    expect(readSummaryQuery({})).toBeUndefined();
  });
});
