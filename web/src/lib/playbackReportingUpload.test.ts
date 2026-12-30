import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from './api/client';
import {
	cancelPlaybackReportingImportJob,
	deleteStagedPlaybackReportingUpload,
	pollPlaybackReportingImportJob,
	startPlaybackReportingImportJob,
	uploadPlaybackReportingInChunks,
	validatePlaybackReportingFile
} from './playbackReportingUpload';

describe('playbackReportingUpload', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('validates supported extensions, empty files, and max size', () => {
		expect(validatePlaybackReportingFile(new File([''], 'empty.db'))).toMatch(/empty/i);
		expect(validatePlaybackReportingFile(new File(['x'], 'bad.csv'))).toMatch(/Unsupported file type/i);
		expect(validatePlaybackReportingFile(new File(['x'], 'playback_reporting.db'))).toBeNull();
		expect(validatePlaybackReportingFile(new File(['x'], 'PlaybackReportingBackup.tsv'))).toBeNull();
		expect(validatePlaybackReportingFile(new File(['x'], 'backup.tsv.gz'))).toBeNull();
		expect(validatePlaybackReportingFile(new File(['12345'], 'big.tsv'), 4)).toMatch(/maximum upload size/i);
	});

	it('uploads identity chunks, finalizes with detected format, starts and polls job', async () => {
		const originalCompressionStream = globalThis.CompressionStream;
		Object.defineProperty(globalThis, 'CompressionStream', { value: undefined, configurable: true });
		try {
			vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/imports/playback-reporting/uploads') {
					return {
						data: {
							uploadId: 'up-1',
							maxChunkBytes: 4,
							maxUncompressedBytes: 1024,
							expiresAtMs: 999_999
						},
						response: new Response(null, { status: 201 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize') {
					return {
						data: {
							uploadId: 'up-1',
							ready: true,
							uncompressedBytes: 9,
							format: 'TSV'
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/run') {
					return {
						data: {
							jobId: 'job-1',
							uploadId: 'up-1',
							dryRun: true,
							status: 'RUNNING',
							progress: { phase: 'OPENING' },
							startedAtMs: 1_000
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

			const file = new File(['123456789'], 'backup.tsv');
			const staged = await uploadPlaybackReportingInChunks({ file });
			expect(staged.format).toBe('TSV');
			expect(staged.uploadedBytes).toBe(9);
			expect(globalThis.fetch).toHaveBeenCalledTimes(3);

			const job = await startPlaybackReportingImportJob({
				uploadId: 'up-1',
				dryRun: true,
				serverId: 'jf-1',
				sourceTimezone: 'America/New_York'
			});
			expect(job.jobId).toBe('job-1');

			vi.spyOn(api, 'GET').mockResolvedValue({
				data: {
					jobId: 'job-1',
					dryRun: true,
					status: 'COMPLETED',
					progress: { phase: 'DONE', rowsRead: 1, historyImported: 1 },
					report: {
						dryRun: true,
						serverId: 'jf-1',
						format: 'TSV',
						sourceTimezone: 'America/New_York',
						usersDiscovered: 1,
						usersUpserted: 0,
						historyRowsRead: 1,
						historyImported: 1,
						historySkippedDuplicate: 0,
						malformedRows: 0,
						warnings: []
					},
					startedAtMs: 1_000,
					finishedAtMs: 2_000
				},
				response: new Response(null, { status: 200 })
			} as never);

			const done = await pollPlaybackReportingImportJob({ jobId: 'job-1', intervalMs: 1 });
			expect(done.status).toBe('COMPLETED');

			const delSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);
			await cancelPlaybackReportingImportJob('job-1');
			await deleteStagedPlaybackReportingUpload('up-1');
			expect(delSpy).toHaveBeenCalledTimes(2);
		} finally {
			Object.defineProperty(globalThis, 'CompressionStream', {
				value: originalCompressionStream,
				configurable: true
			});
		}
	});
});
