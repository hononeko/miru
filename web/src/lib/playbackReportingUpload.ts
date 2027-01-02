import { api, unwrap } from './api/client';
import type {
	FinalizePlaybackReportingUploadResponse,
	PlaybackReportingImportJobResponse,
	RunPlaybackReportingImportRequest
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';
import {
	executeChunkedUpload,
	type ChunkedUploadEncoding,
	type ChunkedUploadProgress
} from './chunkedUpload';

export const PLAYBACK_REPORTING_IMPORT_MAX_BYTES = 1024 * 1024 * 1024;
export const PLAYBACK_REPORTING_ALLOWED_EXTENSIONS = [
	'.db',
	'.sqlite',
	'.sqlite3',
	'.tsv',
	'.gz'
] as const;

export function validatePlaybackReportingFile(
	file: File,
	maxBytes: number = PLAYBACK_REPORTING_IMPORT_MAX_BYTES
): string | null {
	if (file.size <= 0) {
		return 'Playback Reporting file must not be empty.';
	}
	const lowerName = file.name.trim().toLowerCase();
	if (!PLAYBACK_REPORTING_ALLOWED_EXTENSIONS.some((ext) => lowerName.endsWith(ext))) {
		return 'Unsupported file type. Select a Playback Reporting SQLite database (.db, .sqlite, .sqlite3), TSV backup (.tsv), or gzip archive (.gz).';
	}
	if (file.size > maxBytes) {
		return `This file exceeds the maximum upload size of ${Math.round(maxBytes / (1024 * 1024))} MiB.`;
	}
	return null;
}

export interface StagedPlaybackReportingUploadResult extends FinalizePlaybackReportingUploadResponse {
	contentEncoding: ChunkedUploadEncoding;
	uploadedBytes: number;
}

export interface UploadPlaybackReportingOptions {
	file: File;
	onProgress?: (progress: ChunkedUploadProgress) => void;
	signal?: AbortSignal;
}

export interface PollPlaybackReportingJobOptions {
	jobId: string;
	onProgress?: (job: PlaybackReportingImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

export async function deleteStagedPlaybackReportingUpload(uploadId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/playback-reporting/uploads/{uploadId}', {
			params: { path: { uploadId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

export async function uploadPlaybackReportingInChunks({
	file,
	onProgress,
	signal
}: UploadPlaybackReportingOptions): Promise<StagedPlaybackReportingUploadResult> {
	const result = await executeChunkedUpload({
		file,
		createSession: async (body, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/playback-reporting/uploads', {
					body,
					signal: reqSignal
				})
			),
		chunkUrl: (uploadId, chunkIndex) =>
			`/api/v1/admin/imports/playback-reporting/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		finalizeSession: async (uploadId, reqSignal) =>
			unwrap(
				await api.POST('/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize', {
					params: { path: { uploadId } },
					signal: reqSignal
				})
			),
		deleteSession: deleteStagedPlaybackReportingUpload,
		onProgress,
		signal
	});
	return {
		...result.finalized,
		contentEncoding: result.contentEncoding,
		uploadedBytes: result.uploadedBytes
	};
}

export async function startPlaybackReportingImportJob(options: {
	uploadId: string;
	dryRun: boolean;
	serverId?: string | null;
	sourceTimezone: string;
	upgradeSparsePlays?: boolean;
	deduplicateExistingPlays?: boolean;
	signal?: AbortSignal;
}): Promise<PlaybackReportingImportJobResponse> {
	const body: RunPlaybackReportingImportRequest = {
		dryRun: options.dryRun,
		serverId: options.serverId ?? null,
		sourceTimezone: options.sourceTimezone.trim() || 'UTC',
		upgradeSparsePlays: options.upgradeSparsePlays ?? true,
		deduplicateExistingPlays: options.deduplicateExistingPlays ?? true
	};
	return unwrap(
		await api.POST('/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/run', {
			params: { path: { uploadId: options.uploadId } },
			body,
			signal: options.signal
		})
	);
}

export async function cancelPlaybackReportingImportJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/playback-reporting/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

export async function pollPlaybackReportingImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollPlaybackReportingJobOptions): Promise<PlaybackReportingImportJobResponse> {
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/playback-reporting/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Import Failed', detail: 'Playback Reporting import failed.' }
	});
}
