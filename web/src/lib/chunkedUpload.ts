import { MiruApiError } from './api/client';
import type { ProblemDetails } from './api/types';
import { throwIfAborted } from './asyncJobPoller';

export type ChunkedUploadPhase = 'compressing' | 'uploading' | 'finalizing';
export type ChunkedUploadEncoding = 'identity' | 'gzip';

export interface ChunkedUploadProgress {
	phase: ChunkedUploadPhase;
	uploadedBytes: number;
	totalBytes: number | null;
	percent: number | null;
	compressed: boolean;
}

export interface ChunkedUploadSession {
	uploadId: string;
	maxChunkBytes: number;
}

export interface ChunkedUploadResult<TFinalize> {
	finalized: TFinalize;
	contentEncoding: ChunkedUploadEncoding;
	uploadedBytes: number;
}

export interface ExecuteChunkedUploadOptions<TFinalize> {
	file: File;
	createSession: (
		body: { fileName: string; contentEncoding: ChunkedUploadEncoding; totalSizeBytes: number | null },
		signal?: AbortSignal
	) => Promise<ChunkedUploadSession>;
	chunkUrl: (uploadId: string, chunkIndex: number) => string;
	finalizeSession: (uploadId: string, signal?: AbortSignal) => Promise<TFinalize>;
	deleteSession: (uploadId: string) => Promise<void>;
	onProgress?: (progress: ChunkedUploadProgress) => void;
	signal?: AbortSignal;
}

const GZIP_MAGIC_BYTE_1 = 0x1f;
const GZIP_MAGIC_BYTE_2 = 0x8b;

async function parseJsonOrThrow<T>(res: Response, signal?: AbortSignal): Promise<T> {
	const payload = await res.json().catch(() => {
		throwIfAborted(signal);
		return null;
	});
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

async function putChunk(
	url: string,
	body: Blob | Uint8Array<ArrayBuffer>,
	signal?: AbortSignal
): Promise<void> {
	const res = await fetch(url, {
		method: 'PUT',
		credentials: 'include',
		headers: {
			'Content-Type': 'application/octet-stream'
		},
		body,
		signal
	});
	await parseJsonOrThrow<unknown>(res, signal);
}

/**
 * Compresses (when supported and not already gzipped) and uploads [file] in sequential bounded
 * chunks, deleting the server-side staged upload if cancelled or failed.
 */
export async function executeChunkedUpload<TFinalize>({
	file,
	createSession,
	chunkUrl,
	finalizeSession,
	deleteSession,
	onProgress,
	signal
}: ExecuteChunkedUploadOptions<TFinalize>): Promise<ChunkedUploadResult<TFinalize>> {
	throwIfAborted(signal);

	const alreadyGzipped = await isGzipFile(file);
	const canStreamCompress =
		!alreadyGzipped &&
		typeof CompressionStream !== 'undefined' &&
		typeof file.stream === 'function';

	const contentEncoding: ChunkedUploadEncoding =
		alreadyGzipped || canStreamCompress ? 'gzip' : 'identity';

	const session = await createSession(
		{
			fileName: file.name,
			contentEncoding,
			totalSizeBytes: alreadyGzipped ? null : file.size
		},
		signal
	);
	const { uploadId, maxChunkBytes } = session;

	let uploadedBytes = 0;

	try {
		throwIfAborted(signal);
		if (!Number.isFinite(maxChunkBytes) || maxChunkBytes <= 0) {
			throw new Error('Server returned an invalid chunk size.');
		}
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
				chunkUrl,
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
				await putChunk(chunkUrl(uploadId, chunkIndex), slice, signal);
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

		const finalized = await finalizeSession(uploadId, signal);
		throwIfAborted(signal);
		return {
			finalized,
			contentEncoding,
			uploadedBytes
		};
	} catch (err) {
		await deleteSession(uploadId).catch(() => {});
		throw err;
	}
}

async function uploadCompressedStream(options: {
	file: File;
	uploadId: string;
	maxChunkBytes: number;
	chunkUrl: (uploadId: string, chunkIndex: number) => string;
	onProgress?: (progress: ChunkedUploadProgress) => void;
	signal?: AbortSignal;
}): Promise<number> {
	const { file, uploadId, maxChunkBytes, chunkUrl, onProgress, signal } = options;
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
		await putChunk(chunkUrl(uploadId, chunkIndex), chunkBytes, signal);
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
