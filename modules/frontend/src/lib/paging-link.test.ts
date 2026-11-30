import { describe, it, expect } from 'vitest';
import { createRawSnippet } from 'svelte';
import { render } from 'svelte/server';
import PagingLink from '#lib/paging-link.svelte';

const children = createRawSnippet(() => ({ render: () => '<span>Next</span>' }));

describe('paging link test', () => {
  it('renders a link to the URL if there is one', () => {
    const { body } = render(PagingLink, { props: { url: 'http://localhost/next', children } });
    expect(body).toMatch(/<a\s[^>]*href="http:\/\/localhost\/next"[^>]*>[\s\S]*<span>Next<\/span>/);
    expect(body).not.toContain('<button');
  });
  it('renders a disabled button without a URL', () => {
    const { body } = render(PagingLink, { props: { children } });
    expect(body).toMatch(/<button\s[^>]*disabled[^>]*>[\s\S]*<span>Next<\/span>/);
    expect(body).not.toContain('<a');
  });
  it('renders the primary style if primary', () => {
    const { body } = render(PagingLink, {
      props: { url: 'http://localhost/next', primary: true, children }
    });
    expect(body).toContain('bg-indigo-600');
  });
  it('renders the secondary style if not primary', () => {
    const { body } = render(PagingLink, { props: { url: 'http://localhost/next', children } });
    expect(body).not.toContain('bg-indigo-600');
    expect(body).toContain('bg-white');
  });
  it('rounds the start edge', () => {
    const { body } = render(PagingLink, { props: { edge: 'start', children } });
    expect(body).toContain('rounded-l-md');
    expect(body).not.toContain('rounded-r-md');
  });
  it('rounds the end edge', () => {
    const { body } = render(PagingLink, { props: { edge: 'end', children } });
    expect(body).toContain('rounded-r-md');
    expect(body).not.toContain('rounded-l-md');
  });
  it('rounds no edge by default', () => {
    const { body } = render(PagingLink, { props: { children } });
    expect(body).not.toContain('rounded-');
  });
  it('shows a focus outline on the link', () => {
    const { body } = render(PagingLink, { props: { url: 'http://localhost/next', children } });
    expect(body).toContain('focus-visible:outline-2');
  });
});
