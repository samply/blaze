import { beforeEach, describe, expect, it, vi } from 'vitest';
import { error, redirect } from '@sveltejs/kit';
import { createAsyncCache, type AsyncCache, type Progress } from '#lib/server/async-cache.js';

const maxAge = 60_000;
const retryDelay = 5_000;

const running: Progress<string> = { jobId: 'job-1' };

describe('async-cache test', () => {
  let now: number;
  let cache: AsyncCache<string>;
  const start = vi.fn<() => Promise<Progress<string>>>();
  const check = vi.fn<(jobId: string) => Promise<Progress<string>>>();

  /** Gets the state and waits for the start, if one was triggered. */
  async function get() {
    const state = await cache.get({ start, check });
    await new Promise((resolve) => setTimeout(resolve));
    return state;
  }

  function completed(value: string, calculatedAt = now): Progress<string> {
    return { result: { value, calculatedAt } };
  }

  beforeEach(() => {
    now = 1_000_000;
    cache = createAsyncCache<string>({ maxAge, retryDelay, now: () => now });
    start.mockReset().mockResolvedValue(running);
    check.mockReset().mockResolvedValue(running);
    vi.spyOn(console, 'error')
      .mockReset()
      .mockImplementation(() => {});
  });

  it('starts the calculation on the first access without waiting for it', async () => {
    start.mockReturnValue(new Promise(() => {}));

    expect(await get()).toStrictEqual({ calculating: true });
    expect(await get()).toStrictEqual({ calculating: true });
    expect(start).toHaveBeenCalledOnce();
    expect(check).not.toHaveBeenCalled();
  });

  it('checks the running job on each access', async () => {
    await get();

    expect(await get()).toStrictEqual({ calculating: true });
    expect(await get()).toStrictEqual({ calculating: true });
    expect(start).toHaveBeenCalledOnce();
    expect(check.mock.calls).toStrictEqual([['job-1'], ['job-1']]);
  });

  it('returns the result as soon as the job is completed', async () => {
    await get();
    check.mockResolvedValue(completed('a'));
    const state = { calculating: false, result: { value: 'a', calculatedAt: 1_000_000 } };

    expect(await get()).toStrictEqual(state);
    expect(await get()).toStrictEqual(state);
    expect(check).toHaveBeenCalledOnce();
  });

  it('supports a start answered with the result', async () => {
    start.mockResolvedValue(completed('a'));
    await get();

    expect((await get()).result?.value).toBe('a');
    expect(check).not.toHaveBeenCalled();
  });

  it('keeps the result until it reaches its max age', async () => {
    start.mockResolvedValueOnce(completed('a'));
    await get();

    now += maxAge - 1;
    expect((await get()).calculating).toBe(false);
    expect(start).toHaveBeenCalledOnce();

    now += 1;
    expect(await get()).toStrictEqual({
      calculating: true,
      result: { value: 'a', calculatedAt: 1_000_000 }
    });
    expect(start).toHaveBeenCalledTimes(2);
  });

  it('starts again if the result was picked up too late', async () => {
    await get();
    now += 2 * maxAge;
    check.mockResolvedValue(completed('a', 1_000_000));

    expect(await get()).toStrictEqual({
      calculating: true,
      result: { value: 'a', calculatedAt: 1_000_000 }
    });
    expect(start).toHaveBeenCalledTimes(2);
  });

  it('ignores the late answer of a check of an old job', async () => {
    await get();
    const late = Promise.withResolvers<Progress<string>>();
    check.mockReturnValueOnce(late.promise);
    const lateState = cache.get({ start, check });

    check.mockResolvedValueOnce(completed('a', now - maxAge));
    start.mockResolvedValue({ jobId: 'job-2' });
    await get();

    late.resolve(completed('old'));
    expect((await lateState).result?.value).toBe('a');

    await get();
    expect(check).toHaveBeenLastCalledWith('job-2');
  });

  for (const [name, fail] of [
    ['start', () => start.mockRejectedValueOnce(httpError(403, 'msg'))],
    ['job', () => check.mockRejectedValueOnce(httpError(403, 'msg'))]
  ] as const) {
    it(`retries a failed ${name} only after the retry delay`, async () => {
      fail();
      await get();

      expect(await get()).toStrictEqual({ calculating: false, error: 'msg' });
      now += retryDelay - 1;
      expect(await get()).toStrictEqual({ calculating: false, error: 'msg' });
      expect(start).toHaveBeenCalledOnce();

      now += 1;
      expect(await get()).toStrictEqual({ calculating: true });
      expect(start).toHaveBeenCalledTimes(2);
    });
  }

  it('hides the message of an unexpected error', async () => {
    start.mockRejectedValue(new Error('connect ECONNREFUSED 10.0.0.1:8080'));
    await get();

    expect((await get()).error).toBe('Unexpected error.');
    expect(console.error).toHaveBeenCalledOnce();
  });

  it('keeps the old result if its recalculation fails', async () => {
    start.mockResolvedValueOnce(completed('a'));
    await get();
    now += maxAge;
    start.mockRejectedValue(httpError(500, 'msg'));
    await get();

    expect(await get()).toStrictEqual({
      calculating: false,
      result: { value: 'a', calculatedAt: 1_000_000 },
      error: 'msg'
    });
  });

  it('passes a redirect of a check through and keeps the job', async () => {
    await get();
    check.mockImplementationOnce(async () => redirect(307, '/sign-in'));

    await expect(get()).rejects.toMatchObject({ status: 307, location: '/sign-in' });

    check.mockResolvedValue(completed('a'));
    expect((await get()).result?.value).toBe('a');
    expect(start).toHaveBeenCalledOnce();
  });
});

/** Returns the error that SvelteKit's `error` throws. */
function httpError(status: number, message: string): unknown {
  try {
    error(status, message);
  } catch (e) {
    return e;
  }
}
