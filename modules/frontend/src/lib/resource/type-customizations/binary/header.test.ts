import { describe, it, expect } from 'vitest';
import { render } from 'svelte/server';
import type { Binary } from 'fhir/r4';

import Header from './header.svelte';

function renderHeader(resource: Binary, vid?: string): string {
  return render(Header, { props: { resource, id: '0', vid } }).body;
}

const pdf: Binary = { resourceType: 'Binary', id: '0', contentType: 'application/pdf' };

describe('Binary header test', () => {
  it('links to the content of the current version', () => {
    expect(renderHeader(pdf)).toContain('href="/fhir/Binary/0/__content"');
  });

  it('links to the content of a version', () => {
    expect(renderHeader(pdf, '2')).toContain('href="/fhir/Binary/0/_history/2/__content"');
  });

  // A document navigation turns a redirect to the sign-in page into a
  // navigation and shows errors as page. The `Content-Disposition` header
  // makes the browser save the content instead of showing it.
  it('loads the content as document instead of using the download attribute', () => {
    const body = renderHeader(pdf);

    expect(body).toContain('data-sveltekit-reload');
    expect(body).not.toMatch(/\sdownload[\s>=]/);
  });

  it('shows the content type', () => {
    expect(renderHeader(pdf)).toContain('application/pdf');
  });

  it('shows no content type if it is unknown', () => {
    expect(renderHeader({ resourceType: 'Binary', id: '0' } as Binary)).not.toContain('(');
  });
});
