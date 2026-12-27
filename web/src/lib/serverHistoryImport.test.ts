import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from './api/client';
import type {
	AdminServerStatusDto,
	ServerHistoryImportJobResponse,
	ServerHistoryPreflightResponse
} from './api/types';
import {
	cancelServerHistoryImportJob,
	formatServerHistoryError,
	inspectServerHistoryPreflight,
	isHistoryExportEligible,
	pollServerHistoryImportJob,
	serverHistoryRef,
	startServerHistoryImportJob,
	triggerServerDeepLibrarySync
} from './serverHistoryImport';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

function makeServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-plex-1',
		slug: 'plex-home',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		reachable: true,
		baseUrl: 'http://plex.local:32400',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: 'mach-1',
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		capabilities: {
			supportsLibraries: true,
			supportsLibraryAccess: true,
			supportsUserRoster: true,
			supportsTermination: true,
			supportsRealtime: true,
			supportsDeepLinks: true,
			supportsMediaChildren: true,
			supportsMediaDetails: true,
			supportsPlaybackProgress: true,
			supportsUserIdentity: true,
			supportsMediaRequests: false,
			supportsReportedIssues: false,
			historyExportMode: 'PER_PLAY_LOG',
			supportedMediaTypes: ['movie', 'episode']
		},
		envManaged: false,
		canDisconnect: true,
		canRemove: false,
		...overrides
	};
}

describe('serverHistoryImport helpers', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('identifies export-eligible servers and resolves stable serverRef', () => {
		expect(isHistoryExportEligible(makeServer())).toBe(true);
		expect(
			isHistoryExportEligible(
				makeServer({
					serverType: 'jellyfin',
					capabilities: {
						...makeServer().capabilities!,
						historyExportMode: 'LAST_PLAYED_ONLY'
					}
				})
			)
		).toBe(true);
		expect(
			isHistoryExportEligible(
				makeServer({
					capabilities: {
						...makeServer().capabilities!,
						historyExportMode: 'NONE'
					}
				})
			)
		).toBe(false);
		expect(isHistoryExportEligible(makeServer({ configured: false }))).toBe(false);
		expect(isHistoryExportEligible(makeServer({ id: '' }))).toBe(false);

		expect(serverHistoryRef({ id: 'srv-1', slug: 'plex-home' })).toBe('plex-home');
		expect(serverHistoryRef({ id: 'srv-1', slug: '  ' })).toBe('srv-1');
		expect(serverHistoryRef({ id: '', slug: '' })).toBe('');
	});

	it('formats actionable ADR-004 error messages for 409, 503, 403 Silo scope, and 502', () => {
		expect(
			formatServerHistoryError(
				new MiruApiError(409, {
					title: 'Conflict',
					status: 409,
					detail: 'Another history import job is already running.'
				}),
				'Home Plex'
			)
		).toContain('Another history import is already running');

		expect(
			formatServerHistoryError(
				new MiruApiError(503, { title: 'Unavailable', status: 503, detail: 'Not leader' }),
				'Home Plex'
			)
		).toContain('active Miru leader node');

		expect(
			formatServerHistoryError(
				new MiruApiError(502, {
					title: 'Bad Gateway',
					status: 502,
					detail: 'Silo returned HTTP 403 (missing admin:monitor:read scope)'
				}),
				'Silo Main'
			)
		).toContain('Silo denied access to watch history');

		expect(
			formatServerHistoryError(
				new MiruApiError(502, { title: 'Bad Gateway', status: 502, detail: '' }),
				'Living Room Plex'
			)
		).toContain('Could not reach Living Room Plex');

		expect(formatServerHistoryError(new Error('Network down'), 'Home Plex')).toContain(
			'Could not reach Home Plex'
		);
	});

	it('calls preflight, deep sync, start, and cancel endpoints with expected params', async () => {
		const preflightPayload: ServerHistoryPreflightResponse = {
			serverId: 'srv-plex-1',
			serverSlug: 'plex-home',
			serverName: 'Home Plex',
			serverType: 'plex',
			historyExportMode: 'PER_PLAY_LOG',
			fidelityNotice: 'Plex exports per-play history entries.',
			deepSynced: true,
			cachedItemCount: 420,
			excludedSectionCount: 0,
			multiServerContext: false,
			configuredServerCount: 1,
			users: [],
			unlinkedUsers: [],
			orderingHints: [],
			defaultMinPlayDurationSeconds: 120
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(okResult(preflightPayload) as never);
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/sync') {
				return okResult({ syncedCount: 3, serverCount: 1, libraries: [] });
			}
			const job: ServerHistoryImportJobResponse = {
				jobId: 'job-1',
				serverId: 'srv-plex-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				dryRun: true,
				status: 'RUNNING',
				progress: {
					phase: 'PREFLIGHT',
					pagesFetched: 0,
					playsRead: 0,
					playsImported: 0,
					playsSkippedExactDuplicate: 0,
					playsSkippedSemanticDuplicate: 0,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				startedAtMs: 1_700_000_000_000
			};
			return okResult(job, 202);
		}) as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(
			okResult({
				jobId: 'job-1',
				serverId: 'srv-plex-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				dryRun: true,
				status: 'CANCELLED',
				progress: {
					phase: 'DONE',
					pagesFetched: 1,
					playsRead: 5,
					playsImported: 0,
					playsSkippedExactDuplicate: 0,
					playsSkippedSemanticDuplicate: 0,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				startedAtMs: 1_700_000_000_000,
				finishedAtMs: 1_700_000_001_000
			}) as never
		);

		const preflight = await inspectServerHistoryPreflight('plex-home');
		expect(preflight.serverSlug).toBe('plex-home');
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/servers/{serverRef}/preflight',
			expect.objectContaining({ params: { path: { serverRef: 'plex-home' } } })
		);

		await triggerServerDeepLibrarySync('srv-plex-1');
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/libraries/sync',
			expect.objectContaining({
				params: { query: { deep: true, serverId: 'srv-plex-1' } }
			})
		);

		const started = await startServerHistoryImportJob('plex-home', {
			dryRun: true,
			deduplicateCrossServer: true
		});
		expect(started.jobId).toBe('job-1');
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/servers/{serverRef}/jobs',
			expect.objectContaining({
				params: { path: { serverRef: 'plex-home' } },
				body: { dryRun: true, deduplicateCrossServer: true }
			})
		);

		await cancelServerHistoryImportJob('plex-home', 'job-1');
		expect(deleteSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}',
			expect.objectContaining({
				params: { path: { serverRef: 'plex-home', jobId: 'job-1' } }
			})
		);
	});

	it('polls until terminal state and respects AbortSignal cancellation', async () => {
		const progressEvents: ServerHistoryImportJobResponse[] = [];
		let pollCount = 0;

		vi.spyOn(api, 'GET').mockImplementation((async () => {
			pollCount++;
			const job: ServerHistoryImportJobResponse = {
				jobId: 'job-poll',
				serverId: 'srv-plex-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				dryRun: false,
				status: pollCount === 1 ? 'RUNNING' : 'COMPLETED',
				progress: {
					phase: pollCount === 1 ? 'IMPORTING_HISTORY' : 'DONE',
					pagesFetched: pollCount,
					playsRead: pollCount === 1 ? 10 : 25,
					totalEstimated: 25,
					playsImported: pollCount === 1 ? 8 : 20,
					playsSkippedExactDuplicate: 3,
					playsSkippedSemanticDuplicate: 2,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				startedAtMs: 1_700_000_000_000,
				finishedAtMs: pollCount === 1 ? null : 1_700_000_002_000
			};
			return okResult(job);
		}) as never);

		const finalJob = await pollServerHistoryImportJob({
			serverRef: 'plex-home',
			jobId: 'job-poll',
			intervalMs: 1,
			onProgress: (job) => progressEvents.push(job)
		});

		expect(finalJob.status).toBe('COMPLETED');
		expect(progressEvents).toHaveLength(2);
		expect(progressEvents[0].progress.playsRead).toBe(10);

		const controller = new AbortController();
		controller.abort();
		await expect(
			pollServerHistoryImportJob({
				serverRef: 'plex-home',
				jobId: 'job-poll',
				signal: controller.signal
			})
		).rejects.toMatchObject({ name: 'AbortError' });
	});
});
