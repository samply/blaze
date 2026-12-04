import { describe, it, expect } from 'vitest';
import { isRedirect } from '@sveltejs/kit';
import {
  redirectToSummaryState,
  summaryFromUrl,
  summaryQuery,
  withSummaryParam,
  type SummaryState
} from '#lib/summary.js';

describe('summaryFromUrl test', () => {
  function params(query: string): URLSearchParams {
    return new URLSearchParams(query);
  }

  it('returns full on absent _summary', () => {
    expect(summaryFromUrl(params(''))).toEqual({ mode: 'full' });
    expect(summaryFromUrl(params('gender=male'))).toEqual({ mode: 'full' });
  });
  it('returns summary on _summary=true', () => {
    expect(summaryFromUrl(params('_summary=true'))).toEqual({ mode: 'summary' });
  });
  it('returns full on _summary=false', () => {
    expect(summaryFromUrl(params('_summary=false'))).toEqual({ mode: 'full' });
  });
  it('returns count on _summary=count', () => {
    expect(summaryFromUrl(params('_summary=count'))).toEqual({ mode: 'count' });
  });
  it('returns unknown on _summary=text and _summary=data', () => {
    expect(summaryFromUrl(params('_summary=text'))).toEqual({});
    expect(summaryFromUrl(params('_summary=data'))).toEqual({});
  });
  it('returns unknown on an unsupported _summary value', () => {
    expect(summaryFromUrl(params('_summary=foo'))).toEqual({});
  });
});

describe('withSummaryParam test', () => {
  it('sets _summary=true for summary mode', () => {
    const url = new URL('http://localhost/Patient');
    expect(withSummaryParam(url, 'summary')).toBe('http://localhost/Patient?_summary=true');
  });
  it('sets _summary=count for count mode', () => {
    const url = new URL('http://localhost/Patient');
    expect(withSummaryParam(url, 'count')).toBe('http://localhost/Patient?_summary=count');
  });
  it('deletes _summary for full mode', () => {
    const url = new URL('http://localhost/Patient?_summary=true');
    expect(withSummaryParam(url, 'full')).toBe('http://localhost/Patient');
  });
  it('does not mutate the original URL', () => {
    const url = new URL('http://localhost/Patient?_summary=true');
    withSummaryParam(url, 'full');
    expect(url.toString()).toBe('http://localhost/Patient?_summary=true');
  });
  it('leaves unrelated search params untouched', () => {
    const url = new URL('http://localhost/Patient?gender=male&_count=50');
    expect(withSummaryParam(url, 'summary')).toBe(
      'http://localhost/Patient?gender=male&_count=50&_summary=true'
    );
    expect(withSummaryParam(url, 'full')).toBe('http://localhost/Patient?gender=male&_count=50');
  });
});

describe('summaryQuery test', () => {
  it.each([
    [{ mode: 'summary' }, '_summary=true'],
    [{ mode: 'count' }, '_summary=count'],
    [{ mode: 'full' }, undefined],
    [{}, undefined]
  ] as [SummaryState, string | undefined][])('returns the query of %o', (state, expected) => {
    expect(summaryQuery(state)).toBe(expected);
  });
});

describe('redirectToSummaryState test', () => {
  const url = new URL('http://localhost/fhir/Binary?_count=10&_summary=false');

  /** Returns the location `redirectToSummaryState` redirects to or undefined. */
  function redirectLocation(requested: SummaryState, state: SummaryState): string | undefined {
    try {
      redirectToSummaryState(url, requested, state);
      return undefined;
    } catch (e) {
      expect(isRedirect(e)).toBe(true);
      expect((e as { status: number }).status).toBe(307);
      return (e as { location: string }).location;
    }
  }

  it('redirects to the URL of another mode', () => {
    expect(redirectLocation({ mode: 'full' }, { mode: 'summary', fixed: true })).toBe(
      '/fhir/Binary?_count=10&_summary=true'
    );
  });

  it('redirects from an unknown mode', () => {
    expect(redirectLocation({}, { mode: 'summary', fixed: true })).toBe(
      '/fhir/Binary?_count=10&_summary=true'
    );
  });

  it('stays on the same mode', () => {
    expect(redirectLocation({ mode: 'summary' }, { mode: 'summary', fixed: true })).toBeUndefined();
  });

  it('stays without a mode', () => {
    expect(redirectLocation({}, {})).toBeUndefined();
  });
});
