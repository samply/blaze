<script lang="ts">
  import type { Snippet } from 'svelte';

  interface Props {
    /** The URL of the paging link. Without one, a disabled button is rendered instead. */
    url?: string;
    primary?: boolean;
    /** The edge of the paging group this control sits at, which gets rounded. */
    edge?: 'start' | 'end';
    children: Snippet;
  }

  let { url, primary = false, edge, children }: Props = $props();

  // the vertical padding keeps the group as high as the summary control
  const itemClass =
    'relative inline-flex not-first:-ml-px items-center gap-x-1 px-3 py-1.5 text-sm font-semibold focus:z-10';

  const focusClass =
    'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-indigo-600';

  const secondaryClass =
    'bg-white text-gray-900 ring-1 ring-gray-300 ring-inset hover:bg-gray-50 dark:bg-gray-800 dark:text-gray-100 dark:ring-gray-500 hover:dark:bg-gray-700';

  const secondaryDisabledClass =
    'bg-white text-gray-400 ring-1 ring-gray-300 ring-inset dark:bg-gray-800 dark:text-gray-500 dark:ring-gray-500';

  const primaryClass = 'bg-indigo-600 text-white hover:bg-indigo-500';

  const primaryDisabledClass = 'bg-indigo-600 text-white opacity-50';

  const edgeClasses = { start: 'rounded-l-md', end: 'rounded-r-md' };

  let edgeClass = $derived(edge ? edgeClasses[edge] : '');
</script>

<!-- eslint-disable svelte/no-navigation-without-resolve -->

{#if url}
  <a
    href={url}
    class="{itemClass} {focusClass} {edgeClass} {primary ? primaryClass : secondaryClass}"
    >{@render children()}</a
  >
{:else}
  <button
    type="button"
    disabled
    class="{itemClass} {edgeClass} {primary ? primaryDisabledClass : secondaryDisabledClass}"
    >{@render children()}</button
  >
{/if}
