import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from './api/client';
import {
	cancelTautulliImportJob,
	fetchServerSparseNativePlayCount,
	isGzipFile,
	pollTautulliImportJob,
	startTautulliApiImportJob,
	startTautulliImportJob,
	uploadTautulliInChunks,
	type TautulliUploadProgress
} from './tautulliUpload';

describe('isGzipFile', () => {
	it('detects 0x1f 0x8b gzip magic bytes and rejects non-gzip or tiny files', async () => {
		const gz = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'tautulli.db.gz');
		const sqlite = new File([new TextEncoder().encode('SQLite format 3\0')], 'tautulli.db');
		const tiny = new File([new Uint8Array([0x1f])], 'tiny.db');

		expect(await isGzipFile(gz)).toBe(true);
		expect(await isGzipFile(sqlite)).toBe(false);
		expect(await isGzipFile(tiny)).toBe(false);
	});
});

describe('uploadTautulliInChunks', () => {
	afterEach(() => {
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
	});

	it('splits identity upload into maxChunkBytes slices when CompressionStream is unavailable', async () => {
		vi.stubGlobal('CompressionStream', undefined);
		const bytes = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
		const file = new File([bytes], 'tautulli.db');
		const uploadedChunks: number[][] = [];
		const progressEvents: TautulliUploadProgress[] = [];

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (
			path: string,
			opts?: { body?: unknown; params?: { path?: { uploadId?: string } } }
		) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				expect(opts?.body).toEqual({
					fileName: 'tautulli.db',
					contentEncoding: 'identity',
					totalSizeBytes: 10
				});
				return {
					data: {
						uploadId: 'up-1',
						maxChunkBytes: 4,
						maxUncompressedBytes: 1024,
						expiresAtMs: 999999
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
				expect(opts?.params?.path?.uploadId).toBe('up-1');
				return {
					data: { uploadId: 'up-1', ready: true, uncompressedBytes: 10 },
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected api.POST: ${path}`);
		}) as never);

		const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
			if (url.startsWith('/api/v1/admin/imports/tautulli/uploads/up-1/chunks/') && init?.method === 'PUT') {
				expect(init.credentials).toBe('include');
				expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/octet-stream');
				const bodyBytes = new Uint8Array(await new Response(init.body).arrayBuffer());
				uploadedChunks.push(Array.from(bodyBytes));
				const idx = Number(url.split('/').pop());
				return new Response(
					JSON.stringify({ uploadId: 'up-1', chunkIndex: idx, receivedBytes: uploadedChunks.flat().length }),
					{ status: 200 }
				);
			}
			throw new Error(`Unexpected fetch: ${init?.method} ${url}`);
		});
		vi.stubGlobal('fetch', fetchMock);

		const result = await uploadTautulliInChunks({
			file,
			onProgress: (p) => progressEvents.push(p)
		});

		expect(postSpy).toHaveBeenCalledTimes(2);
		expect(result).toMatchObject({
			uploadId: 'up-1',
			ready: true,
			uncompressedBytes: 10,
			contentEncoding: 'identity',
			uploadedBytes: 10
		});
		expect(uploadedChunks).toEqual([
			[1, 2, 3, 4],
			[5, 6, 7, 8],
			[9, 10]
		]);
		expect(progressEvents.map((p) => p.phase)).toEqual([
			'uploading',
			'uploading',
			'uploading',
			'uploading',
			'finalizing'
		]);
		expect(progressEvents.at(-1)?.percent).toBe(100);
	});

	it('sends pre-gzipped files as gzip without re-compressing and omits uncompressed totalSizeBytes', async () => {
		const gzBytes = new Uint8Array([0x1f, 0x8b, 0x08, 0x00, 1, 2, 3]);
		const file = new File([gzBytes], 'tautulli.db.gz');
		let createPayload: unknown;

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: unknown }) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				createPayload = opts?.body;
				return {
					data: {
						uploadId: 'up-gz',
						maxChunkBytes: 1024,
						maxUncompressedBytes: 2048,
						expiresAtMs: 999999
					},
					response: new Response(null, { status: 201 })
				};
			}
			return {
				data: { uploadId: 'up-gz', ready: true, uncompressedBytes: 64 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		vi.stubGlobal(
			'fetch',
			vi.fn(async () =>
				new Response(JSON.stringify({ uploadId: 'up-gz', chunkIndex: 0, receivedBytes: 7 }), {
					status: 200
				})
			)
		);

		const result = await uploadTautulliInChunks({ file });
		expect(createPayload).toEqual({
			fileName: 'tautulli.db.gz',
			contentEncoding: 'gzip',
			totalSizeBytes: null
		});
		expect(result.contentEncoding).toBe('gzip');
		expect(result.uncompressedBytes).toBe(64);
	});

	it('streams through CompressionStream into fixed maxChunkBytes chunks when supported', async () => {
		class FakeCompressionStream {
			readable: ReadableStream<Uint8Array>;
			writable: WritableStream<Uint8Array>;
			constructor(format: string) {
				expect(format).toBe('gzip');
				const { readable, writable } = new TransformStream<Uint8Array, Uint8Array>({
					transform(chunk, controller) {
						// Emit 2 output chunks slightly larger than raw chunk to exercise splitting across chunk boundaries
						controller.enqueue(new Uint8Array([0x1f, 0x8b, ...chunk]));
					}
				});
				this.readable = readable;
				this.writable = writable;
			}
		}
		vi.stubGlobal('CompressionStream', FakeCompressionStream);

		const raw = new Uint8Array([10, 20, 30, 40, 50, 60]);
		const file = new File([raw], 'tautulli.db');
		const chunkSizes: number[] = [];
		const phases: string[] = [];

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: unknown }) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				expect(opts?.body).toEqual({
					fileName: 'tautulli.db',
					contentEncoding: 'gzip',
					totalSizeBytes: 6
				});
				return {
					data: {
						uploadId: 'up-stream',
						maxChunkBytes: 5,
						maxUncompressedBytes: 1024,
						expiresAtMs: 999999
					},
					response: new Response(null, { status: 201 })
				};
			}
			return {
				data: { uploadId: 'up-stream', ready: true, uncompressedBytes: 6 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		vi.stubGlobal(
			'fetch',
			vi.fn(async (_url: string, init?: RequestInit) => {
				const buf = new Uint8Array(await new Response(init?.body).arrayBuffer());
				chunkSizes.push(buf.byteLength);
				return new Response(
					JSON.stringify({ uploadId: 'up-stream', chunkIndex: 0, receivedBytes: buf.byteLength }),
					{ status: 200 }
				);
			})
		);

		const result = await uploadTautulliInChunks({
			file,
			onProgress: (p) => phases.push(p.phase)
		});
		expect(result.uploadedBytes).toBe(8);
		expect(chunkSizes).toEqual([5, 3]);
		expect(phases[0]).toBe('compressing');
		expect(phases).toContain('uploading');
		expect(phases.at(-1)).toBe('finalizing');
	});

	it('cleans up server staged upload via api.DELETE on AbortSignal cancellation or chunk failure', async () => {
		vi.stubGlobal('CompressionStream', undefined);
		const controller = new AbortController();
		const file = new File([new Uint8Array(12)], 'tautulli.db');

		vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				uploadId: 'up-abort',
				maxChunkBytes: 4,
				maxUncompressedBytes: 1024,
				expiresAtMs: 999999
			},
			response: new Response(null, { status: 201 })
		} as never);

		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				if (url.includes('/chunks/0')) {
					controller.abort();
					return new Response(JSON.stringify({ uploadId: 'up-abort', chunkIndex: 0, receivedBytes: 4 }), {
						status: 200
					});
				}
				throw new Error(`Unexpected chunk call: ${url}`);
			})
		);

		await expect(uploadTautulliInChunks({ file, signal: controller.signal })).rejects.toMatchObject({
			name: 'AbortError'
		});
		expect(deleteSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/uploads/{uploadId}',
			expect.objectContaining({ params: { path: { uploadId: 'up-abort' } } })
		);
	});
});

describe('pollTautulliImportJob', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('polls until COMPLETED and reports intermediate progress', async () => {
		let pollCount = 0;
		const observedPhases: string[] = [];
		vi.spyOn(api, 'GET').mockImplementation((async () => {
			pollCount += 1;
			if (pollCount === 1) {
				return {
					data: {
						jobId: 'job-1',
						uploadId: 'up-1',
						dryRun: true,
						status: 'RUNNING',
						progress: {
							phase: 'IMPORTING_HISTORY',
							rowsRead: 500,
							historyImported: 450,
							historySkippedDuplicate: 50,
							malformedRows: 0
						},
						startedAtMs: 100
					},
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: {
					jobId: 'job-1',
					uploadId: 'up-1',
					dryRun: true,
					status: 'COMPLETED',
					progress: {
						phase: 'DONE',
						rowsRead: 700,
						historyImported: 650,
						historySkippedDuplicate: 50,
						malformedRows: 0
					},
					report: {
						dryRun: true,
						serverId: 'srv-1',
						usersDiscovered: 2,
						usersUpserted: 0,
						historyRowsRead: 700,
						historyImported: 650,
						historySkippedDuplicate: 50,
						malformedRows: 0,
						warnings: []
					},
					startedAtMs: 100,
					finishedAtMs: 250
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const done = await pollTautulliImportJob({
			jobId: 'job-1',
			intervalMs: 1,
			onProgress: (job) => observedPhases.push(job.progress.phase)
		});
		expect(pollCount).toBe(2);
		expect(observedPhases).toEqual(['IMPORTING_HISTORY', 'DONE']);
		expect(done.report?.historyImported).toBe(650);
	});

	it('throws MiruApiError when job reaches FAILED status', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: {
				jobId: 'job-fail',
				uploadId: 'up-1',
				dryRun: false,
				status: 'FAILED',
				progress: {
					phase: 'OPENING',
					rowsRead: 0,
					historyImported: 0,
					historySkippedDuplicate: 0,
					malformedRows: 0
				},
				error: {
					type: 'https://miru.hononeko.app/errors/validation',
					title: 'Validation Error',
					status: 400,
					detail: 'Missing required Tautulli table(s): session_history'
				},
				startedAtMs: 100,
				finishedAtMs: 110
			},
			response: new Response(null, { status: 200 })
		} as never);

		const err = await pollTautulliImportJob({ jobId: 'job-fail', intervalMs: 1 }).catch((e: unknown) => e);
		expect(err).toBeInstanceOf(MiruApiError);
		expect(err).toMatchObject({
			status: 400,
			detail: 'Missing required Tautulli table(s): session_history'
		});
	});
});

describe('startTautulliImportJob & fetchServerSparseNativePlayCount', () => {
	afterEach(() => {
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
	});

	it('forwards upgradeSparsePlays and deduplicateExistingPlays in the run payload via api.POST', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				jobId: 'job-2',
				uploadId: 'up-2',
				dryRun: false,
				status: 'QUEUED',
				progress: {
					phase: 'QUEUED',
					rowsRead: 0,
					historyImported: 0,
					historySkippedDuplicate: 0,
					malformedRows: 0
				},
				startedAtMs: 100
			},
			response: new Response(null, { status: 202 })
		} as never);

		await startTautulliImportJob({
			uploadId: 'up-2',
			dryRun: false,
			serverId: 'srv-plex-1',
			upgradeSparsePlays: false,
			deduplicateExistingPlays: true
		});

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/uploads/{uploadId}/run',
			expect.objectContaining({
				params: { path: { uploadId: 'up-2' } },
				body: {
					dryRun: false,
					serverId: 'srv-plex-1',
					upgradeSparsePlays: false,
					deduplicateExistingPlays: true
				}
			})
		);
	});

	it('fetches sparse native play count for a target server', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: { serverId: 'srv-plex-1', sparseNativePlayCount: 42 },
			response: new Response(null, { status: 200 })
		} as never);

		const res = await fetchServerSparseNativePlayCount('srv-plex-1');
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/servers/{serverRef}/sparse-count',
			expect.objectContaining({ params: { path: { serverRef: 'srv-plex-1' } } })
		);
		expect(res).toEqual({ serverId: 'srv-plex-1', sparseNativePlayCount: 42 });
	});

	it('starts and cancels a live Tautulli HTTP API import job', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				jobId: 'job-api-1',
				dryRun: true,
				status: 'RUNNING',
				progress: {
					phase: 'CONNECTING',
					rowsRead: 0,
					historyImported: 0,
					historySkippedDuplicate: 0,
					malformedRows: 0
				},
				startedAtMs: 1_000
			},
			response: new Response(null, { status: 202 })
		} as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		const started = await startTautulliApiImportJob({
			baseUrl: 'http://tautulli:8181',
			apiKey: 'secret-key',
			dryRun: true,
			serverId: 'srv-plex-1'
		});
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/api/jobs',
			expect.objectContaining({
				body: {
					baseUrl: 'http://tautulli:8181',
					apiKey: 'secret-key',
					dryRun: true,
					serverId: 'srv-plex-1'
				}
			})
		);
		expect(started.jobId).toBe('job-api-1');

		await cancelTautulliImportJob('job-api-1');
		expect(deleteSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/jobs/{jobId}',
			expect.objectContaining({ params: { path: { jobId: 'job-api-1' } } })
		);
	});
});
