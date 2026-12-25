import { api, unwrap } from './api/client';
import type {
	InspectTracearrRequest,
	InspectTracearrResponse,
	StartTracearrImportRequest,
	TracearrImportJobResponse
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';

export interface PollTracearrImportJobOptions {
	jobId: string;
	onProgress?: (job: TracearrImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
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
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollTracearrImportJobOptions): Promise<TracearrImportJobResponse> {
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/tracearr/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Import Failed', detail: 'Tracearr import failed.' }
	});
}
