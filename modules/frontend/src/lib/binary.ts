import { error } from '@sveltejs/kit';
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
export function fileName(id: string, contentType: string | null): string {
  const mediaType = contentType?.split(';')[0].trim().toLowerCase();
  const extension = mediaType === undefined ? undefined : extensions[mediaType];
  return extension === undefined ? id : `${id}.${extension}`;
}

/** The id and optional version id of a Binary. */
export interface BinaryParams {
  id: string;
  vid?: string;
}

function binaryPath({ id, vid }: BinaryParams): string {
  return vid === undefined ? `/Binary/${id}` : `/Binary/${id}/_history/${vid}`;
}

function binaryName({ id, vid }: BinaryParams): string {
  return vid === undefined ? `Binary with ID ${id}` : `Binary with ID ${id} and version ${vid}`;
}

function errorMessage(params: BinaryParams, status: number): string {
  const name = binaryName(params);
  switch (status) {
    case 404:
      return `The ${name} was not found.`;
    case 410:
      return params.vid === undefined
        ? `The ${name} was deleted. Please look into the history.`
        : `The ${name} was deleted.`;
    default:
      return `An error happened while loading the content of the ${name}. Please try again later.`;
  }
}

/**
 * Returns the raw content of the Binary with `params` as attachment.
 *
 * The content is streamed from the backend without buffering it, so that the
 * memory used doesn't grow with its size.
 */
export async function binaryContent(
  fetch: typeof globalThis.fetch,
  params: BinaryParams
): Promise<Response> {
  const res = await fetch(backendUrl(binaryPath(params)), {
    headers: { Accept: 'application/octet-stream' }
  });

  if (!res.ok) {
    error(res.status, errorMessage(params, res.status));
  }

  const contentType = res.headers.get('Content-Type');
  const headers = new Headers({
    'Content-Disposition': `attachment; filename="${fileName(params.id, contentType)}"`
  });
  if (contentType !== null) {
    headers.set('Content-Type', contentType);
  }
  const contentLength = res.headers.get('Content-Length');
  if (contentLength !== null) {
    headers.set('Content-Length', contentLength);
  }

  return new Response(res.body, { headers });
}
