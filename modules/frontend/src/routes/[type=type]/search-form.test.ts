import { describe, it, expect, vi } from 'vitest';
import { render } from 'svelte/server';
import { emptySearchMetadata } from '#lib/search-metadata.js';

// an opaque page URL, which fails the tests if the form reads the search from `page.url`
vi.mock('$app/state', () => ({
  page: { url: new URL('http://localhost/fhir/Patient/__page/opaque') }
}));
vi.mock('$app/navigation', () => ({ goto: () => {} }));

const { default: SearchForm } = await import('./search-form.svelte');

function renderSearchForm(searchParams: URLSearchParams): string {
  return render(SearchForm, {
    props: { searchMetadata: emptySearchMetadata(), type: 'Patient', searchParams }
  }).body;
}

describe('search form test', () => {
  it('shows the given search params instead of the ones of the page URL', () => {
    const body = renderSearchForm(new URLSearchParams('gender=male&_count=20&_summary=true'));

    expect(body).toMatch(/<input[^>]*id="search-param-0-value"[^>]*value="male"/);
    expect(body).not.toContain('search-param-1-value');
  });
  it('shows a single empty row without search params', () => {
    const body = renderSearchForm(new URLSearchParams());

    expect(body).toMatch(/<input[^>]*id="search-param-0-value"/);
    expect(body).not.toMatch(/<input[^>]*id="search-param-0-value"[^>]*value="[^"]/);
  });
});
