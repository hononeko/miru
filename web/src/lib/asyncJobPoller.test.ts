import { describe, expect, it, vi } from 'vitest';
import { MiruApiError } from '$api/client';
import {
	abortableDelay,
	createAbortError,
	isTransientPollError,
	pollAsyncJob,
	throwIfAborted
} from './asyncJobPoller';

describe('asyncJobPoller', () => {
	it('polls until COMPLETED and emits progress snapshots in order', async () => {
		const states = [
			{ status: 'QUEUED', percent: 0 },
			{ status: 'RUNNING', percent: 50 },
			{ status: 'COMPLETED', percent: 100 }
		];
		let idx = 0;
		const seen: number[] = [];

		const result = await pollAsyncJob({
			fetchJob: async () => states[idx++],
			onProgress: (job) => seen.push(job.percent),
			intervalMs: 1
		});

		expect(result).toEqual({ status: 'COMPLETED', percent: 100 });
		expect(seen).toEqual([0, 50, 100]);
	});

	it('throws MiruApiError with server ProblemDetails or fallbackError when FAILED', async () => {
		const errWithProblem = await pollAsyncJob({
			fetchJob: async () => ({
				status: 'FAILED',
				error: { status: 422, title: 'Bad Input', detail: 'Corrupt file' }
			}),
			intervalMs: 1
		}).catch((e: unknown) => e);
		expect(errWithProblem).toBeInstanceOf(MiruApiError);
		expect(errWithProblem).toMatchObject({ status: 422, title: 'Bad Input', detail: 'Corrupt file' });

		const errFallback = await pollAsyncJob({
			fetchJob: async () => ({ status: 'FAILED', error: null }),
			fallbackError: { title: 'Custom Fail', detail: 'Custom detail' },
			intervalMs: 1
		}).catch((e: unknown) => e);
		expect(errFallback).toBeInstanceOf(MiruApiError);
		expect(errFallback).toMatchObject({ status: 500, title: 'Custom Fail', detail: 'Custom detail' });
	});

	it('retries transient HTTP 502/503/504 and network errors up to maxTransientRetries, then throws', async () => {
		expect(isTransientPollError(new MiruApiError(502))).toBe(true);
		expect(isTransientPollError(new MiruApiError(503))).toBe(true);
		expect(isTransientPollError(new MiruApiError(504))).toBe(true);
		expect(isTransientPollError(new TypeError('Failed to fetch'))).toBe(true);
		expect(isTransientPollError(new MiruApiError(400))).toBe(false);
		expect(isTransientPollError(new MiruApiError(500))).toBe(false);
		expect(isTransientPollError(createAbortError())).toBe(false);

		let attempts = 0;
		const recovered = await pollAsyncJob({
			fetchJob: async () => {
				attempts += 1;
				if (attempts === 1) throw new MiruApiError(503, { detail: 'Standby' });
				if (attempts === 2) throw new TypeError('Network reset');
				return { status: 'COMPLETED' };
			},
			intervalMs: 1,
			maxTransientRetries: 2
		});
		expect(recovered.status).toBe('COMPLETED');
		expect(attempts).toBe(3);

		let exhaustedCalls = 0;
		await expect(
			pollAsyncJob({
				fetchJob: async () => {
					exhaustedCalls += 1;
					throw new MiruApiError(504, { detail: 'Gateway Timeout' });
				},
				intervalMs: 1,
				maxTransientRetries: 2
			})
		).rejects.toBeInstanceOf(MiruApiError);
		expect(exhaustedCalls).toBe(3);
	});

	it('fails immediately on non-transient errors without retrying', async () => {
		const fetchJob = vi.fn(async () => {
			throw new MiruApiError(404, { detail: 'Job not found' });
		});

		await expect(
			pollAsyncJob({ fetchJob, intervalMs: 1, maxTransientRetries: 5 })
		).rejects.toMatchObject({ status: 404, detail: 'Job not found' });
		expect(fetchJob).toHaveBeenCalledTimes(1);
	});

	it('honors AbortSignal before polling and while sleeping between polls', async () => {
		const preAborted = new AbortController();
		preAborted.abort();
		expect(() => throwIfAborted(preAborted.signal)).toThrow();
		await expect(
			pollAsyncJob({
				fetchJob: async () => ({ status: 'COMPLETED' }),
				signal: preAborted.signal
			})
		).rejects.toMatchObject({ name: 'AbortError' });

		const midController = new AbortController();
		const delayPromise = abortableDelay(5_000, midController.signal);
		midController.abort();
		await expect(delayPromise).rejects.toMatchObject({ name: 'AbortError' });

		const pollController = new AbortController();
		let calls = 0;
		const pollPromise = pollAsyncJob({
			fetchJob: async () => {
				calls += 1;
				setTimeout(() => pollController.abort(), 5);
				return { status: 'RUNNING' };
			},
			signal: pollController.signal,
			intervalMs: 5_000
		});
		await expect(pollPromise).rejects.toMatchObject({ name: 'AbortError' });
		expect(calls).toBe(1);
	});
});
