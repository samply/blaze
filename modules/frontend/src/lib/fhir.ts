import type {
  Bundle,
  BundleLink,
  CodeableConcept,
  Coding,
  Parameters,
  ParametersParameter
} from 'fhir/r4';

export enum SearchParamType {
  number = 'number',
  date = 'date',
  string = 'string',
  token = 'token',
  reference = 'reference',
  composite = 'composite',
  quantity = 'quantity',
  uri = 'uri',
  special = 'special'
}

export enum RestfulInteraction {
  read = 'read',
  vread = 'vread',
  update = 'update',
  patch = 'patch',
  delete = 'delete',
  historyInstance = 'history-instance',
  historyType = 'history-type',
  create = 'create',
  searchType = 'search-type'
}

export function bundleLink(bundle: Bundle, relation: string): BundleLink | undefined {
  return bundle.link?.filter((l) => l.relation == relation)[0];
}

/**
 * Returns the search params of the self link of `bundle`, which describe the
 * search the bundle is a page of, or no params if there is no self link.
 *
 * Unlike the opaque paging URLs, the self link carries the search params in
 * clear and is the same on every page of a search.
 */
export function selfLinkSearchParams(bundle: Bundle): URLSearchParams {
  const url = bundleLink(bundle, 'self')?.url;
  return url === undefined ? new URLSearchParams() : new URL(url).searchParams;
}

export function coding(concept: CodeableConcept, system: string): Coding | undefined {
  return concept.coding?.filter((c) => c.system == system)[0];
}

export function parameter(concept: Parameters, name: string): ParametersParameter | undefined {
  return concept.parameter?.filter((c) => c.name == name)[0];
}

export function parameterParts(
  concept: Parameters,
  name: string
): ParametersParameter[] | undefined {
  return concept.parameter?.filter((c) => c.name == name);
}

export function parameterValue(
  parameter: ParametersParameter
): Coding | string | number | boolean | undefined {
  if ('valueCode' in parameter) return parameter.valueCode;
  if ('valueCoding' in parameter) return parameter.valueCoding;
  if ('valueString' in parameter) return parameter.valueString;
  if ('valueInteger' in parameter) return parameter.valueInteger;
  if ('valueBoolean' in parameter) return parameter.valueBoolean;
  if ('valueDateTime' in parameter) return parameter.valueDateTime;
  if ('valueDecimal' in parameter) return parameter.valueDecimal;
}

export type HttpMethod = 'GET' | 'HEAD' | 'POST' | 'PUT' | 'DELETE' | 'PATCH';

export type SearchMode = 'match' | 'include' | 'outcome';
