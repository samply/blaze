import { describe, it, expect, vi } from 'vitest';
import { binaryContent } from '#lib/server/binary-content.js';

const readRoute = '/[type=type]/[id=id]';
const vreadRoute = '/[type=type]/[id=id]/_history/[vid=vid]';

function contentResponse(body: BodyInit, contentType = 'application/pdf') {
  return new Response(body, { headers: { 'Content-Type': contentType, 'Content-Length': '3' } });
}

/**
 * Calls the handle with a request of `url` to the route `routeId` with
 * `params`, answering backend requests with `response`.
 */
async function callBinaryContent(
  options: {
    routeId?: string | null;
    params?: Record<string, string>;
    url?: string;
  },
  response: Response = contentResponse('pdf')
) {
  const event = {
    route: { id: options.routeId === undefined ? vreadRoute : options.routeId },
    params: options.params ?? { type: 'Binary', id: '0', vid: '2' },
    url: new URL(
      options.url ?? 'http://localhost/fhir/Binary/0/_history/2?_format=application/octet-stream'
    ),
    fetch: vi.fn<typeof globalThis.fetch>(async () => response)
  };
  const resolve = vi.fn().mockResolvedValue(new Response('page'));
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const result: Response = await binaryContent({ event: event as any, resolve } as any);
  return { event, result, resolve };
}

describe('binaryContent test', () => {
  it('requests the raw content of the version with the format', async () => {
    const { event, resolve } = await callBinaryContent({});

    expect(event.fetch).toHaveBeenCalledWith(
      '/fhir/Binary/0/_history/2?_format=application%2Foctet-stream'
    );
    expect(resolve).not.toHaveBeenCalled();
  });

  it('requests the raw content of the current version with the format', async () => {
    const { event, result } = await callBinaryContent({
      routeId: readRoute,
      params: { type: 'Binary', id: '0' },
      url: 'http://localhost/fhir/Binary/0?_format=application/octet-stream'
    });

    expect(event.fetch).toHaveBeenCalledWith('/fhir/Binary/0?_format=application%2Foctet-stream');
    expect(result.headers.get('Content-Disposition')).toBe('attachment; filename="0.pdf"');
  });

  it('returns the content as attachment', async () => {
    const { result } = await callBinaryContent({});

    expect(result.status).toBe(200);
    expect(result.headers.get('Content-Type')).toBe('application/pdf');
    expect(result.headers.get('Content-Length')).toBe('3');
    expect(result.headers.get('Content-Disposition')).toBe('attachment; filename="0.pdf"');
    expect(await result.text()).toBe('pdf');
  });

  // Buffering the content would let the memory used grow with its size.
  it('streams the content without buffering it', async () => {
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('pdf'));
        controller.close();
      }
    });

    const { result } = await callBinaryContent({}, contentResponse(body));

    expect(result.body).toBe(body);
  });

  it('omits the Content-Type and Content-Length headers if the backend sends none', async () => {
    const backendResponse = new Response('pdf');
    backendResponse.headers.delete('Content-Type');

    const { result } = await callBinaryContent({}, backendResponse);

    expect(result.headers.get('Content-Type')).toBeNull();
    expect(result.headers.get('Content-Length')).toBeNull();
    expect(result.headers.get('Content-Disposition')).toBe('attachment; filename="0"');
  });

  // The fetch decodes a compressed body, so the Content-Length of the encoded
  // body would cut the download off.
  it('omits the Content-Length header if the backend sends an encoded body', async () => {
    const backendResponse = new Response('pdf', {
      headers: { 'Content-Encoding': 'gzip', 'Content-Length': '2' }
    });

    const { result } = await callBinaryContent({}, backendResponse);

    expect(result.headers.get('Content-Length')).toBeNull();
    expect(result.headers.get('Content-Encoding')).toBeNull();
    expect(await result.text()).toBe('pdf');
  });

  // Without the extension, the operating system doesn't know which program
  // opens the file. The backend sends the content type of the Binary, whatever
  // the format is.
  it.each([
    ['application/pdf', '0.pdf'],
    ['application/json', '0.json'],
    ['application/fhir+json', '0.json'],
    ['application/x-ndjson', '0.ndjson'],
    ['application/fhir+ndjson', '0.ndjson'],
    ['application/xml', '0.xml'],
    ['application/fhir+xml', '0.xml'],
    ['text/plain', '0.txt'],
    ['text/csv', '0.csv'],
    ['image/png', '0.png'],
    ['image/jpeg', '0.jpg'],
    ['application/zip', '0.zip'],
    ['text/plain; charset=utf-8', '0.txt'],
    ['Application/PDF', '0.pdf'],
    ['application/octet-stream', '0']
  ])('names the file of content type %s %s', async (contentType, fileName) => {
    const { result } = await callBinaryContent({}, contentResponse('pdf', contentType));

    expect(result.headers.get('Content-Disposition')).toBe(`attachment; filename="${fileName}"`);
  });

  // The page shows the error of the backend, like a missing or deleted
  // Binary, in the same way as without the format.
  it.each([404, 410, 500])(
    'renders the page if the backend answers with status %i',
    async (status) => {
      const cancel = vi.fn();
      const body = new ReadableStream({ cancel });

      const { result, resolve } = await callBinaryContent({}, new Response(body, { status }));

      expect(resolve).toHaveBeenCalledOnce();
      expect(await result.text()).toBe('page');
      expect(cancel).toHaveBeenCalledOnce();
    }
  );

  it.each([
    ['other types', { params: { type: 'Patient', id: '0', vid: '2' } }],
    ['other routes', { routeId: '/[type=type]/[id=id]/_history' }],
    ['unknown routes', { routeId: null }],
    ['no format', { url: 'http://localhost/fhir/Binary/0/_history/2' }],
    ['an empty format', { url: 'http://localhost/fhir/Binary/0/_history/2?_format=' }],
    ['the format html', { url: 'http://localhost/fhir/Binary/0/_history/2?_format=html' }],
    ['the format text/html', { url: 'http://localhost/fhir/Binary/0/_history/2?_format=text/html' }]
  ])('renders the page for %s', async (_, options) => {
    const { event, result, resolve } = await callBinaryContent(options);

    expect(event.fetch).not.toHaveBeenCalled();
    expect(resolve).toHaveBeenCalledWith(event);
    expect(await result.text()).toBe('page');
  });
});
