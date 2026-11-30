import { describe, it, expect, vi } from 'vitest';
import { isHttpError } from '@sveltejs/kit';
import { binaryContent, fileName } from '#lib/binary.js';

describe('fileName test', () => {
  it.each([
    ['application/pdf', '0.pdf'],
    ['application/json', '0.json'],
    ['application/fhir+json', '0.json'],
    ['application/x-ndjson', '0.ndjson'],
    ['application/fhir+ndjson', '0.ndjson'],
    ['application/xml', '0.xml'],
    ['text/plain', '0.txt'],
    ['text/csv', '0.csv'],
    ['image/png', '0.png'],
    ['image/jpeg', '0.jpg'],
    ['application/zip', '0.zip']
  ])('appends the extension of %s', (contentType, expected) => {
    expect(fileName('0', contentType)).toBe(expected);
  });

  it('ignores the parameters of the content type', () => {
    expect(fileName('0', 'text/plain; charset=utf-8')).toBe('0.txt');
  });

  it('ignores the case of the content type', () => {
    expect(fileName('0', 'Application/PDF')).toBe('0.pdf');
  });

  it('appends no extension for an unknown content type', () => {
    expect(fileName('0', 'application/octet-stream')).toBe('0');
  });

  it('appends no extension without content type', () => {
    expect(fileName('0', null)).toBe('0');
  });
});

/**
 * A fetch that answers every request with `response` and records the
 * requests.
 */
function fakeFetch(response: Response) {
  return vi.fn<typeof globalThis.fetch>(async () => response);
}

function pdfResponse(body: BodyInit) {
  return new Response(body, {
    headers: { 'Content-Type': 'application/pdf', 'Content-Length': '3' }
  });
}

describe('binaryContent test', () => {
  it('requests the raw content of the current version', async () => {
    const fetch = fakeFetch(pdfResponse('pdf'));

    await binaryContent(fetch, { id: '0' });

    expect(fetch).toHaveBeenCalledWith('/fhir/Binary/0', {
      headers: { Accept: 'application/octet-stream' }
    });
  });

  it('requests the raw content of a version', async () => {
    const fetch = fakeFetch(pdfResponse('pdf'));

    await binaryContent(fetch, { id: '0', vid: '2' });

    expect(fetch).toHaveBeenCalledWith('/fhir/Binary/0/_history/2', {
      headers: { Accept: 'application/octet-stream' }
    });
  });

  it('returns the content as attachment', async () => {
    const response = await binaryContent(fakeFetch(pdfResponse('pdf')), { id: '0' });

    expect(response.status).toBe(200);
    expect(response.headers.get('Content-Type')).toBe('application/pdf');
    expect(response.headers.get('Content-Length')).toBe('3');
    expect(response.headers.get('Content-Disposition')).toBe('attachment; filename="0.pdf"');
    expect(await response.text()).toBe('pdf');
  });

  // Buffering the content would let the memory used grow with its size.
  it('streams the content without buffering it', async () => {
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('pdf'));
        controller.close();
      }
    });

    const response = await binaryContent(fakeFetch(pdfResponse(body)), { id: '0' });

    expect(response.body).toBe(body);
  });

  it('omits the Content-Length header if the backend sends none', async () => {
    const backendResponse = new Response('pdf', { headers: { 'Content-Type': 'text/plain' } });

    const response = await binaryContent(fakeFetch(backendResponse), { id: '0' });

    expect(response.headers.get('Content-Length')).toBeNull();
    expect(response.headers.get('Content-Disposition')).toBe('attachment; filename="0.txt"');
  });

  it.each([
    [{ id: '0' }, 404, 'The Binary with ID 0 was not found.'],
    [{ id: '0' }, 410, 'The Binary with ID 0 was deleted. Please look into the history.'],
    [
      { id: '0' },
      500,
      'An error happened while loading the content of the Binary with ID 0. Please try again later.'
    ],
    [{ id: '0', vid: '2' }, 404, 'The Binary with ID 0 and version 2 was not found.'],
    [{ id: '0', vid: '2' }, 410, 'The Binary with ID 0 and version 2 was deleted.'],
    [
      { id: '0', vid: '2' },
      500,
      'An error happened while loading the content of the Binary with ID 0 and version 2. Please try again later.'
    ]
  ])('fails for %o with status %i', async (params, status, message) => {
    const fetch = fakeFetch(new Response(null, { status }));

    const e = await binaryContent(fetch, params).catch((e: unknown) => e);

    expect(isHttpError(e, status)).toBe(true);
    expect((e as { body: { message: string } }).body.message).toBe(message);
  });
});
