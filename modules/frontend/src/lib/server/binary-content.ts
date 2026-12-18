import type { RequestEvent } from '@sveltejs/kit';
import type { Handle } from '@sveltejs/kit/hooks';
import { backendUrl } from '#lib/backend.js';

const extensions: Record<string, string> = {
  'application/pdf': 'pdf',
  'application/json': 'json',
  'application/fhir+json': 'json',
  'application/x-ndjson': 'ndjson',
  'application/fhir+ndjson': 'ndjson',
  'application/xml': 'xml',
  'application/fhir+xml': 'xml',
  'text/plain': 'txt',
  'text/csv': 'csv',
  'image/png': 'png',
  'image/jpeg': 'jpg',
  'application/zip': 'zip'
};

/**
 * Returns the file name of the content of the Binary with `id`, with the
 * extension of `contentType` if it's a common one.
 */
function fileName(id: string, contentType: string | null): string {
  const mediaType = contentType?.split(';')[0].trim().toLowerCase();
  const extension = mediaType === undefined ? undefined : extensions[mediaType];
  return extension === undefined ? id : `${id}.${extension}`;
}

const binaryRoutes = ['/[type=type]/[id=id]', '/[type=type]/[id=id]/_history/[vid=vid]'];

const pageFormats = ['html', 'text/html'];

/**
 * Returns the `_format` of a request for the raw content of a Binary, or
 * `undefined` if the request is for a page.
 */
function contentFormat({ route, params, url }: RequestEvent): string | undefined {
  if (params.type !== 'Binary' || !binaryRoutes.includes(route.id ?? '')) {
    return undefined;
  }
  const format = url.searchParams.get('_format');
  return format && !pageFormats.includes(format) ? format : undefined;
}

/**
 * Returns the response with the content in `res` as attachment.
 *
 * The content is streamed from the backend without buffering it, so that the
 * memory used doesn't grow with its size. The `Content-Length` is passed on
 * only for a body without `Content-Encoding`, because `fetch` decodes such a
 * body, so that its length differs.
 */
function attachment(id: string, res: Response): Response {
  const contentType = res.headers.get('Content-Type');
  const headers = new Headers({
    'Content-Disposition': `attachment; filename="${fileName(id, contentType)}"`
  });
  if (contentType !== null) {
    headers.set('Content-Type', contentType);
  }
  const contentLength = res.headers.get('Content-Length');
  if (contentLength !== null && !res.headers.has('Content-Encoding')) {
    headers.set('Content-Length', contentLength);
  }
  return new Response(res.body, { headers });
}

/**
 * Returns the raw content of a Binary as attachment, if the read or vread URL
 * has a `_format` other than HTML.
 *
 * The backend decides on the content by the `_format`, so the frontend only
 * forwards it. This is done in a handle, because the page route also takes
 * the browser navigations to these URLs, and its load can't return a raw
 * response.
 *
 * If the backend answers with an error, the page is rendered, which shows the
 * error in the same way as without the `_format`.
 */
export const binaryContent: Handle = async ({ event, resolve }) => {
  const format = contentFormat(event);

  if (format === undefined) {
    return resolve(event);
  }

  const { id, vid } = event.params as { id: string; vid?: string };
  const path = vid === undefined ? `/Binary/${id}` : `/Binary/${id}/_history/${vid}`;
  const res = await event.fetch(backendUrl(path, new URLSearchParams({ _format: format })));

  if (!res.ok) {
    await res.body?.cancel();
    return resolve(event);
  }

  return attachment(id, res);
};
