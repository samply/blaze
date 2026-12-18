import tailwindcss from '@tailwindcss/vite';
import { defineConfig } from 'vitest/config';
import adapter from '@sveltejs/adapter-node';
import { sveltekit } from '@sveltejs/kit/vite';
import { elementTypes } from './plugins/element-types.js';

export default defineConfig({
  plugins: [
    elementTypes(),
    tailwindcss(),
    sveltekit({
      compilerOptions: {
        // Force runes mode for the project, except for libraries. Can be removed in svelte 6.
        runes: ({ filename }) =>
          filename.split(/[/\\]/).includes('node_modules') ? undefined : true
      },
      adapter: adapter(),
      // Make sets VERSION to the version of the build, see `build.clj`.
      version: { name: process.env.VERSION },
      paths: {
        base: '/fhir',
        // Backend URLs built with `resolve` have to be root-relative, see `backendUrl`.
        relative: false
      },
      csp: {
        directives: {
          'script-src': ['self'],
          'object-src': ['none'],
          'base-uri': ['none'],
          'frame-ancestors': ['none']
        }
      }
    })
  ],
  test: {
    expect: { requireAssertions: true },
    include: ['src/**/*.{test,spec}.{js,ts}', 'plugins/**/*.{test,spec}.{js,ts}']
  }
});
