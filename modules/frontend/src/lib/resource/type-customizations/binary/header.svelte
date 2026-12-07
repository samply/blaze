<script lang="ts">
  import type { Binary } from 'fhir/r4';
  import type { HeaderProps } from '../index.js';

  import { resolve } from '$app/paths';
  import { ArrowDownTray } from 'svelte-heros-v2';

  let { resource, id, vid }: HeaderProps = $props();

  let contentType = $derived((resource as Binary).contentType);

  // answers with the `Content-Disposition` header `attachment`, so that the
  // browser saves the content instead of showing it
  let href = $derived(
    vid === undefined
      ? resolve('/Binary/[id=id]/__content', { id })
      : resolve('/Binary/[id=id]/_history/[vid=vid]/__content', { id, vid })
  );
</script>

<!--
  No `download` attribute: with it, the browser would save a redirect to the
  sign-in page or an error page as file. As document load, a redirect becomes a
  navigation and an error is shown as page. `data-sveltekit-reload` keeps the
  client-side router out of it, because the URL is no page.
-->
<a
  {href}
  data-sveltekit-reload
  class="flex flex-none items-center gap-1 rounded-md bg-white px-2 py-1 text-sm font-semibold text-gray-900 ring-1 ring-gray-300 ring-inset hover:bg-gray-50 dark:bg-gray-800 dark:text-gray-100 dark:ring-gray-500 hover:dark:bg-gray-700"
  title="Download the content"
  ><ArrowDownTray class="size-4" />Download{#if contentType}&nbsp;({contentType}){/if}</a
>
