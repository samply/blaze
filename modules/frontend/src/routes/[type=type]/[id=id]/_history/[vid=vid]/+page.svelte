<script lang="ts">
  import type { PageProps } from './$types';

  import Breadcrumb from '#lib/breadcrumb.svelte';
  import BreadcrumbEntryHome from '#lib/breadcrumb/home.svelte';
  import BreadcrumbEntryType from '#lib/breadcrumb/type.svelte';
  import BreadcrumbEntryResource from '#lib/breadcrumb/resource.svelte';
  import BreadcrumbEntryVersion from '#lib/breadcrumb/version.svelte';
  import ResourceCard from '#lib/resource/resource-card.svelte';

  import { resourceTypeCustomization } from '#lib/resource/type-customizations/index.js';

  let { data, params }: PageProps = $props();

  let Header = $derived(resourceTypeCustomization(params.type).Header);
</script>

<svelte:head>
  <title>Version ${params.vid} - {params.type}/{params.id} - Blaze</title>
</svelte:head>

<header class="mx-auto max-w-7xl sm:px-6 lg:px-8">
  <Breadcrumb>
    <BreadcrumbEntryHome />
    <BreadcrumbEntryType {...params} />
    <BreadcrumbEntryResource {...params} />
    <BreadcrumbEntryVersion {...params} />
  </Breadcrumb>
</header>

<main class="mx-auto max-w-7xl py-4 sm:px-6 lg:px-8">
  <ResourceCard resource={data.resource}>
    {#snippet header()}
      {#if Header}
        <Header resource={data.resource} id={params.id} vid={params.vid} />
      {/if}
    {/snippet}
  </ResourceCard>
</main>
