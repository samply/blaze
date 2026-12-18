<script lang="ts">
  import type { Element, FhirResource } from 'fhir/r4';
  import type { Property } from '#lib/resource/properties.js';

  import { resolve } from '$app/paths';

  import Base64BinaryValue from '#lib/values/base64-binary.svelte';

  interface Props {
    resource: FhirResource;
    property: Property;
  }

  let { resource, property }: Props = $props();

  let href = $derived.by(() => {
    const id = resource.id;
    const vid = resource.meta?.versionId;
    if (id === undefined || vid === undefined) {
      return undefined;
    }
    const path = resolve('/[type=type]/[id=id]/_history/[vid=vid]', { type: 'Binary', id, vid });
    return `${path}?_format=application%2Foctet-stream`;
  });
</script>

<Base64BinaryValue
  value={property.values[0] as string | undefined}
  element={property.elements[0] as Element | undefined}
  {href}
/>
