import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { describe, it } from "node:test";
import { levelsOf, overloaded, parse } from "./on-call.ts";

const DIR = join(
  import.meta.dirname,
  "../../../performance/load-testing/data/on-call",
);

const HEADER =
  "way,changes_per_s,accepted_per_s,attempts,errors,med_ms,p95_ms,p99_ms,version";

describe("parse", () => {
  it("reads the columns", () => {
    assert.deepEqual(parse(`${HEADER}\ngroup,50,25.5,156,0,1916,10579,15685,1.2.3\n`), [
      { way: "group", rate: 50, accepted: 25.5, median: 1916, p99: 15685 },
    ]);
  });

  it("rejects an unexpected header", () => {
    assert.throws(() => parse("vus,requests_per_s\n1,2\n"), /unexpected header/);
  });
});

describe("levelsOf", () => {
  it("rejects a missing way", () => {
    assert.throws(() => levelsOf([], "group"), /no on-call results/);
  });
});

describe("overloaded", () => {
  const level = { way: "group", rate: 100, median: 1, p99: 1 };

  it("tolerates changes that haven't started", () => {
    assert.equal(overloaded({ ...level, accepted: 98 }), false);
  });

  it("detects an overload", () => {
    assert.equal(overloaded({ ...level, accepted: 50 }), true);
  });
});

// The docs build only logs errors thrown while rendering a component, so the
// consistency of the result files is checked here, where a failure fails the
// docs workflow.
describe("on-call data", () => {
  for (const file of readdirSync(DIR)) {
    it(file, () => {
      const levels = parse(readFileSync(join(DIR, file), "utf8"));
      const rates = (way: string) => levelsOf(levels, way).map(({ rate }) => rate);
      assert.deepEqual(rates("group"), rates("roles"));
    });
  }
});
