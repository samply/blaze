import { describe, it, expect } from 'vitest';
import { render } from 'svelte/server';
import type { BundleEntry, FhirResource } from 'fhir/r4';

import SubsettedBadge from './subsetted-badge.svelte';

function renderBadge(entry: BundleEntry<FhirResource>): string {
  return render(SubsettedBadge, { props: { entry } }).body;
}

const subsettedTag = {
  system: 'http://terminology.hl7.org/CodeSystem/v3-ObservationValue',
  code: 'SUBSETTED'
};

describe('subsetted badge test', () => {
  it('names the summary mode for a subsetted resource without omitted content', () => {
    const body = renderBadge({
      resource: { resourceType: 'Patient', meta: { tag: [subsettedTag] } }
    });

    expect(body).toMatch(
      /title="Returned in summary mode \(_summary=true\); some elements are omitted\."[^>]*>\s*subsetted\s*</
    );
  });

  it('names the omitted binary content for a subsetted resource with omitted content', () => {
    const body = renderBadge({
      resource: {
        resourceType: 'Binary',
        meta: { tag: [subsettedTag] },
        contentType: 'text/plain',
        _data: {
          extension: [
            {
              url: 'https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size',
              valueUnsignedInt: 65537
            }
          ]
        }
      } as FhirResource
    });

    expect(body).toMatch(/title="Large binary content is omitted\."[^>]*>\s*subsetted\s*</);
  });

  it('is absent on a resource not subsetted', () => {
    expect(renderBadge({ resource: { resourceType: 'Patient' } })).not.toContain('subsetted');
  });
});
