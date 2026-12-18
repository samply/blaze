import type { Element } from 'fhir/r4';

const omittedBinarySizeUrl =
  'https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size';

/**
 * Returns the size in bytes of the content the backend omitted from `element`,
 * or `undefined` if it omitted nothing.
 */
export function omittedBinarySize(element: Element | undefined): number | undefined {
  return element?.extension?.find((e) => e.url === omittedBinarySizeUrl)?.valueUnsignedInt;
}
