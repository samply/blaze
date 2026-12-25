import { describe, expect, it } from 'vitest';
import { omittedBinarySize } from './omitted-binary-size.js';

const omitted = {
  url: 'https://blaze-server.org/fhir/StructureDefinition/omitted-binary-size',
  valueUnsignedInt: 12486347
};
const other = { url: 'http://example.com/ext', valueUnsignedInt: 1 };

describe('omittedBinarySize test', () => {
  it('returns the size of the omitted-binary-size extension', () => {
    expect(omittedBinarySize({ extension: [other, omitted] })).toBe(12486347);
  });

  it('returns undefined without omitted-binary-size extension', () => {
    expect(omittedBinarySize({ extension: [other] })).toBeUndefined();
  });

  it('returns undefined without extensions', () => {
    expect(omittedBinarySize({})).toBeUndefined();
    expect(omittedBinarySize(undefined)).toBeUndefined();
  });
});
