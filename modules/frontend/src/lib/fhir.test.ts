import type { Bundle } from 'fhir/r4';

import { describe, expect, it } from 'vitest';
import { bundleLink, selfLinkSearchParams } from './fhir.js';

describe('bundleLink test', () => {
  it('missing link property', () => {
    const bundle: Bundle = { resourceType: 'Bundle', type: 'searchset' };
    expect(bundleLink(bundle, 'foo')).toBeUndefined();
  });
  it('empty link array', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: []
    };
    expect(bundleLink(bundle, 'foo')).toBeUndefined();
  });
  it('non-matching link relation', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [{ relation: 'foo', url: 'bar' }]
    };
    expect(bundleLink(bundle, 'bar')).toBeUndefined();
  });
  it('matching link relation', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [{ relation: 'foo', url: 'bar' }]
    };
    expect(bundleLink(bundle, 'foo')).toStrictEqual({ relation: 'foo', url: 'bar' });
  });
});

describe('selfLinkSearchParams test', () => {
  it('is empty for a bundle without self link', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [{ relation: 'next', url: 'http://localhost:8080/fhir/Patient/__page/foo' }]
    };
    expect([...selfLinkSearchParams(bundle)]).toStrictEqual([]);
  });
  it('is empty for a self link without query', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [{ relation: 'self', url: 'http://localhost:8080/fhir/Patient' }]
    };
    expect([...selfLinkSearchParams(bundle)]).toStrictEqual([]);
  });
  it('returns the search params of the self link in order', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [
        {
          relation: 'self',
          url: 'http://localhost:8080/fhir/Patient?gender=male&birthdate=ge2020&birthdate=lt2021&_summary=true&_count=20'
        }
      ]
    };
    expect([...selfLinkSearchParams(bundle)]).toStrictEqual([
      ['gender', 'male'],
      ['birthdate', 'ge2020'],
      ['birthdate', 'lt2021'],
      ['_summary', 'true'],
      ['_count', '20']
    ]);
  });
  it('decodes encoded values', () => {
    const bundle: Bundle = {
      resourceType: 'Bundle',
      type: 'searchset',
      link: [
        {
          relation: 'self',
          url: 'http://localhost:8080/fhir/Observation?code=http%3A%2F%2Floinc.org%7C8480-6'
        }
      ]
    };
    expect(selfLinkSearchParams(bundle).get('code')).toBe('http://loinc.org|8480-6');
  });
});
