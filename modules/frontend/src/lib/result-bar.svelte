<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { Bundle } from 'fhir/r4';
  import { bundleLink } from './fhir.js';
  import { fade } from 'svelte/transition';
  import { quintIn } from 'svelte/easing';
  import { ChevronLeft, ChevronRight, ChevronDoubleLeft } from 'svelte-heros-v2';
  import PagingLink from './paging-link.svelte';
  import TotalBadge from './total-badge.svelte';

  interface Props {
    bundle: Bundle;
    children?: Snippet;
  }

  let { bundle, children }: Props = $props();

  let firstLinkUrl = $derived(bundleLink(bundle, 'first')?.url);
  let previousLinkUrl = $derived(bundleLink(bundle, 'previous')?.url);
  let nextLinkUrl = $derived(bundleLink(bundle, 'next')?.url);
</script>

<div
  in:fade|global={{ duration: 300, easing: quintIn }}
  class="flex gap-2 border-b border-gray-200 px-4 py-5 sm:px-6 dark:border-gray-600"
>
  <p class="py-1.5">
    {#if bundle.total !== undefined}
      <TotalBadge total={bundle.total} />
    {/if}
  </p>
  {@render children?.()}
  <!-- self-center keeps the group at its own height instead of stretching it to the row -->
  <nav aria-label="Paging" class="isolate inline-flex flex-none self-center rounded-md">
    <PagingLink url={firstLinkUrl} edge="start">
      <ChevronDoubleLeft variation="mini" />
      First
    </PagingLink>
    <PagingLink url={previousLinkUrl}>
      <ChevronLeft variation="mini" />
      Previous
    </PagingLink>
    <PagingLink url={nextLinkUrl} primary edge="end">
      Next
      <ChevronRight variation="mini" />
    </PagingLink>
  </nav>
</div>
