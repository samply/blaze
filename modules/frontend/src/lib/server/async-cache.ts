import { isHttpError, isRedirect } from '@sveltejs/kit';
import type { CachedResult, CacheState } from '#lib/home/cache-state.js';

/** Either the id of the job still running at the backend or its result. */
export type Progress<T> = { jobId: string } | { result: CachedResult<T> };

/** A calculation done by an asynchronous job of the backend. */
export interface Calculation<T> {
  start: () => Promise<Progress<T>>;
  check: (jobId: string) => Promise<Progress<T>>;
}

interface Options {
  /** the age in milliseconds from which on a result is recalculated */
  maxAge: number;
  /** the time in milliseconds to wait before a failed calculation is retried */
  retryDelay: number;
  /** returns the current time in milliseconds since the epoch */
  now?: () => number;
}

export interface AsyncCache<T> {
  /**
   * Returns what is known at the moment, without waiting for a calculation.
   *
   * Checks the running job, if there is one. Starts a new calculation if there
   * is no result yet or the result is outdated. So nothing happens without
   * access, and each request to the backend is done on behalf of the user
   * currently accessing the cache. That's important because jobs can run longer
   * than the access token of the user who started them is valid.
   */
  get: (calculation: Calculation<T>) => Promise<CacheState<T>>;
}

/** Returns the message of errors made for users, hiding that of all others. */
function errorMessage(e: unknown): string {
  return isHttpError(e) ? e.body.message : 'Unexpected error.';
}

/**
 * Creates a cache of a single value that is expensive to calculate.
 *
 * The cache lives in the memory of the server process. The value is shared by
 * all users, so it must not depend on the user whose request calculates it.
 */
export function createAsyncCache<T>({
  maxAge,
  retryDelay,
  now = Date.now
}: Options): AsyncCache<T> {
  let starting = false;
  let jobId: string | undefined;
  let result: CachedResult<T> | undefined;
  let failure: { message: string; failedAt: number } | undefined;

  function isCalculating(): boolean {
    return starting || jobId !== undefined;
  }

  function isCalculationDue(): boolean {
    if (isCalculating()) return false;
    if (failure) return now() - failure.failedAt >= retryDelay;
    return !result || now() - result.calculatedAt >= maxAge;
  }

  function update(progress: Progress<T>): void {
    if ('result' in progress) {
      jobId = undefined;
      result = progress.result;
    } else {
      jobId = progress.jobId;
    }
  }

  function fail(e: unknown): void {
    console.error('Error while calculating a cached value.', e);
    jobId = undefined;
    failure = { message: errorMessage(e), failedAt: now() };
  }

  async function start(calculation: Calculation<T>): Promise<void> {
    starting = true;
    failure = undefined;
    try {
      update(await calculation.start());
    } catch (e) {
      fail(e);
    } finally {
      starting = false;
    }
  }

  async function check(calculation: Calculation<T>, checkedJobId: string): Promise<void> {
    // a concurrent access can have settled the job in the meantime
    const isCurrent = () => jobId === checkedJobId;
    try {
      const progress = await calculation.check(checkedJobId);
      if (isCurrent()) update(progress);
    } catch (e) {
      if (isRedirect(e)) throw e;
      if (isCurrent()) fail(e);
    }
  }

  return {
    async get(calculation) {
      if (jobId !== undefined) {
        await check(calculation, jobId);
      }
      if (isCalculationDue()) {
        void start(calculation);
      }
      return {
        calculating: isCalculating(),
        ...(result && { result }),
        ...(failure && { error: failure.message })
      };
    }
  };
}
