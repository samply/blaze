<script lang="ts">
  import TimeAgo from '#lib/time-ago.svelte';
  import type { CacheState } from './cache-state.js';
  import type { Demographics } from './demographics.js';
  import DemographicsCard from './demographics-card.svelte';

  interface Props {
    demographics: CacheState<Demographics>;
  }

  let { demographics }: Props = $props();
</script>

{#if demographics.result}
  <p class="mb-4 text-xs text-gray-500 dark:text-gray-400">
    Last updated <TimeAgo value={new Date(demographics.result.calculatedAt).toISOString()} />.
    {#if demographics.calculating}
      Updating in the background…
    {:else if demographics.error}
      The last update failed: {demographics.error}
    {/if}
  </p>
  <DemographicsCard demographics={demographics.result.value} />
{:else if demographics.calculating}
  <p role="status" class="text-sm text-gray-700 dark:text-gray-300">
    The patient demographics are being calculated in the background. They show up here as soon as
    they are available.
  </p>
{:else}
  <p class="text-sm text-gray-700 dark:text-gray-300">
    The patient demographics could not be calculated: {demographics.error}
  </p>
{/if}
