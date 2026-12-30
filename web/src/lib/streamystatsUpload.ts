import { api, MiruApiError, unwrap } from './api/client';
import type {
	CreateStreamystatsUploadRequest,
	FinalizeStreamystatsUploadResponse,
	ProblemDetails,
	RunStreamystatsImportRequest,
	StreamystatsImportJobResponse,
	StreamystatsInspectResponse,
	StreamystatsUploadChunkResponse,
	TautulliUploadEncoding
} from './api/types';
import {
	DEFAULT_MAX_TRANSIENT_POLL_RETRIES,
	pollAsyncJob,
	throwIfAborted
} from './asyncJobPoller';
import { isGzipFile } from './tautulliUpload';

/** Largest uncompressed Streamystats backup accepted by default (1 GiB). */
export const STREAMYSTATS_IMPORT_MAX_BYTES = 1024 * 1024 * 1024;
export const STREAMYSTATS_ALLOWED_EXTENSIONS = ['.json', '.json.gz', '.gz'] as const;

export type StreamystatsUploadPhase = 'compressing' | 'uploading' | 'finalizing';

export interface StreamystatsUploadProgress {
	phase: StreamystatsUploadPhase;
	uploadedBytes: number;
	totalBytes: number | null;
	percent: number | null;
	compressed: boolean;
}

export interface StagedStreamystatsUploadResult extends FinalizeStreamystatsUploadResponse {
	contentEncoding: TautulliUploadEncoding;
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

async function parseJsonOrThrow<T>(res: Response): Promise<T> {
	const payload = await res.json().catch(() => null);
	if (!res.ok) {
		const problem =
			payload && typeof payload === 'object' ? (payload as Partial<ProblemDetails>) : undefined;
		throw new MiruApiError(res.status, problem);
	}
	return payload as T;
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

async function putStreamystatsChunk(
	uploadId: string,
	chunkIndex: number,
	body: Blob | Uint8Array<ArrayBuffer>,
	signal?: AbortSignal
): Promise<StreamystatsUploadChunkResponse> {
	const res = await fetch(
		`/api/v1/admin/imports/streamystats/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
		{
			method: 'PUT',
			credentials: 'include',
			headers: { 'Content-Type': 'application/octet-stream' },
			body,
			signal
		}
	);
	return parseJsonOrThrow<StreamystatsUploadChunkResponse>(res);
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
	throwIfAborted(signal);

	const alreadyGzipped = await isGzipFile(file);
	const canStreamCompress =
		!alreadyGzipped &&
		typeof CompressionStream !== 'undefined' &&
		typeof file.stream === 'function';

	const contentEncoding: TautulliUploadEncoding =
		alreadyGzipped || canStreamCompress ? 'gzip' : 'identity';

	const createBody: CreateStreamystatsUploadRequest = {
		fileName: file.name,
		contentEncoding,
		totalSizeBytes: alreadyGzipped ? null : file.size
	};

	const session = unwrap(
		await api.POST('/api/v1/admin/imports/streamystats/uploads', {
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
			uploadedBytes = await uploadCompressedStream({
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
				await putStreamystatsChunk(uploadId, chunkIndex, file.slice(offset, end), signal);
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
			await api.POST('/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize', {
				params: { path: { uploadId } },
				signal
			})
		);
		throwIfAborted(signal);
		return { ...finalized, contentEncoding, uploadedBytes };
	} catch (err) {
		await deleteStagedStreamystatsUpload(uploadId);
		throw err;
	}
}

async function uploadCompressedStream(options: {
	file: File;
	uploadId: string;
	maxChunkBytes: number;
	onProgress?: (progress: StreamystatsUploadProgress) => void;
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

	const compression = new CompressionStream('gzip');
	const compressedStream = file
		.stream()
		.pipeThrough(
			countingStream as unknown as TransformStream<Uint8Array<ArrayBuffer>, Uint8Array<ArrayBuffer>>
		)
		.pipeThrough(
			compression as unknown as TransformStream<Uint8Array<ArrayBuffer>, Uint8Array<ArrayBuffer>>
		);

	const reader = compressedStream.getReader();
	const pending: Uint8Array[] = [];
	let pendingBytes = 0;

	const drainExactChunk = (size: number): Uint8Array<ArrayBuffer> => {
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
		await putStreamystatsChunk(uploadId, chunkIndex, chunkBytes, signal);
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
					await sendChunk(drainExactChunk(maxChunkBytes));
				}
			}
		}
		if (pendingBytes > 0) {
			await sendChunk(drainExactChunk(pendingBytes));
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
