import type { ResourceTypeCustomization } from '../index.js';
import Header from './header.svelte';

/**
 * A Binary is only loaded as summary, because its content can be many
 * megabytes, which would end up in the memory of this app and in the page.
 * The content is downloaded via the link in the header instead.
 */
export const binary: ResourceTypeCustomization = {
  summaryOnly: true,
  Header
};
