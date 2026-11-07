export interface CachedResult<T> {
  value: T;
  /** the time the calculation finished in milliseconds since the epoch */
  calculatedAt: number;
}

/** What a cache knows about a value calculated in the background. */
export interface CacheState<T> {
  /** whether a calculation is running at the moment */
  calculating: boolean;
  /** the last successfully calculated value, missing if there was none yet */
  result?: CachedResult<T>;
  /** the message of the error if the last calculation failed */
  error?: string;
}
