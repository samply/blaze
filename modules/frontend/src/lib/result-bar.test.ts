import { describe, it, expect } from 'vitest';
import { render } from 'svelte/server';
import type { Bundle } from 'fhir/r4';
import ResultBar from '#lib/result-bar.svelte';

/** Returns a bundle with one link per given relation, pointing to a URL named after it. */
function bundle(...relations: string[]): Bundle {
  return {
    resourceType: 'Bundle',
    type: 'searchset',
    link: relations.map((relation) => ({ relation, url: `http://localhost/${relation}` }))
  };
}

/** Returns the body of the rendered result bar of the bundle with the given link relations. */
function renderWithLinks(...relations: string[]): string {
  return render(ResultBar, { props: { bundle: bundle(...relations) } }).body;
}

/** Returns the URL of the single link with the given label or undefined if there is none. */
function linkUrl(body: string, label: string): string | undefined {
  const links = [...body.matchAll(/<a\s[^>]*href="([^"]*)"[^>]*>([\s\S]*?)<\/a>/g)].filter((link) =>
    link[2].includes(label)
  );
  expect(links.length).toBeLessThan(2);
  return links[0]?.[1];
}

/** Returns whether the control with the given label is rendered as disabled. */
function isDisabled(body: string, label: string): boolean {
  return [...body.matchAll(/<button\s[^>]*disabled[^>]*>([\s\S]*?)<\/button>/g)].some((button) =>
    button[1].includes(label)
  );
}

describe('result bar test', () => {
  it('renders the total of the bundle', () => {
    const { body } = render(ResultBar, { props: { bundle: { ...bundle(), total: 42 } } });
    expect(body).toContain('Total: 42');
  });
  it('renders no total for a bundle without one', () => {
    expect(renderWithLinks()).not.toContain('Total:');
  });
  it('renders the paging controls inside a labelled navigation', () => {
    expect(renderWithLinks()).toContain('aria-label="Paging"');
  });
  it('disables all paging controls for a bundle without links', () => {
    const body = renderWithLinks();
    expect(isDisabled(body, 'First')).toBe(true);
    expect(isDisabled(body, 'Previous')).toBe(true);
    expect(isDisabled(body, 'Next')).toBe(true);
    expect(body).not.toContain('<a');
  });
  it('disables all paging controls for a bundle with only a self link', () => {
    const body = renderWithLinks('self');
    expect(isDisabled(body, 'First')).toBe(true);
    expect(isDisabled(body, 'Previous')).toBe(true);
    expect(isDisabled(body, 'Next')).toBe(true);
    expect(body).not.toContain('<a');
  });
  it('enables only the next control on a first search result page or a history page', () => {
    const body = renderWithLinks('self', 'next');
    expect(linkUrl(body, 'Next')).toBe('http://localhost/next');
    expect(isDisabled(body, 'First')).toBe(true);
    expect(isDisabled(body, 'Previous')).toBe(true);
  });
  it('enables all controls on a middle search result page', () => {
    const body = renderWithLinks('self', 'first', 'previous', 'next');
    expect(linkUrl(body, 'First')).toBe('http://localhost/first');
    expect(linkUrl(body, 'Previous')).toBe('http://localhost/previous');
    expect(linkUrl(body, 'Next')).toBe('http://localhost/next');
    expect(body).not.toContain('disabled');
  });
  it('enables the first control on a deep page without a previous link', () => {
    const body = renderWithLinks('self', 'first', 'next');
    expect(linkUrl(body, 'First')).toBe('http://localhost/first');
    expect(linkUrl(body, 'Next')).toBe('http://localhost/next');
    expect(isDisabled(body, 'Previous')).toBe(true);
  });
  it('disables the next control on the last search result page', () => {
    const body = renderWithLinks('self', 'first', 'previous');
    expect(linkUrl(body, 'First')).toBe('http://localhost/first');
    expect(linkUrl(body, 'Previous')).toBe('http://localhost/previous');
    expect(isDisabled(body, 'Next')).toBe(true);
  });
  it('never offers the self link as a paging control', () => {
    const body = renderWithLinks('self', 'first', 'previous', 'next');
    expect(body).not.toContain('http://localhost/self');
  });
});
