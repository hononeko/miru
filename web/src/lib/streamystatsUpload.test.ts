import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import {
	inspectStreamystatsUpload,
	pollStreamystatsImportJob,
	startStreamystatsImportJob,
	STREAMYSTATS_IMPORT_MAX_BYTES,
	uploadStreamystatsInChunks,
	validateStreamystatsImportFile
} from './streamystatsUpload';

describe('streamystatsUpload', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('validates extension, non-empty size, and maximum upload size', () => {
		expect(validateStreamystatsImportFile(new File([], 'backup.json'))).toContain('empty');
		expect(validateStreamystatsImportFile(new File(['{}'], 'tautulli.db'))).toContain('Unsupported');
		expect(validateStreamystatsImportFile(new File(['{}'], 'streamystats-backup.json'))).toBeNull();
		expect(validateStreamystatsImportFile(new File(['{}'], 'streamystats-backup.json.gz'))).toBeNull();
		expect(
			validateStreamystatsImportFile(
				{ name: 'huge.json', size: STREAMYSTATS_IMPORT_MAX_BYTES + 1 } as File
			)
		).toContain('exceeds');
	});

	it('uploads gzip-encoded file in chunks, inspects, starts, and polls job', async () => {
		const gzMagicBytes = new Uint8Array([0x1f, 0x8b, 0x08, 0x00]);
		const file = new File([gzMagicBytes], 'streamystats-backup.json.gz');

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/streamystats/uploads') {
				return {
					data: {
						uploadId: 'up-1',
						maxChunkBytes: 1024,
						maxUncompressedBytes: 100_000,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-1', ready: true, uncompressedBytes: 120 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/inspect') {
				return {
					data: {
						exportInfo: { version: '2.11.0' },
						server: { id: 'ss-1', name: 'JF', jellyfinSystemId: 'SYS1' },
						totalSessionsScanned: 5,
						inferredPlayCount: 2,
						retiredMergedUsersCount: 1,
						miruServers: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/run') {
				return {
					data: {
						jobId: 'job-1',
						uploadId: 'up-1',
						dryRun: true,
						status: 'RUNNING',
						progress: { phase: 'OPENING' },
						startedAtMs: 1000
					},
					response: new Response(null, { status: 202 })
				};
			}
			throw new Error(`Unexpected POST ${path}`);
		}) as never);

		vi.spyOn(globalThis, 'fetch').mockResolvedValue(
			new Response(JSON.stringify({ uploadId: 'up-1', chunkIndex: 0, receivedBytes: 4 }), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: {
				jobId: 'job-1',
				uploadId: 'up-1',
				dryRun: true,
				status: 'COMPLETED',
				progress: { phase: 'DONE', rowsRead: 5, historyImported: 3 },
				report: {
					dryRun: true,
					serverId: 'jf-1',
					usersDiscovered: 1,
					usersUpserted: 0,
					historyRowsRead: 5,
					historyImported: 3,
					historySkippedDuplicate: 0,
					inferredPlaysSkipped: 2,
					malformedRows: 0
				},
				startedAtMs: 1000,
				finishedAtMs: 2000
			},
			response: new Response(null, { status: 200 })
		} as never);

		const staged = await uploadStreamystatsInChunks({ file });
		expect(staged.uploadId).toBe('up-1');
		expect(staged.contentEncoding).toBe('gzip');

		const inspected = await inspectStreamystatsUpload(staged.uploadId);
		expect(inspected.inferredPlayCount).toBe(2);

		const started = await startStreamystatsImportJob({
			uploadId: staged.uploadId,
			body: {
				dryRun: true,
				includeInferred: false,
				upgradeSparsePlays: true,
				deduplicateExistingPlays: true
			}
		});
		const done = await pollStreamystatsImportJob({ jobId: started.jobId, intervalMs: 1 });
		expect(done.status).toBe('COMPLETED');
		expect(done.report?.inferredPlaysSkipped).toBe(2);
		expect(postSpy).toHaveBeenCalled();
	});

	it('deletes staged upload when finalize fails', async () => {
		const gzMagicBytes = new Uint8Array([0x1f, 0x8b, 0x08, 0x00]);
		const file = new File([gzMagicBytes], 'bad.json.gz');

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/streamystats/uploads') {
				return {
					data: { uploadId: 'up-fail', maxChunkBytes: 1024, maxUncompressedBytes: 100_000, expiresAtMs: 1 },
					response: new Response(null, { status: 201 })
				};
			}
			return {
				error: { title: 'Bad Request', detail: 'Invalid JSON' },
				response: new Response(null, { status: 400 })
			};
		}) as never);
		const delSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);
		vi.spyOn(globalThis, 'fetch').mockResolvedValue(
			new Response(JSON.stringify({ uploadId: 'up-fail', chunkIndex: 0, receivedBytes: 4 }), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);

		await expect(uploadStreamystatsInChunks({ file })).rejects.toThrow('Invalid JSON');
		expect(delSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/streamystats/uploads/{uploadId}',
			{ params: { path: { uploadId: 'up-fail' } } }
		);
	});
});
