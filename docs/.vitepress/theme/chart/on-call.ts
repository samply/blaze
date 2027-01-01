// The results of the on-call load test, parsed from `data/on-call/<system>.csv`.

/** A measurement of one way at one rate. */
export interface Level {
  way: string;
  /** Changes arriving per second. */
  rate: number;
  /** Changes accepted per second. */
  accepted: number;
  /** Processing times in ms. */
  median: number;
  p99: number;
}

const HEADER =
  "way,changes_per_s,accepted_per_s,attempts,errors,med_ms,p95_ms,p99_ms,version";

/** Parses the content of a result file. */
export function parse(content: string): Level[] {
  const [header, ...lines] = content.trim().split("\n");
  if (header !== HEADER) {
    throw new Error(`unexpected header of on-call results: ${header}`);
  }
  return lines.map((line) => {
    const cells = line.split(",");
    const [rate, accepted, , , median, , p99] = cells.slice(1).map(Number);
    return { way: cells[0], rate, accepted, median, p99 };
  });
}

/** Returns the levels of `way`, asserting that there are some. */
export function levelsOf(levels: Level[], way: string): Level[] {
  const result = levels.filter((level) => level.way === way);
  if (result.length === 0) {
    throw new Error(`no on-call results of the way ${way}`);
  }
  return result;
}

/**
 * Returns whether fewer changes were accepted than arrived.
 *
 * Without an overload, about 2 % are missing, because they haven't started when
 * the measurement ends.
 */
export function overloaded({ rate, accepted }: Level): boolean {
  return accepted < 0.9 * rate;
}
