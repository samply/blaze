<script lang="ts">
  import type { PageProps } from './$types';

  import BreadcrumbEntryHome from '#lib/breadcrumb/home.svelte';
  import BreadcrumbEntryType from '#lib/breadcrumb/type.svelte';
  import BreadcrumbEntryResource from '#lib/breadcrumb/resource.svelte';

  import ResourceCard from '#lib/resource/resource-card.svelte';
  import HistoryButton from './history-button.svelte';
  import OperationDropdown from './operation-dropdown.svelte';

  import { title } from '#lib/resource.js';
  import { resourceTypeCustomization } from '#lib/resource/type-customizations/index.js';

  let { data, params }: PageProps = $props();

  let resource = $derived(data.resource);
  let Header = $derived(resourceTypeCustomization(params.type).Header);
</script>

<svelte:head>
  <title>{title(resource)} - Blaze</title>
</svelte:head>

<header class="mx-auto max-w-7xl sm:px-6 lg:px-8">
  <div class="flex gap-2 border-b border-gray-200 py-3.5 pr-4 pl-8 sm:pr-6 dark:border-gray-600">
    <nav class="flex flex-auto" aria-label="Breadcrumb">
      <ol class="flex items-center space-x-4 py-0.5">
        <BreadcrumbEntryHome />
        <BreadcrumbEntryType {...params} />
        <BreadcrumbEntryResource {...params} {resource} last />
      </ol>
    </nav>
    <OperationDropdown {...params} operations={data.operations} />
    <HistoryButton {...params} />
  </div>
</header>

{#if data.resource}
  <main class="mx-auto max-w-7xl py-4 sm:px-6 lg:px-8">
    <ResourceCard resource={data.resource}>
      {#snippet header()}
        {#if Header}
          <Header resource={data.resource} id={params.id} />
        {/if}
      {/snippet}
    </ResourceCard>
  </main>
{/if}
