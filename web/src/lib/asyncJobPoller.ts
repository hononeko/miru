import { MiruApiError } from '$api/client';
import type { ProblemDetails } from '$api/types';

export const DEFAULT_POLL_INTERVAL_MS = 1000;
export const DEFAULT_MAX_TRANSIENT_POLL_RETRIES = 5;

const TRANSIENT_POLL_STATUSES = new Set([502, 503, 504]);

export interface AsyncJobSnapshot {
	status: string;
	error?: Partial<ProblemDetails> | null;
}

export interface PollAsyncJobOptions<T extends AsyncJobSnapshot> {
	/** Fetches the latest job snapshot; receives the caller's optional `AbortSignal`. */
	fetchJob: (signal?: AbortSignal) => Promise<T>;
	/** Called after each successful poll response (including terminal responses). */
	onProgress?: (job: T) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
	/** Fallback Problem Details used when a job reaches `FAILED` without an `error` payload. */
	fallbackError?: Partial<ProblemDetails>;
	/** Terminal completion predicate (defaults to `job.status === 'COMPLETED'`). */
	isCompleted?: (job: T) => boolean;
	/** Terminal failure predicate (defaults to `job.status === 'FAILED'`). */
	isFailed?: (job: T) => boolean;
}

export function createAbortError(): Error {
	if (typeof DOMException !== 'undefined') {
		return new DOMException('The operation was aborted.', 'AbortError');
	}
	const err = new Error('The operation was aborted.');
	err.name = 'AbortError';
	return err;
}

export function throwIfAborted(signal?: AbortSignal): void {
	if (signal?.aborted) {
		throw createAbortError();
	}
}

export function isTransientPollError(err: unknown): boolean {
	if (err instanceof Error && err.name === 'AbortError') return false;
	if (err instanceof MiruApiError) return TRANSIENT_POLL_STATUSES.has(err.status);
	return true;
}

export function abortableDelay(ms: number, signal?: AbortSignal): Promise<void> {
	if (ms <= 0) {
		throwIfAborted(signal);
		return Promise.resolve();
	}
	return new Promise((resolve, reject) => {
		if (signal?.aborted) {
			reject(createAbortError());
			return;
		}
		const timer = setTimeout(() => {
			signal?.removeEventListener('abort', onAbort);
			resolve();
		}, ms);
		const onAbort = () => {
			clearTimeout(timer);
			reject(createAbortError());
		};
		signal?.addEventListener('abort', onAbort, { once: true });
	});
}

/**
 * Polls an asynchronous backend job endpoint with linear transient backoff (`502`/`503`/`504` and
 * network errors), `AbortSignal` cancellation, and terminal `COMPLETED`/`FAILED` handling.
 */
export async function pollAsyncJob<T extends AsyncJobSnapshot>({
	fetchJob,
	onProgress,
	signal,
	intervalMs = DEFAULT_POLL_INTERVAL_MS,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES,
	fallbackError = { title: 'Job Failed', detail: 'Async job failed.' },
	isCompleted = (job) => job.status === 'COMPLETED',
	isFailed = (job) => job.status === 'FAILED'
}: PollAsyncJobOptions<T>): Promise<T> {
	let consecutiveTransientErrors = 0;
	while (true) {
		throwIfAborted(signal);
		let job: T;
		try {
			job = await fetchJob(signal);
			consecutiveTransientErrors = 0;
		} catch (err) {
			if (isTransientPollError(err) && consecutiveTransientErrors < maxTransientRetries) {
				consecutiveTransientErrors += 1;
				await abortableDelay(intervalMs * Math.min(4, consecutiveTransientErrors), signal);
				continue;
			}
			throw err;
		}
		onProgress?.(job);
		if (isCompleted(job)) {
			return job;
		}
		if (isFailed(job)) {
			throw new MiruApiError(job.error?.status ?? 500, job.error ?? fallbackError);
		}
		await abortableDelay(intervalMs, signal);
	}
}
