import { api, unwrap } from './api/client';
import type {
	FinalizeTautulliUploadResponse,
	RunTautulliImportRequest,
	SparseNativePlayCountResponse,
	StartTautulliApiImportRequest,
	TautulliImportJobResponse,
	TautulliUploadEncoding
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';
import {
	executeChunkedUpload,
	isGzipFile,
	type ChunkedUploadPhase,
	type ChunkedUploadProgress
} from './chunkedUpload';

export type TautulliUploadPhase = ChunkedUploadPhase;
export type TautulliUploadProgress = ChunkedUploadProgress;

export interface StagedTautulliUploadResult extends FinalizeTautulliUploadResponse {
	contentEncoding: TautulliUploadEncoding;
	uploadedBytes: number;
}

export interface UploadTautulliInChunksOptions {
	file: File;
	onProgress?: (progress: TautulliUploadProgress) => void;
	signal?: AbortSignal;
}

export interface PollTautulliImportJobOptions {
	jobId: string;
	onProgress?: (job: TautulliImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

export { isGzipFile };

/** Best-effort deletes a staged upload on the server, ignoring cleanup failures. */
export async function deleteStagedTautulliUpload(uploadId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/tautulli/uploads/{uploadId}', {
			params: { path: { uploadId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/**
 * Compresses (when supported and not already `.gz`) and uploads [file] in sequential bounded chunks,
 * cleaning up the server-side staged upload if cancelled or failed.
 */
export async function uploadTautulliInChunks({
	file,
	onProgress,
	signal
}: UploadTautulliInChunksOptions): Promise<StagedTautulliUploadResult> {
	const result = await executeChunkedUpload({
		file,
		createSession: async (body, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/tautulli/uploads', {
					body,
					signal: reqSignal
				})
			),
		chunkUrl: (uploadId, chunkIndex) =>
			`/api/v1/admin/imports/tautulli/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		finalizeSession: async (uploadId, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize', {
					params: { path: { uploadId } },
					signal: reqSignal
				})
			),
		deleteSession: deleteStagedTautulliUpload,
		onProgress,
		signal
	});
	return {
		...result.finalized,
		contentEncoding: result.contentEncoding,
		uploadedBytes: result.uploadedBytes
	};
}

/** Fetches the lazy per-server count of sparse native plays eligible for rich upgrade. */
export async function fetchServerSparseNativePlayCount(
	serverRef: string,
	signal?: AbortSignal
): Promise<SparseNativePlayCountResponse> {
	return unwrap(
		await api.GET('/api/v1/admin/imports/servers/{serverRef}/sparse-count', {
			params: { path: { serverRef } },
			signal
		})
	);
}

/** Starts an async import job on a finalized staged upload. */
export async function startTautulliImportJob(options: {
	uploadId: string;
	dryRun: boolean;
	serverId?: string | null;
	upgradeSparsePlays?: boolean;
	deduplicateExistingPlays?: boolean;
	signal?: AbortSignal;
}): Promise<TautulliImportJobResponse> {
	const body: RunTautulliImportRequest = {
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
		await api.POST('/api/v1/admin/imports/tautulli/uploads/{uploadId}/run', {
			params: { path: { uploadId: options.uploadId } },
			body,
			signal: options.signal
		})
	);
}

/** Starts an async import job directly against a live Tautulli HTTP API v2 instance. */
export async function startTautulliApiImportJob(
	body: StartTautulliApiImportRequest,
	signal?: AbortSignal
): Promise<TautulliImportJobResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/tautulli/api/jobs', {
			body,
			signal
		})
	);
}

/** Best-effort cancels a running Tautulli import job or removes its snapshot on the server. */
export async function cancelTautulliImportJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/tautulli/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Polls `GET /api/v1/admin/imports/tautulli/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollTautulliImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollTautulliImportJobOptions): Promise<TautulliImportJobResponse> {
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/tautulli/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Import Failed', detail: 'Tautulli import failed.' }
	});
}
