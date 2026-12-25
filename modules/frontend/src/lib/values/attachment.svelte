<script lang="ts">
  import type { Attachment } from 'fhir/r4';

  import Base64BinaryValue from '#lib/values/base64-binary.svelte';

  interface Props {
    values: Attachment[];
  }

  let { values }: Props = $props();
</script>

{#if values[0].contentType === 'text/cql' && values[0].data !== undefined}
  <pre class="flex overflow-auto text-sm"><code>{atob(values[0].data)}</code></pre>
{:else}
  <div class="rounded-lg ring-1 ring-gray-300 dark:ring-gray-500">
    <table class="w-full table-fixed">
      <tbody class="divide-y divide-gray-200 dark:divide-gray-600">
        {#each values as value}
          <tr>
            <td class="table-cell w-1/3 px-5 py-3 text-sm text-gray-500 dark:text-gray-400"
              >{value.contentType ?? '<not-available>'}</td
            >
            <td class="table-cell px-5 py-3 text-sm text-gray-500 dark:text-gray-400">
              <Base64BinaryValue
                value={value.data}
                element={value._data}
                href={value.data === undefined
                  ? undefined
                  : `data:${value.contentType};base64,${value.data}`}
                download
              />
            </td>
          </tr>
        {/each}
      </tbody>
    </table>
  </div>
{/if}
