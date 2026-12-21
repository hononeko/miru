import { api, MiruApiError, unwrap } from './api/client';
import type {
	CreateTautulliUploadRequest,
	CreateTautulliUploadResponse,
	FinalizeTautulliUploadResponse,
	ProblemDetails,
	RunTautulliImportRequest,
	SparseNativePlayCountResponse,
	StartTautulliApiImportRequest,
	TautulliImportJobResponse,
	TautulliUploadChunkResponse,
	TautulliUploadEncoding
} from './api/types';

export type TautulliUploadPhase = 'compressing' | 'uploading' | 'finalizing';

export interface TautulliUploadProgress {
	phase: TautulliUploadPhase;
	uploadedBytes: number;
	totalBytes: number | null;
	percent: number | null;
	compressed: boolean;
}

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

const GZIP_MAGIC_BYTE_1 = 0x1f;
const GZIP_MAGIC_BYTE_2 = 0x8b;
const DEFAULT_MAX_TRANSIENT_POLL_RETRIES = 5;
const TRANSIENT_POLL_STATUSES = new Set([502, 503, 504]);

function isTransientPollError(err: unknown): boolean {
	if (err instanceof Error && err.name === 'AbortError') return false;
	if (err instanceof MiruApiError) return TRANSIENT_POLL_STATUSES.has(err.status);
	return true;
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

async function parseJsonOrThrow<T>(res: Response): Promise<T> {
	const payload = await res.json().catch(() => null);
	if (!res.ok) {
		const problem =
			payload && typeof payload === 'object' ? (payload as Partial<ProblemDetails>) : undefined;
		throw new MiruApiError(res.status, problem);
	}
	return payload as T;
}

/** Detects whether [file] already starts with the 2-byte gzip magic header (`0x1f 0x8b`). */
export async function isGzipFile(file: File): Promise<boolean> {
	if (file.size < 2) {
		return false;
	}
	const slice = file.slice(0, 2);
	const bytes = new Uint8Array(await slice.arrayBuffer());
	return bytes.length >= 2 && bytes[0] === GZIP_MAGIC_BYTE_1 && bytes[1] === GZIP_MAGIC_BYTE_2;
}

/** Best-effort deletes a staged upload on the server, ignoring cleanup failures. */
export async function deleteStagedTautulliUpload(uploadId: string): Promise<void> {
	try {
		await fetch(`/api/v1/admin/imports/tautulli/uploads/${encodeURIComponent(uploadId)}`, {
			method: 'DELETE',
			credentials: 'include'
		});
	} catch {
		// Best-effort cleanup
	}
}

async function putUploadChunk(
	uploadId: string,
	chunkIndex: number,
	body: Blob | Uint8Array<ArrayBuffer>,
	signal?: AbortSignal
): Promise<TautulliUploadChunkResponse> {
	const res = await fetch(
		`/api/v1/admin/imports/tautulli/uploads/${encodeURIComponent(uploadId)}/chunks/${chunkIndex}`,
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
	return parseJsonOrThrow<TautulliUploadChunkResponse>(res);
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
	throwIfAborted(signal);

	const alreadyGzipped = await isGzipFile(file);
	const canStreamCompress =
		!alreadyGzipped &&
		typeof CompressionStream !== 'undefined' &&
		typeof file.stream === 'function';

	const contentEncoding: TautulliUploadEncoding =
		alreadyGzipped || canStreamCompress ? 'gzip' : 'identity';

	const createBody: CreateTautulliUploadRequest = {
		fileName: file.name,
		contentEncoding,
		totalSizeBytes: alreadyGzipped ? null : file.size
	};

	const createRes = await fetch('/api/v1/admin/imports/tautulli/uploads', {
		method: 'POST',
		credentials: 'include',
		headers: {
			'Content-Type': 'application/json'
		},
		body: JSON.stringify(createBody),
		signal
	});
	const session = await parseJsonOrThrow<CreateTautulliUploadResponse>(createRes);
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
				const slice = file.slice(offset, end);
				await putUploadChunk(uploadId, chunkIndex, slice, signal);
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

		const finalizeRes = await fetch(
			`/api/v1/admin/imports/tautulli/uploads/${encodeURIComponent(uploadId)}/finalize`,
			{
				method: 'POST',
				credentials: 'include',
				signal
			}
		);
		const finalized = await parseJsonOrThrow<FinalizeTautulliUploadResponse>(finalizeRes);
		throwIfAborted(signal);
		return {
			...finalized,
			contentEncoding,
			uploadedBytes
		};
	} catch (err) {
		await deleteStagedTautulliUpload(uploadId);
		throw err;
	}
}

async function uploadCompressedStream(options: {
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

	const compression = new CompressionStream('gzip');
	const compressedStream = file
		.stream()
		.pipeThrough(countingStream as unknown as TransformStream<Uint8Array<ArrayBuffer>, Uint8Array<ArrayBuffer>>)
		.pipeThrough(compression as unknown as TransformStream<Uint8Array<ArrayBuffer>, Uint8Array<ArrayBuffer>>);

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
		await putUploadChunk(uploadId, chunkIndex, chunkBytes, signal);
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
	const res = await fetch(
		`/api/v1/admin/imports/tautulli/uploads/${encodeURIComponent(options.uploadId)}/run`,
		{
			method: 'POST',
			credentials: 'include',
			headers: {
				'Content-Type': 'application/json'
			},
			body: JSON.stringify(body),
			signal: options.signal
		}
	);
	return parseJsonOrThrow<TautulliImportJobResponse>(res);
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

/** Polls `GET /api/v1/admin/imports/tautulli/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollTautulliImportJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollTautulliImportJobOptions): Promise<TautulliImportJobResponse> {
	let consecutiveTransientErrors = 0;
	while (true) {
		throwIfAborted(signal);
		let job: TautulliImportJobResponse;
		try {
			const res = await fetch(`/api/v1/admin/imports/tautulli/jobs/${encodeURIComponent(jobId)}`, {
				method: 'GET',
				credentials: 'include',
				signal
			});
			job = await parseJsonOrThrow<TautulliImportJobResponse>(res);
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
		if (job.status === 'COMPLETED') {
			return job;
		}
		if (job.status === 'FAILED') {
			throw new MiruApiError(
				job.error?.status ?? 500,
				job.error ?? { title: 'Import Failed', detail: 'Tautulli import failed.' }
			);
		}
		await abortableDelay(intervalMs, signal);
	}
}
