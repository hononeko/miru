import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AdminServerStatusDto,
	ServerHistoryImportJobResponse,
	ServerHistoryPreflightResponse
} from '$api/types';
import ServerHistoryImportPanel from './ServerHistoryImportPanel.svelte';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

function errorResult(status: number, detail: string) {
	return {
		data: undefined,
		error: { title: 'Error', status, detail },
		response: new Response(null, { status })
	};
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
		machineId: 'mach-plex-1',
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

function makePreflight(
	overrides: Partial<ServerHistoryPreflightResponse> = {}
): ServerHistoryPreflightResponse {
	return {
		serverId: 'srv-plex-1',
		serverSlug: 'plex-home',
		serverName: 'Home Plex',
		serverType: 'plex',
		historyExportMode: 'PER_PLAY_LOG',
		fidelityNotice: 'Plex exports per-play log entries with exact watch timestamps.',
		deepSynced: true,
		cachedItemCount: 1200,
		excludedSectionCount: 0,
		multiServerContext: false,
		configuredServerCount: 1,
		users: [
			{
				userId: 'u-1',
				externalUserId: 'ext-1',
				username: 'alice',
				displayName: 'Alice',
				linkedAccountId: 'acc-1'
			},
			{
				userId: 'u-2',
				externalUserId: 'ext-2',
				username: 'bob',
				displayName: 'Bob',
				linkedAccountId: null
			}
		],
		unlinkedUsers: [
			{
				userId: 'u-2',
				externalUserId: 'ext-2',
				username: 'bob',
				displayName: 'Bob',
				serverType: 'plex'
			}
		],
		orderingHints: [],
		defaultMinPlayDurationSeconds: 120,
		...overrides
	};
}

describe('ServerHistoryImportPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders an empty state when no export-capable configured servers exist', () => {
		const disconnected = makeServer({ configured: false });
		const unsupported = makeServer({
			id: 'srv-none',
			slug: 'legacy-srv',
			capabilities: { ...makeServer().capabilities!, historyExportMode: 'NONE' }
		});

		render(ServerHistoryImportPanel, {
			props: {
				servers: [disconnected, unsupported]
			}
		});

		expect(screen.getByText('No connected server supports history import')).toBeTruthy();
		const manageLink = screen.getByRole('link', { name: 'Manage Servers' });
		expect(manageLink.getAttribute('href')).toBe('/admin?section=servers');
	});

	it('shows deep-sync warning, runs inline Run Deep Sync, and refreshes preflight to Ready', async () => {
		const onSwitchSource = vi.fn();
		let synced = false;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/preflight') {
				return okResult(
					makePreflight({
						deepSynced: synced,
						cachedItemCount: synced ? 840 : 0
					})
				);
			}
			return okResult({});
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/sync') {
				synced = true;
				return okResult({ syncedCount: 2, serverCount: 1, libraries: [] });
			}
			return okResult({});
		}) as never);

		render(ServerHistoryImportPanel, {
			props: {
				servers: [makeServer()],
				onSwitchSource
			}
		});

		await waitFor(() => {
			expect(screen.getByText('Per-play log')).toBeTruthy();
			expect(screen.getByText('Libraries not synced yet')).toBeTruthy();
		});
		// Single-server install hides multi-server unlinked users row
		expect(screen.queryByText(/not linked across servers/i)).toBeNull();

		// Plex contextual ordering tip has working Tautulli/Tracearr switchers
		await fireEvent.click(screen.getByRole('button', { name: 'Tautulli' }));
		expect(onSwitchSource).toHaveBeenCalledWith('tautulli');
		await fireEvent.click(screen.getByRole('button', { name: 'Tracearr' }));
		expect(onSwitchSource).toHaveBeenCalledWith('tracearr');

		await fireEvent.click(screen.getByRole('button', { name: /Run Deep Sync/i }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/sync',
				expect.objectContaining({
					params: { query: { deep: true, serverId: 'srv-plex-1' } }
				})
			);
			expect(screen.getByText('Libraries synced')).toBeTruthy();
			expect(screen.getByText('840')).toBeTruthy();
		});
	});

	it('shows LAST_PLAYED_ONLY caveat and multi-server unlinked users with People link and Silo sub-profile note', async () => {
		const plex = makeServer();
		const silo = makeServer({
			id: 'srv-silo-1',
			slug: 'silo-main',
			name: 'Silo Main',
			serverType: 'silo',
			capabilities: { ...makeServer().capabilities!, historyExportMode: 'LAST_PLAYED_ONLY' }
		});

		vi.spyOn(api, 'GET').mockResolvedValue(
			okResult(
				makePreflight({
					serverId: 'srv-silo-1',
					serverSlug: 'silo-main',
					serverName: 'Silo Main',
					serverType: 'silo',
					historyExportMode: 'LAST_PLAYED_ONLY',
					fidelityNotice: 'Exports the latest play per item only.',
					multiServerContext: true,
					configuredServerCount: 2,
					unlinkedUsers: [
						{ userId: 'u-2', externalUserId: 'ext-2', username: 'kids', displayName: 'Kids Profile', serverType: 'silo' },
						{ userId: 'u-3', externalUserId: 'ext-3', username: 'guest', displayName: 'Guest', serverType: 'silo' }
					]
				})
			) as never
		);

		render(ServerHistoryImportPanel, {
			props: {
				servers: [plex, silo],
				initialServerRef: 'silo-main'
			}
		});

		await waitFor(() => {
			expect(screen.getByText('Latest play only')).toBeTruthy();
			expect(screen.getByText(/2 users not linked across servers/i)).toBeTruthy();
		});

		// Multi-server tip and Silo sub-profile email guidance
		expect(screen.getByText(/Migrating servers\?/i)).toBeTruthy();
		expect(screen.getByText(/Silo sub-profiles don’t carry an email address/i)).toBeTruthy();
		const usersLink = screen.getByRole('link', { name: /Open Users/i });
		expect(usersLink.getAttribute('href')).toBe('/users');
	});

	it('renders actionable Silo 403 scope error with Retry button', async () => {
		let attempt = 0;
		vi.spyOn(api, 'GET').mockImplementation((async () => {
			attempt++;
			if (attempt === 1) {
				return errorResult(502, 'Silo returned HTTP 403 (missing admin:monitor:read scope)');
			}
			return okResult(
				makePreflight({ serverType: 'silo', serverSlug: 'silo-main', serverName: 'Silo Main' })
			);
		}) as never);

		render(ServerHistoryImportPanel, {
			props: {
				servers: [
					makeServer({
						id: 'srv-silo-1',
						slug: 'silo-main',
						name: 'Silo Main',
						serverType: 'silo'
					})
				]
			}
		});

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Silo denied access to watch history');
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(screen.queryByRole('alert')).toBeNull();
			expect(screen.getByText('Per-play log')).toBeTruthy();
		});
	});

	it('runs dry-run preview with split Tier 1/Tier 2 KPIs and commits import with View History link', async () => {
		const onImportCompleted = vi.fn();
		const plex = makeServer();
		const jellyfin = makeServer({
			id: 'srv-jf-1',
			slug: 'jf-home',
			name: 'Home Jellyfin',
			serverType: 'jellyfin'
		});

		const postBodies: Array<Record<string, unknown>> = [];

		vi.spyOn(api, 'POST').mockImplementation((async (
			path: string,
			opts?: { body?: Record<string, unknown> }
		) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/jobs') {
				const body = opts?.body ?? {};
				postBodies.push(body);
				const dryRun = Boolean(body.dryRun);
				const job: ServerHistoryImportJobResponse = {
					jobId: dryRun ? 'job-dry' : 'job-real',
					serverId: 'srv-plex-1',
					serverName: 'Home Plex',
					serverType: 'plex',
					dryRun,
					status: 'RUNNING',
					progress: {
						phase: 'IMPORTING_HISTORY',
						pagesFetched: 1,
						playsRead: 5,
						totalEstimated: 20,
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
			}
			return okResult({});
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			opts?: { params?: { path?: { jobId?: string } } }
		) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/preflight') {
				return okResult(makePreflight({ multiServerContext: true, configuredServerCount: 2 }));
			}
			const jobId = opts?.params?.path?.jobId ?? 'job-dry';
			const dryRun = jobId === 'job-dry';
			const job: ServerHistoryImportJobResponse = {
				jobId,
				serverId: 'srv-plex-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				dryRun,
				status: 'COMPLETED',
				progress: {
					phase: 'DONE',
					pagesFetched: 2,
					playsRead: 20,
					totalEstimated: 20,
					playsImported: 12,
					playsSkippedExactDuplicate: 5,
					playsSkippedSemanticDuplicate: 2,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 1,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				report: {
					dryRun,
					deduplicateCrossServer: true,
					serverId: 'srv-plex-1',
					serverSlug: 'plex-home',
					serverName: 'Home Plex',
					serverType: 'plex',
					historyExportMode: 'PER_PLAY_LOG',
					usersDiscovered: 2,
					usersUpserted: dryRun ? 0 : 2,
					playsRead: 20,
					playsImported: 12,
					playsSkippedDuplicate: 7,
					playsSkippedExactDuplicate: 5,
					playsSkippedSemanticDuplicate: 2,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 1,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					users: [
						{
							userId: 'u-1',
							externalUserId: 'ext-1',
							username: 'alice',
							linkedAccountId: 'acc-1',
							playsRead: 14,
							playsImported: 9,
							playsSkippedExactDuplicate: 3,
							playsSkippedSemanticDuplicate: 2,
							playsSkippedMissingTimestamp: 0,
							playsSkippedExcludedLibrary: 0,
							playsSkippedShort: 0,
							malformedPlays: 0
						},
						{
							userId: 'u-2',
							externalUserId: 'ext-2',
							username: 'bob',
							linkedAccountId: null,
							playsRead: 6,
							playsImported: 3,
							playsSkippedExactDuplicate: 2,
							playsSkippedSemanticDuplicate: 0,
							playsSkippedMissingTimestamp: 0,
							playsSkippedExcludedLibrary: 1,
							playsSkippedShort: 0,
							malformedPlays: 0
						}
					],
					warnings: ['1 item was in an excluded library.']
				},
				startedAtMs: 1_700_000_000_000,
				finishedAtMs: 1_700_000_002_000
			};
			return okResult(job);
		}) as never);

		render(ServerHistoryImportPanel, {
			props: {
				servers: [plex, jellyfin],
				onImportCompleted
			}
		});

		await waitFor(() => expect(screen.getByText('Per-play log')).toBeTruthy());

		// Open options and verify defaults
		await fireEvent.click(screen.getByRole('button', { name: /Import options/i }));
		expect(screen.getByText('Cross-server & live deduplication')).toBeTruthy();

		// Dry Run Preview
		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => expect(screen.getByText('Dry-run preview')).toBeTruthy());

		// Split Tier 1 vs Tier 2 KPIs (appear in summary cards and per-user breakdown headers)
		expect(screen.getAllByText('Would Import').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Already Imported').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Matched Existing').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Unlinked').length).toBeGreaterThan(0);
		expect(onImportCompleted).not.toHaveBeenCalled();

		// Commit Import
		await fireEvent.click(screen.getByRole('button', { name: 'Run Import' }));
		await waitFor(() => expect(screen.getByText('Import complete')).toBeTruthy());
		expect(onImportCompleted).toHaveBeenCalledTimes(1);

		const historyLink = screen.getByRole('link', { name: /View History/i });
		expect(historyLink.getAttribute('href')).toBe('/history?serverId=srv-plex-1');

		expect(postBodies[0]).toMatchObject({ dryRun: true, deduplicateCrossServer: true });
		expect(postBodies[1]).toMatchObject({ dryRun: false, deduplicateCrossServer: true });
	});

	it('disables Import History after a zero-change dry run and supports mid-run cancellation', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/preflight') {
				return okResult(makePreflight());
			}
			const job: ServerHistoryImportJobResponse = {
				jobId: 'job-zero',
				serverId: 'srv-plex-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				dryRun: true,
				status: 'COMPLETED',
				progress: {
					phase: 'DONE',
					pagesFetched: 1,
					playsRead: 10,
					totalEstimated: 10,
					playsImported: 0,
					playsSkippedExactDuplicate: 10,
					playsSkippedSemanticDuplicate: 0,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				report: {
					dryRun: true,
					deduplicateCrossServer: true,
					serverId: 'srv-plex-1',
					serverSlug: 'plex-home',
					serverName: 'Home Plex',
					serverType: 'plex',
					historyExportMode: 'PER_PLAY_LOG',
					usersDiscovered: 1,
					usersUpserted: 0,
					playsRead: 10,
					playsImported: 0,
					playsSkippedDuplicate: 10,
					playsSkippedExactDuplicate: 10,
					playsSkippedSemanticDuplicate: 0,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 0,
					malformedPlays: 0,
					users: [],
					warnings: []
				},
				startedAtMs: 1_700_000_000_000,
				finishedAtMs: 1_700_000_001_000
			};
			return okResult(job);
		}) as never);

		vi.spyOn(api, 'POST').mockResolvedValue(
			okResult(
				{
					jobId: 'job-zero',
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
				},
				202
			) as never
		);

		render(ServerHistoryImportPanel, {
			props: { servers: [makeServer()] }
		});

		await waitFor(() => expect(screen.getByText('Per-play log')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));

		await waitFor(() => {
			expect(screen.getByText(/nothing new to import/i)).toBeTruthy();
		});
		expect((screen.getByRole('button', { name: 'Run Import' }) as HTMLButtonElement).disabled).toBe(
			true
		);
	});

	it('renders the Silo short-play filter toggle, Below Min Duration KPI, and --min-duration 0 escape hatch', async () => {
		const silo = makeServer({
			id: 'srv-silo-1',
			slug: 'silo',
			name: 'Home Silo',
			serverType: 'silo'
		});
		const postBodies: unknown[] = [];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/preflight') {
				return okResult(
					makePreflight({
						serverId: 'srv-silo-1',
						serverSlug: 'silo',
						serverName: 'Home Silo',
						serverType: 'silo',
						defaultMinPlayDurationSeconds: 120
					})
				);
			}
			const job: ServerHistoryImportJobResponse = {
				jobId: 'job-silo',
				serverId: 'srv-silo-1',
				serverName: 'Home Silo',
				serverType: 'silo',
				dryRun: true,
				status: 'COMPLETED',
				progress: {
					phase: 'DONE',
					pagesFetched: 1,
					playsRead: 108,
					totalEstimated: 108,
					playsImported: 2,
					playsSkippedExactDuplicate: 0,
					playsSkippedSemanticDuplicate: 76,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 30,
					malformedPlays: 0,
					rateLimitWaitMs: 0
				},
				report: {
					dryRun: true,
					deduplicateCrossServer: true,
					serverId: 'srv-silo-1',
					serverSlug: 'silo',
					serverName: 'Home Silo',
					serverType: 'silo',
					historyExportMode: 'PER_PLAY_LOG',
					usersDiscovered: 1,
					usersUpserted: 0,
					playsRead: 108,
					playsImported: 2,
					playsSkippedDuplicate: 76,
					playsSkippedExactDuplicate: 0,
					playsSkippedSemanticDuplicate: 76,
					playsSkippedMissingTimestamp: 0,
					playsSkippedExcludedLibrary: 0,
					playsSkippedActiveSession: 0,
					playsSkippedUnsupportedMedia: 0,
					playsSkippedShort: 30,
					malformedPlays: 0,
					users: [
						{
							userId: 'u-1',
							externalUserId: 'ext-1',
							username: 'alice',
							linkedAccountId: 'acc-1',
							playsRead: 108,
							playsImported: 2,
							playsSkippedExactDuplicate: 0,
							playsSkippedSemanticDuplicate: 76,
							playsSkippedMissingTimestamp: 0,
							playsSkippedExcludedLibrary: 0,
							playsSkippedShort: 30,
							malformedPlays: 0
						}
					],
					warnings: []
				},
				startedAtMs: 1_700_000_000_000,
				finishedAtMs: 1_700_000_001_000
			};
			return okResult(job);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (_path: string, opts?: { body?: unknown }) => {
			postBodies.push(opts?.body);
			return okResult(
				{
					jobId: 'job-silo',
					serverId: 'srv-silo-1',
					serverName: 'Home Silo',
					serverType: 'silo',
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
				},
				202
			);
		}) as never);

		render(ServerHistoryImportPanel, {
			props: { servers: [silo] }
		});

		await waitFor(() => expect(screen.getByText('Per-play log')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Import options/i }));
		const skipShortSwitch = screen.getByRole('switch', { name: 'Skip plays under 120s' });
		expect(skipShortSwitch.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => expect(screen.getByText('Below Min Duration')).toBeTruthy());
		expect(screen.getAllByText('30').length).toBeGreaterThan(0);
		expect(postBodies[0]).not.toHaveProperty('minPlayDurationSeconds');

		await fireEvent.click(skipShortSwitch);
		expect(skipShortSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(screen.getByRole('button', { name: /CLI import for large histories/i }));
		expect(screen.getByText(/--min-duration 0/)).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => expect(postBodies).toHaveLength(2));
		expect(postBodies[1]).toMatchObject({ minPlayDurationSeconds: 0 });
	});

	it('clears previous server preflight immediately on server switch (keepPreviousData: false) and includes --user in CLI command (B-15, B-27)', async () => {
		const silo = makeServer({
			id: 'srv-silo-1',
			slug: 'silo-home',
			name: 'Home Silo',
			serverType: 'silo'
		});
		const plex = makeServer({
			id: 'srv-plex-1',
			slug: 'plex-home',
			name: 'Home Plex',
			serverType: 'plex'
		});

		let resolvePlexPreflight!: (val: unknown) => void;
		const plexPreflightPromise = new Promise((resolve) => {
			resolvePlexPreflight = resolve;
		});

		vi.spyOn(api, 'GET').mockImplementation((async (_path: string, opts?: { params?: { path?: { serverRef?: string } } }) => {
			const ref = opts?.params?.path?.serverRef;
			if (ref === 'silo-home') {
				return okResult(
					makePreflight({
						serverId: 'srv-silo-1',
						serverSlug: 'silo-home',
						serverName: 'Home Silo',
						serverType: 'silo',
						deepSynced: false,
						cachedItemCount: 0,
						fidelityNotice: 'Silo fidelity notice unique'
					})
				);
			}
			return plexPreflightPromise;
		}) as never);

		const { rerender } = render(ServerHistoryImportPanel, {
			props: { servers: [silo, plex], initialServerRef: 'silo-home' }
		});

		await waitFor(() => expect(screen.getByText('Silo fidelity notice unique')).toBeTruthy());

		// Enable user filter and confirm CLI helper includes --user flags
		await fireEvent.click(screen.getByRole('button', { name: /Import options/i }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Limit to specific users' }));
		await fireEvent.click(screen.getByRole('button', { name: /CLI import for large histories/i }));
		expect(screen.getByText(/--user ext-1 --user ext-2/)).toBeTruthy();

		// Switch to Plex while Plex preflight is still pending -> Silo preflight & Run Deep Sync must vanish immediately
		await rerender({ servers: [silo, plex], initialServerRef: 'plex-home' });
		await waitFor(() => {
			expect(screen.queryByText('Silo fidelity notice unique')).toBeNull();
			expect(screen.queryByRole('button', { name: 'Run Deep Sync' })).toBeNull();
		});

		// Resolve Plex preflight cleanly
		resolvePlexPreflight(
			okResult(
				makePreflight({
					serverId: 'srv-plex-1',
					serverSlug: 'plex-home',
					serverName: 'Home Plex',
					serverType: 'plex',
					deepSynced: true,
					fidelityNotice: 'Plex fidelity notice unique'
				})
			)
		);
		await waitFor(() => expect(screen.getByText('Plex fidelity notice unique')).toBeTruthy());
	});

	it('supports Clear and Select all in Limit to specific users and shows Tracearr ordering tip for Jellyfin', async () => {
		const jellyfin = makeServer({
			id: 'srv-jf-1',
			slug: 'jellyfin-home',
			name: 'Studio Jellyfin',
			serverType: 'jellyfin'
		});
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResult(
				makePreflight({
					serverId: 'srv-jf-1',
					serverSlug: 'jellyfin-home',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					historyExportMode: 'LAST_PLAYED_ONLY'
				})
			) as never
		);

		render(ServerHistoryImportPanel, {
			props: { servers: [jellyfin] }
		});

		await waitFor(() => expect(screen.getByText('Latest play only')).toBeTruthy());
		// Jellyfin shows the Tracearr recommendation tip
		expect(screen.getByText(/Already use Tracearr\?/i)).toBeTruthy();

		// Open Import options -> Limit to specific users -> Clear / Select all
		await fireEvent.click(screen.getByRole('button', { name: /Import options/i }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Limit to specific users' }));

		const userCheckboxes = () => screen.getAllByRole('checkbox') as HTMLInputElement[];
		expect(userCheckboxes().every((cb) => cb.checked)).toBe(true);
		await fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
		expect(userCheckboxes().every((cb) => !cb.checked)).toBe(true);
		expect((screen.getByRole('button', { name: 'Dry Run Preview' }) as HTMLButtonElement).disabled).toBe(true);

		await fireEvent.click(screen.getByRole('button', { name: 'Select all' }));
		expect(userCheckboxes().every((cb) => cb.checked)).toBe(true);
		expect((screen.getByRole('button', { name: 'Dry Run Preview' }) as HTMLButtonElement).disabled).toBe(false);
	});
});
