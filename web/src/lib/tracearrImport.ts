import { api, MiruApiError, unwrap } from './api/client';
import type {
	InspectTracearrRequest,
	InspectTracearrResponse,
	StartTracearrImportRequest,
	TracearrImportJobResponse
} from './api/types';

export interface PollTracearrImportJobOptions {
	jobId: string;
	onProgress?: (job: TracearrImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
}

function createAbortError(): Error {
	if (typeof DOMException !== 'undefined') {
		return new DOMException('The operation was aborted.', 'AbortError');
	}
	const err = new Error('The operation was aborted.');
	err.name = 'AbortError';
	return err;
}

function throwIfAborted(signal?: AbortSignal): void {
	if (signal?.aborted) {
		throw createAbortError();
	}
}

function abortableDelay(ms: number, signal?: AbortSignal): Promise<void> {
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

/** Validates Tracearr URL & Public API v2 token and discovers servers + Miru mapping targets. */
export async function inspectTracearrInstance(
	body: InspectTracearrRequest,
	signal?: AbortSignal
): Promise<InspectTracearrResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/tracearr/inspect', {
			body,
			signal
		})
	);
}

/** Starts an asynchronous Tracearr import (or dry-run preview) job on the leader instance. */
export async function startTracearrImportJob(
	body: StartTracearrImportRequest,
	signal?: AbortSignal
): Promise<TracearrImportJobResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/tracearr/jobs', {
			body,
			signal
		})
	);
}

/** Best-effort cancels an active Tracearr import job on the server. */
export async function cancelTracearrImportJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/tracearr/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Polls `GET /api/v1/admin/imports/tracearr/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollTracearrImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000
}: PollTracearrImportJobOptions): Promise<TracearrImportJobResponse> {
	while (true) {
		throwIfAborted(signal);
		const job = unwrap(
			await api.GET('/api/v1/admin/imports/tracearr/jobs/{jobId}', {
				params: { path: { jobId } },
				signal
			})
		);
		onProgress?.(job);
		if (job.status === 'COMPLETED') {
			return job;
		}
		if (job.status === 'FAILED') {
			throw new MiruApiError(
				job.error?.status ?? 500,
				job.error ?? { title: 'Import Failed', detail: 'Tracearr import failed.' }
			);
		}
		await abortableDelay(intervalMs, signal);
	}
}
