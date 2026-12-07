import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from './api/client';
import {
	cancelTracearrImportJob,
	inspectTracearrInstance,
	pollTracearrImportJob,
	startTracearrImportJob
} from './tracearrImport';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

describe('tracearrImport helpers', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('inspects, starts, polls to completion, and cancels jobs', async () => {
		const baseProgress = {
			phase: 'CONNECTING' as const,
			serversCompleted: 0,
			serversTotal: 1,
			currentServerName: null,
			rowsRead: 0,
			historyImported: 0,
			historySkippedDuplicate: 0,
			historySkippedUnsupportedMedia: 0,
			historySkippedActive: 0,
			malformedRows: 0,
			rateLimitWaitMs: 0
		};

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tracearr/inspect') {
				return okResult({
					tracearrVersion: '2.5.0',
					servers: [],
					miruServers: []
				});
			}
			return okResult(
				{
					jobId: 'job-1',
					dryRun: true,
					status: 'RUNNING',
					progress: baseProgress,
					startedAtMs: 1000
				},
				202
			);
		}) as never);

		let pollCall = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async () => {
			pollCall++;
			if (pollCall === 1) {
				return okResult({
					jobId: 'job-1',
					dryRun: true,
					status: 'RUNNING',
					progress: { ...baseProgress, phase: 'IMPORTING_HISTORY', rowsRead: 50 },
					startedAtMs: 1000
				});
			}
			return okResult({
				jobId: 'job-1',
				dryRun: true,
				status: 'COMPLETED',
				progress: { ...baseProgress, phase: 'DONE', rowsRead: 100, historyImported: 90 },
				report: {
					dryRun: true,
					tracearrVersion: '2.5.0',
					usersDiscovered: 2,
					usersUpserted: 0,
					historyRowsRead: 100,
					historyImported: 90,
					historySkippedDuplicate: 5,
					historySkippedUnsupportedMedia: 4,
					historySkippedActive: 1,
					malformedRows: 0,
					servers: [],
					warnings: []
				},
				startedAtMs: 1000,
				finishedAtMs: 2000
			});
		}) as never);

		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		const inspected = await inspectTracearrInstance({
			baseUrl: 'http://tracearr:3000',
			apiToken: 'trr_pub_123'
		});
		expect(inspected.tracearrVersion).toBe('2.5.0');

		const started = await startTracearrImportJob({
			baseUrl: 'http://tracearr:3000',
			apiToken: 'trr_pub_123',
			dryRun: true,
			sinceMs: null,
			serverMappings: [
				{ tracearrServerId: 't-1', targetMode: 'CREATE_PLACEHOLDER', miruServerId: null }
			]
		});
		expect(started.jobId).toBe('job-1');

		const seenPhases: string[] = [];
		const finished = await pollTracearrImportJob({
			jobId: 'job-1',
			intervalMs: 0,
			onProgress: (job) => seenPhases.push(job.progress.phase)
		});
		expect(seenPhases).toEqual(['IMPORTING_HISTORY', 'DONE']);
		expect(finished.report?.historyImported).toBe(90);

		await cancelTracearrImportJob('job-1');
		expect(postSpy).toHaveBeenCalledTimes(2);
		expect(getSpy).toHaveBeenCalledTimes(2);
		expect(deleteSpy).toHaveBeenCalledTimes(1);
	});

	it('throws MiruApiError when polled job fails', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			okResult({
				jobId: 'job-fail',
				dryRun: false,
				status: 'FAILED',
				progress: {
					phase: 'CONNECTING',
					serversCompleted: 0,
					serversTotal: 1,
					currentServerName: null,
					rowsRead: 0,
					historyImported: 0,
					historySkippedDuplicate: 0,
					historySkippedUnsupportedMedia: 0,
					historySkippedActive: 0,
					malformedRows: 0,
					rateLimitWaitMs: 0
				},
				error: {
					title: 'Upstream Auth Error',
					status: 502,
					detail: 'Tracearr rejected token'
				},
				startedAtMs: 1000,
				finishedAtMs: 1100
			}) as never
		);

		await expect(pollTracearrImportJob({ jobId: 'job-fail', intervalMs: 0 })).rejects.toThrow(
			MiruApiError
		);
	});
});
