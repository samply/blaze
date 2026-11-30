import { describe, it, expect } from 'vitest';
import { render } from 'svelte/server';
import type { Bundle } from 'fhir/r4';
import ResultBar from '#lib/result-bar.svelte';

const bundle: Bundle = { resourceType: 'Bundle', type: 'searchset' };

describe('result bar test', () => {
  it('renders the total of the bundle', () => {
    const { body } = render(ResultBar, { props: { bundle: { ...bundle, total: 42 } } });
    expect(body).toContain('Total: 42');
  });
  it('renders no total for a bundle without one', () => {
    const { body } = render(ResultBar, { props: { bundle } });
    expect(body).not.toContain('Total:');
  });
});
