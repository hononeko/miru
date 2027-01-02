import { api, unwrap } from './api/client';
import type {
	FinalizeStreamystatsUploadResponse,
	RunStreamystatsImportRequest,
	StreamystatsImportJobResponse,
	StreamystatsInspectResponse
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';
import {
	executeChunkedUpload,
	type ChunkedUploadEncoding,
	type ChunkedUploadPhase,
	type ChunkedUploadProgress
} from './chunkedUpload';

/** Largest uncompressed Streamystats backup accepted by default (1 GiB). */
export const STREAMYSTATS_IMPORT_MAX_BYTES = 1024 * 1024 * 1024;
export const STREAMYSTATS_ALLOWED_EXTENSIONS = ['.json', '.json.gz', '.gz'] as const;

export type StreamystatsUploadPhase = ChunkedUploadPhase;
export type StreamystatsUploadProgress = ChunkedUploadProgress;

export interface StagedStreamystatsUploadResult extends FinalizeStreamystatsUploadResponse {
	contentEncoding: ChunkedUploadEncoding;
	uploadedBytes: number;
}

export interface UploadStreamystatsInChunksOptions {
	file: File;
	onProgress?: (progress: StreamystatsUploadProgress) => void;
	signal?: AbortSignal;
}

export interface PollStreamystatsImportJobOptions {
	jobId: string;
	onProgress?: (job: StreamystatsImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

function formatUploadLimit(maxBytes: number): string {
	const gib = 1024 * 1024 * 1024;
	const mib = 1024 * 1024;
	if (maxBytes >= gib && maxBytes % gib === 0) {
		return `${maxBytes / gib} GiB`;
	}
	return `${Math.round(maxBytes / mib)} MiB`;
}

export function streamystatsImportTooLargeMessage(
	sizeBytes?: number,
	maxBytes: number = STREAMYSTATS_IMPORT_MAX_BYTES
): string {
	const limitLabel = formatUploadLimit(maxBytes);
	const received =
		sizeBytes !== undefined ? ` is ${(sizeBytes / (1024 * 1024)).toFixed(1)} MiB, which` : '';
	return `This Streamystats backup${received} exceeds the maximum upload size of ${limitLabel}. Compress the export with gzip (.json.gz) or import it directly via 'miru import streamystats --file'.`;
}

export function validateStreamystatsImportFile(
	file: File,
	maxBytes: number = STREAMYSTATS_IMPORT_MAX_BYTES
): string | null {
	if (file.size <= 0) {
		return 'Streamystats backup file must not be empty.';
	}
	const lowerName = file.name.trim().toLowerCase();
	if (!STREAMYSTATS_ALLOWED_EXTENSIONS.some((ext) => lowerName.endsWith(ext))) {
		return 'Unsupported file type. Select a Streamystats JSON backup (.json or .json.gz).';
	}
	if (file.size > maxBytes) {
		return streamystatsImportTooLargeMessage(file.size, maxBytes);
	}
	return null;
}

/** Best-effort deletes a staged Streamystats upload on the server, ignoring cleanup failures. */
export async function deleteStagedStreamystatsUpload(uploadId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/streamystats/uploads/{uploadId}', {
			params: { path: { uploadId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/**
 * Compresses (when supported and not already `.gz`) and uploads a Streamystats JSON backup in
 * bounded sequential chunks, deleting the staged upload if cancelled or failed.
 */
export async function uploadStreamystatsInChunks({
	file,
	onProgress,
	signal
}: UploadStreamystatsInChunksOptions): Promise<StagedStreamystatsUploadResult> {
	const result = await executeChunkedUpload({
		file,
		createSession: async (body, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/streamystats/uploads', {
					body,
					signal: reqSignal
				})
			),
		chunkUrl: (uploadId, chunkIndex) =>
			`/api/v1/admin/imports/streamystats/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		finalizeSession: async (uploadId, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize', {
					params: { path: { uploadId } },
					signal: reqSignal
				})
			),
		deleteSession: deleteStagedStreamystatsUpload,
		onProgress,
		signal
	});
	return {
		...result.finalized,
		contentEncoding: result.contentEncoding,
		uploadedBytes: result.uploadedBytes
	};
}

/** Stream-inspects a finalized Streamystats upload for counts, server match, and inferred plays. */
export async function inspectStreamystatsUpload(
	uploadId: string,
	signal?: AbortSignal
): Promise<StreamystatsInspectResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/streamystats/uploads/{uploadId}/inspect', {
			params: { path: { uploadId } },
			signal
		})
	);
}

/** Starts an async Streamystats import or dry-run job against a finalized staged upload. */
export async function startStreamystatsImportJob(options: {
	uploadId: string;
	body: RunStreamystatsImportRequest;
	signal?: AbortSignal;
}): Promise<StreamystatsImportJobResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/streamystats/uploads/{uploadId}/run', {
			params: { path: { uploadId: options.uploadId } },
			body: options.body,
			signal: options.signal
		})
	);
}

/** Best-effort cancels a running Streamystats import job or removes its snapshot on the server. */
export async function cancelStreamystatsImportJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/streamystats/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Polls `GET /api/v1/admin/imports/streamystats/jobs/{jobId}` until terminal state. */
export async function pollStreamystatsImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollStreamystatsImportJobOptions): Promise<StreamystatsImportJobResponse> {
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/streamystats/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Import Failed', detail: 'Streamystats import failed.' }
	});
}
