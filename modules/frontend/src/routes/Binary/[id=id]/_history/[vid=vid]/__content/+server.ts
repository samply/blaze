import type { RequestHandler } from './$types';
import { binaryContent } from '#lib/binary.js';

export const GET: RequestHandler = ({ fetch, params }) => binaryContent(fetch, params);
