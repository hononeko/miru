import { api, unwrap } from './api/client';
import type {
	FinalizeJellystatUploadResponse,
	JellystatImportJobResponse,
	JellystatUploadEncoding,
	RunJellystatImportRequest
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';
import {
	executeChunkedUpload,
	type ChunkedUploadPhase,
	type ChunkedUploadProgress
} from './chunkedUpload';

export type JellystatUploadPhase = ChunkedUploadPhase;
export type JellystatUploadProgress = ChunkedUploadProgress;

export interface StagedJellystatUploadResult extends FinalizeJellystatUploadResponse {
	contentEncoding: JellystatUploadEncoding;
	uploadedBytes: number;
}

export interface UploadJellystatInChunksOptions {
	file: File;
	onProgress?: (progress: JellystatUploadProgress) => void;
	signal?: AbortSignal;
}

export interface PollJellystatImportJobOptions {
	jobId: string;
	onProgress?: (job: JellystatImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

/** Best-effort deletes a staged Jellystat upload on the server, ignoring cleanup failures. */
export async function deleteStagedJellystatUpload(uploadId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/jellystat/uploads/{uploadId}', {
			params: { path: { uploadId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/**
 * Compresses (when supported and not already `.gz`) and uploads a Jellystat backup in sequential
 * bounded chunks, deleting the staged upload if cancelled or failed.
 */
export async function uploadJellystatInChunks({
	file,
	onProgress,
	signal
}: UploadJellystatInChunksOptions): Promise<StagedJellystatUploadResult> {
	const result = await executeChunkedUpload({
		file,
		createSession: async (body, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/jellystat/uploads', {
					body,
					signal: reqSignal
				})
			),
		chunkUrl: (uploadId, chunkIndex) =>
			`/api/v1/admin/imports/jellystat/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		finalizeSession: async (uploadId, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/jellystat/uploads/{uploadId}/finalize', {
					params: { path: { uploadId } },
					signal: reqSignal
				})
			),
		deleteSession: deleteStagedJellystatUpload,
		onProgress,
		signal
	});
	return {
		...result.finalized,
		contentEncoding: result.contentEncoding,
		uploadedBytes: result.uploadedBytes
	};
}

/** Starts an async Jellystat import job on a finalized staged upload. */
export async function startJellystatImportJob(options: {
	uploadId: string;
	dryRun: boolean;
	serverId?: string | null;
	upgradeSparsePlays?: boolean;
	deduplicateExistingPlays?: boolean;
	signal?: AbortSignal;
}): Promise<JellystatImportJobResponse> {
	const body: RunJellystatImportRequest = {
		dryRun: options.dryRun,
		serverId: options.serverId ?? null,
		...(options.upgradeSparsePlays !== undefined
			? { upgradeSparsePlays: options.upgradeSparsePlays }
			: {}),
		...(options.deduplicateExistingPlays !== undefined
			? { deduplicateExistingPlays: options.deduplicateExistingPlays }
			: {})
	};
	return unwrap(
		await api.POST('/api/v1/admin/imports/jellystat/uploads/{uploadId}/run', {
			params: { path: { uploadId: options.uploadId } },
			body,
			signal: options.signal
		})
	);
}

/** Best-effort cancels a running Jellystat import job or removes its snapshot on the server. */
export async function cancelJellystatImportJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/jellystat/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Polls `GET /api/v1/admin/imports/jellystat/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollJellystatImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollJellystatImportJobOptions): Promise<JellystatImportJobResponse> {
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/jellystat/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Import Failed', detail: 'Jellystat import failed.' }
	});
}
