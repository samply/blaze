<script lang="ts">
  import type { Element } from 'fhir/r4';
  import prettyBytes from 'pretty-bytes';
  import { omittedBinarySize } from '#lib/values/omitted-binary-size.js';

  import Badge from '#lib/tailwind/badge.svelte';

  interface Props {
    value: string | undefined;
    element?: Element;
    /** The URL of the content, if it can be downloaded. */
    href?: string;
    /**
     * Whether the browser saves the content of `href` instead of loading it as
     * a document. Only for URLs that can't answer with an error page, like
     * `data:` URLs, because the browser would save that page as a file.
     */
    download?: boolean;
  }

  let { value, element, href, download = false }: Props = $props();

  let size = $derived(value === undefined ? omittedBinarySize(element) : atob(value).length);
  let prettySize = $derived(
    size === undefined ? undefined : prettyBytes(size, { binary: true, maximumFractionDigits: 1 })
  );
</script>

<!-- eslint-disable svelte/no-navigation-without-resolve -->

{#if prettySize !== undefined}
  {#if href === undefined}
    {prettySize}
  {:else}
    <a
      {href}
      download={download ? '' : undefined}
      data-sveltekit-reload
      class="font-medium text-indigo-600 hover:text-indigo-500 dark:text-indigo-300 hover:dark:text-indigo-400"
      >{prettySize}</a
    > (download)
  {/if}
  {#if value === undefined && href === undefined}
    <Badge value="omitted" />
  {/if}
{/if}
