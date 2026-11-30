<script lang="ts">
  import type { PageProps } from './$types';

  import { page } from '$app/state';

  import ResultBar from '#lib/result-bar.svelte';
  import EntryCard from '#lib/resource/entry-card.svelte';
  import SummaryControl from '#lib/summary-control.svelte';
  import SummaryBanner from '#lib/summary-banner.svelte';

  let { data }: PageProps = $props();
</script>

<svelte:head>
  <title>History - Blaze</title>
</svelte:head>

<main class="mx-auto flex max-w-7xl flex-col sm:px-6 lg:px-8">
  <ResultBar bundle={data.bundle}>
    <p class="grow"></p>
    <SummaryControl {...data.summaryState} kind="history" url={page.url} />
  </ResultBar>

  <SummaryBanner {...data.summaryState} url={page.url} />

  {#if data.bundle.entry !== undefined && data.bundle.entry.length > 0}
    {#each data.bundle.entry as entry ((entry.fullUrl || '') + (entry.response?.etag || ''))}
      <EntryCard {entry} />
    {/each}
    <ResultBar bundle={data.bundle}>
      <p class="grow"></p>
    </ResultBar>
  {:else}
    <div class="overflow-hidden py-10 text-center text-3xl text-gray-700 dark:text-gray-300">
      The history is empty
    </div>
  {/if}
</main>
