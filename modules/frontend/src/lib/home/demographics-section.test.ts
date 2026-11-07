import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render } from 'svelte/server';
import { parseDemographics } from './demographics.js';
import DemographicsSection from './demographics-section.svelte';
import type { CacheState } from './cache-state.js';
import type { Demographics } from './demographics.js';

const now = Date.parse('2027-01-02T12:00:00Z');

const demographics = parseDemographics({
  resourceType: 'MeasureReport',
  status: 'complete',
  type: 'summary',
  measure: 'measure',
  period: {},
  group: [{ population: [{ count: 42 }] }]
});

const result = { value: demographics, calculatedAt: now - 12 * 60 * 1000 };

/** Renders the section to its text with normalized whitespace. */
function renderText(demographics: CacheState<Demographics>): string {
  return render(DemographicsSection, { props: { demographics } })
    .body.replace(/<[^>]*>/g, '')
    .replace(/\s+/g, ' ');
}

describe('demographics-section test', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['Date'], now });
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('tells that the demographics are calculated if there are none yet', () => {
    const text = renderText({ calculating: true });

    expect(text).toContain('being calculated in the background');
    expect(text).not.toContain('Calculated over');
  });

  it('shows the demographics together with their age', () => {
    const text = renderText({ calculating: false, result });

    expect(text).toContain('Calculated over 42 patients');
    expect(text).toContain('Last updated 12 minutes ago.');
    expect(text).not.toContain('background');
  });

  it('shows the old demographics while they are updated', () => {
    const text = renderText({ calculating: true, result });

    expect(text).toContain('Calculated over 42 patients');
    expect(text).toContain('Last updated 12 minutes ago. Updating in the background…');
  });

  it('shows the error if there are no demographics', () => {
    expect(renderText({ calculating: false, error: 'msg' })).toContain(
      'The patient demographics could not be calculated: msg'
    );
  });

  it('shows the old demographics if their update failed', () => {
    const text = renderText({ calculating: false, result, error: 'msg' });

    expect(text).toContain('Calculated over 42 patients');
    expect(text).toContain('Last updated 12 minutes ago. The last update failed: msg');
  });
});
