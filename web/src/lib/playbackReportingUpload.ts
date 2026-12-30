import { api, MiruApiError, unwrap } from './api/client';
import type {
	CreatePlaybackReportingUploadRequest,
	FinalizePlaybackReportingUploadResponse,
	PlaybackReportingImportJobResponse,
	PlaybackReportingUploadChunkResponse,
	ProblemDetails,
	RunPlaybackReportingImportRequest,
	TautulliUploadEncoding
} from './api/types';
import {
	DEFAULT_MAX_TRANSIENT_POLL_RETRIES,
	pollAsyncJob,
	throwIfAborted
} from './asyncJobPoller';
import { isGzipFile, type TautulliUploadProgress } from './tautulliUpload';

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
	contentEncoding: TautulliUploadEncoding;
	uploadedBytes: number;
}

export interface UploadPlaybackReportingOptions {
	file: File;
	onProgress?: (progress: TautulliUploadProgress) => void;
	signal?: AbortSignal;
}

export interface PollPlaybackReportingJobOptions {
	jobId: string;
	onProgress?: (job: PlaybackReportingImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

async function parseJsonOrThrow<T>(res: Response): Promise<T> {
	const payload = await res.json().catch(() => null);
	if (!res.ok) {
		const problem =
			payload && typeof payload === 'object' ? (payload as Partial<ProblemDetails>) : undefined;
		throw new MiruApiError(res.status, problem);
	}
	return payload as T;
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

async function putChunk(
	uploadId: string,
	chunkIndex: number,
	body: Blob | Uint8Array<ArrayBuffer>,
	signal?: AbortSignal
): Promise<PlaybackReportingUploadChunkResponse> {
	const res = await fetch(
		`/api/v1/admin/imports/playback-reporting/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		{
			method: 'PUT',
			credentials: 'include',
			headers: {
				'Content-Type': 'application/octet-stream'
			},
			body,
			signal
		}
	);
	return parseJsonOrThrow<PlaybackReportingUploadChunkResponse>(res);
}

export async function uploadPlaybackReportingInChunks({
	file,
	onProgress,
	signal
}: UploadPlaybackReportingOptions): Promise<StagedPlaybackReportingUploadResult> {
	throwIfAborted(signal);

	const alreadyGzipped = await isGzipFile(file);
	const canStreamCompress =
		!alreadyGzipped &&
		typeof CompressionStream !== 'undefined' &&
		typeof file.stream === 'function';
	const contentEncoding: TautulliUploadEncoding =
		alreadyGzipped || canStreamCompress ? 'gzip' : 'identity';

	const createBody: CreatePlaybackReportingUploadRequest = {
		fileName: file.name,
		contentEncoding,
		totalSizeBytes: alreadyGzipped ? null : file.size
	};

	const session = unwrap(
		await api.POST('/api/v1/admin/imports/playback-reporting/uploads', {
			body: createBody,
			signal
		})
	);
	const { uploadId, maxChunkBytes } = session;
	let uploadedBytes = 0;

	try {
		if (canStreamCompress) {
			onProgress?.({
				phase: 'compressing',
				uploadedBytes: 0,
				totalBytes: file.size,
				percent: 0,
				compressed: true
			});
			uploadedBytes = await uploadCompressedChunks({
				file,
				uploadId,
				maxChunkBytes,
				onProgress,
				signal
			});
		} else {
			onProgress?.({
				phase: 'uploading',
				uploadedBytes: 0,
				totalBytes: file.size,
				percent: 0,
				compressed: alreadyGzipped
			});
			let chunkIndex = 0;
			for (let offset = 0; offset < file.size; offset += maxChunkBytes) {
				throwIfAborted(signal);
				const end = Math.min(offset + maxChunkBytes, file.size);
				await putChunk(uploadId, chunkIndex, file.slice(offset, end), signal);
				chunkIndex += 1;
				uploadedBytes = end;
				const percent =
					file.size > 0 ? Math.min(100, Math.round((uploadedBytes / file.size) * 100)) : 100;
				onProgress?.({
					phase: 'uploading',
					uploadedBytes,
					totalBytes: file.size,
					percent,
					compressed: alreadyGzipped
				});
			}
		}

		throwIfAborted(signal);
		onProgress?.({
			phase: 'finalizing',
			uploadedBytes,
			totalBytes: canStreamCompress ? null : file.size,
			percent: 100,
			compressed: contentEncoding === 'gzip'
		});

		const finalized = unwrap(
			await api.POST('/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize', {
				params: { path: { uploadId } },
				signal
			})
		);
		throwIfAborted(signal);
		return {
			...finalized,
			contentEncoding,
			uploadedBytes
		};
	} catch (err) {
		await deleteStagedPlaybackReportingUpload(uploadId);
		throw err;
	}
}

async function uploadCompressedChunks(options: {
	file: File;
	uploadId: string;
	maxChunkBytes: number;
	onProgress?: (progress: TautulliUploadProgress) => void;
	signal?: AbortSignal;
}): Promise<number> {
	const { file, uploadId, maxChunkBytes, onProgress, signal } = options;
	let rawBytesRead = 0;
	let uploadedBytes = 0;
	let chunkIndex = 0;

	const countingStream = new TransformStream<Uint8Array, Uint8Array>({
		transform(chunk, controller) {
			rawBytesRead += chunk.byteLength;
			controller.enqueue(chunk);
		}
	});
	const compressedStream = file
		.stream()
		.pipeThrough(
			countingStream as unknown as TransformStream<Uint8Array<ArrayBuffer>, Uint8Array<ArrayBuffer>>
		)
		.pipeThrough(
			new CompressionStream('gzip') as unknown as TransformStream<
				Uint8Array<ArrayBuffer>,
				Uint8Array<ArrayBuffer>
			>
		);

	const reader = compressedStream.getReader();
	const pending: Uint8Array[] = [];
	let pendingBytes = 0;

	const drainChunk = (size: number): Uint8Array<ArrayBuffer> => {
		const out = new Uint8Array(size);
		let written = 0;
		while (written < size && pending.length > 0) {
			const head = pending[0];
			const needed = size - written;
			if (head.byteLength <= needed) {
				out.set(head, written);
				written += head.byteLength;
				pending.shift();
			} else {
				out.set(head.subarray(0, needed), written);
				written += needed;
				pending[0] = head.subarray(needed);
			}
		}
		pendingBytes -= size;
		return out;
	};

	const sendChunk = async (chunkBytes: Uint8Array<ArrayBuffer>) => {
		throwIfAborted(signal);
		await putChunk(uploadId, chunkIndex, chunkBytes, signal);
		chunkIndex += 1;
		uploadedBytes += chunkBytes.byteLength;
		const percent =
			file.size > 0 ? Math.min(99, Math.round((rawBytesRead / file.size) * 100)) : null;
		onProgress?.({
			phase: 'uploading',
			uploadedBytes,
			totalBytes: null,
			percent,
			compressed: true
		});
	};

	const onAbort = () => {
		void reader.cancel().catch(() => {});
	};
	signal?.addEventListener('abort', onAbort, { once: true });

	try {
		while (true) {
			throwIfAborted(signal);
			const { done, value } = await reader.read();
			throwIfAborted(signal);
			if (done) break;
			if (value && value.byteLength > 0) {
				pending.push(value);
				pendingBytes += value.byteLength;
				while (pendingBytes >= maxChunkBytes) {
					await sendChunk(drainChunk(maxChunkBytes));
				}
			}
		}
		if (pendingBytes > 0) {
			await sendChunk(drainChunk(pendingBytes));
		}
		return uploadedBytes;
	} catch (err) {
		await reader.cancel().catch(() => {});
		throw err;
	} finally {
		signal?.removeEventListener('abort', onAbort);
		reader.releaseLock();
	}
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
