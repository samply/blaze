import { describe, it, expect } from 'vitest';
import type { Bundle, BundleEntry, DocumentReference, StructureDefinition } from 'fhir/r4';
import { bundleSummaryMode, isSubsetted } from '#lib/resource/subsetted.js';

const subsettedTag = {
  system: 'http://terminology.hl7.org/CodeSystem/v3-ObservationValue',
  code: 'SUBSETTED'
};

function entry(...tag: { system: string; code: string }[]): BundleEntry {
  return { resource: { resourceType: 'Patient', meta: { tag: tag } } };
}

const omittedData = {
  extension: [
    {
      url: 'https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size',
      valueUnsignedInt: 65537
    }
  ]
};

/** An entry with a subsetted resource carrying omitted content deep inside. */
function omittedContentEntry(): BundleEntry {
  return {
    resource: {
      resourceType: 'DocumentReference',
      meta: { tag: [subsettedTag] },
      status: 'current',
      content: [{ attachment: { contentType: 'application/pdf', _data: omittedData } }]
    } as DocumentReference
  };
}

function deleteEntry(): BundleEntry {
  return { request: { method: 'DELETE', url: 'Patient/0' }, response: { status: '204' } };
}

function bundle(...entries: BundleEntry[]): Bundle {
  return { resourceType: 'Bundle', type: 'searchset', entry: entries };
}

describe('isSubsetted test', () => {
  it('returns false on an entry without resource', () => {
    expect(isSubsetted({})).toBe(false);
  });
  it('returns false on a resource without tags', () => {
    expect(isSubsetted(entry())).toBe(false);
  });
  it('returns false on a tag of another system', () => {
    expect(isSubsetted(entry({ system: 'other', code: 'SUBSETTED' }))).toBe(false);
  });
  it('returns true on the subsetted tag', () => {
    expect(isSubsetted(entry(subsettedTag))).toBe(true);
  });
});

describe('bundleSummaryMode test', () => {
  it('is unknown on a bundle without entries', () => {
    expect(bundleSummaryMode({ resourceType: 'Bundle', type: 'searchset' })).toBeUndefined();
    expect(bundleSummaryMode(bundle())).toBeUndefined();
  });
  it('is unknown on a bundle without resources', () => {
    expect(bundleSummaryMode(bundle(deleteEntry()))).toBeUndefined();
  });
  it('is full on a bundle with full resources', () => {
    expect(bundleSummaryMode(bundle(entry()))).toBe('full');
  });
  it('is summary on a bundle with subsetted resources only', () => {
    expect(bundleSummaryMode(bundle(entry(subsettedTag), entry(subsettedTag)))).toBe('summary');
  });
  // Blaze tags every resource of a summary, so one untagged resource shows that
  // the others are only tagged because of omitted content.
  it('is full on a bundle with a resource not subsetted', () => {
    expect(bundleSummaryMode(bundle(entry(), entry(subsettedTag)))).toBe('full');
    expect(bundleSummaryMode(bundle(entry(), omittedContentEntry()))).toBe('full');
  });
  it('is summary on a bundle with a subsetted resource without omitted content', () => {
    expect(bundleSummaryMode(bundle(omittedContentEntry(), entry(subsettedTag)))).toBe('summary');
  });
  it('is summary on a bundle with a subsetted definition of the omitted binary size', () => {
    const definition: BundleEntry = {
      resource: {
        resourceType: 'StructureDefinition',
        meta: { tag: [subsettedTag] },
        url: 'https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size'
      } as StructureDefinition
    };
    expect(bundleSummaryMode(bundle(definition))).toBe('summary');
  });
  // Resources carrying omitted content are subsetted in both modes.
  it('is unknown on a bundle with subsetted resources carrying omitted content only', () => {
    expect(bundleSummaryMode(bundle(omittedContentEntry()))).toBeUndefined();
  });
  it('ignores entries without resources', () => {
    expect(bundleSummaryMode(bundle(deleteEntry(), entry(subsettedTag)))).toBe('summary');
  });
});
