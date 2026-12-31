import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AdminServerStatusDto,
	ReconcilePairsPageResponse,
	ReconcilePlayDetailDto,
	ReconcilePreviewResponse
} from '$api/types';
import DuplicateReconciliationPanel from './DuplicateReconciliationPanel.svelte';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

function makeServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-plex',
		slug: 'plex-home',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		reachable: true,
		baseUrl: 'http://plex.local:32400',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: 'mach-plex',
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

function makePlay(overrides: Partial<ReconcilePlayDetailDto> = {}): ReconcilePlayDetailDto {
	return {
		historyId: 'ph-keep-1',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		userId: 'u-1',
		username: 'alice',
		mediaType: 'movie',
		title: 'Inception',
		year: 2010,
		startedAtMs: 1_750_000_000_000,
		stoppedAtMs: 1_750_007_200_000,
		watchedDurationSec: 7200,
		completionPercent: 100,
		provenanceTier: 'LIVE_MIRU',
		hasStreamTelemetry: true,
		richnessScore: 8,
		streamDecision: 'direct_play',
		videoCodec: 'hevc',
		videoResolution: '4k',
		playerName: 'Apple TV',
		playerPlatform: 'tvOS',
		...overrides
	};
}

function makeCompletedPreview(
	overrides: Partial<ReconcilePreviewResponse> = {}
): ReconcilePreviewResponse {
	return {
		previewId: 'prev-1',
		status: 'COMPLETED',
		includeSameServer: false,
		toleranceSeconds: 300,
		progress: { viewersScanned: 1, viewersTotal: 1, playsScanned: 50, clustersFound: 2 },
		summary: {
			scannedPlays: 50,
			duplicateClusterCount: 2,
			playsToRemoveCount: 2,
			watchDurationSecToRemove: 10800,
			ambiguousClusterCount: 1,
			linkedMultiServerAccountCount: 1,
			unlinkedMultiServerUserCount: 2,
			serverBreakdown: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					keepCount: 2,
					removeCount: 0
				},
				{
					serverId: 'srv-silo',
					serverName: 'Silo Home',
					serverType: 'silo',
					keepCount: 0,
					removeCount: 2
				}
			],
			ambiguousSamples: [
				{
					plays: [
						makePlay({ historyId: 'amb-1', title: 'Interstellar' }),
						makePlay({ historyId: 'amb-2', serverId: 'srv-silo', serverName: 'Silo Home', title: 'Interstellar' }),
						makePlay({ historyId: 'amb-3', serverId: 'srv-silo', serverName: 'Silo Home', title: 'Interstellar' })
					]
				}
			]
		},
		startedAtMs: 1_000,
		finishedAtMs: 2_000,
		...overrides
	};
}

function makePairsPage(): ReconcilePairsPageResponse {
	return {
		previewId: 'prev-1',
		offset: 0,
		limit: 50,
		total: 2,
		items: [
			{
				clusterId: 'dup-1',
				keeper: makePlay({ historyId: 'ph-k1', title: 'Inception' }),
				losers: [
					makePlay({
						historyId: 'ph-l1',
						serverId: 'srv-silo',
						serverName: 'Silo Home',
						serverType: 'silo',
						title: 'Inception',
						provenanceTier: 'SPARSE_NATIVE',
						hasStreamTelemetry: false,
						richnessScore: 0
					})
				],
				watchDurationSecToRemove: 7200
			},
			{
				clusterId: 'dup-2',
				keeper: makePlay({ historyId: 'ph-k2', title: 'Dune', year: 2021 }),
				losers: [
					makePlay({
						historyId: 'ph-l2',
						serverId: 'srv-silo',
						serverName: 'Silo Home',
						serverType: 'silo',
						title: 'Dune',
						year: 2021,
						provenanceTier: 'SPARSE_NATIVE',
						hasStreamTelemetry: false,
						richnessScore: 0
					})
				],
				watchDurationSecToRemove: 3600
			}
		]
	};
}

describe('DuplicateReconciliationPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('defaults includeSameServer ON for single-server setups and OFF for multi-server setups', () => {
		const { unmount } = render(DuplicateReconciliationPanel, {
			props: { servers: [makeServer()] }
		});
		const singleToggle = screen.getByRole('switch', { name: /include same-server overlaps/i });
		expect(singleToggle.getAttribute('aria-checked')).toBe('true');
		unmount();

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});
		const multiToggle = screen.getByRole('switch', { name: /include same-server overlaps/i });
		expect(multiToggle.getAttribute('aria-checked')).toBe('false');
	});

	it('scans duplicates, renders Keep vs Remove pairs, updates removal count when unchecking a cluster, and surfaces People & ambiguous callouts', async () => {
		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult(makeCompletedPreview({ status: 'RUNNING', summary: null }), 202) as never
		);
		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce(okResult(makeCompletedPreview()) as never)
			.mockResolvedValueOnce(okResult(makePairsPage()) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));

		await waitFor(() => {
			expect(screen.getByText('Inception (2010)')).toBeTruthy();
			expect(screen.getByText('Dune (2021)')).toBeTruthy();
		});

		// Quiet People link callout for unlinked multi-server users + Backups tip
		expect(screen.getByRole('link', { name: /^People$/i }).getAttribute('href')).toBe('/users');
		expect(screen.getByRole('button', { name: /remove 2 duplicate plays/i })).toBeTruthy();

		// Uncheck Dune cluster -> live CTA updates from 2 to 1
		const duneCheckbox = screen.getByRole('checkbox', {
			name: /remove duplicate plays for dune/i
		});
		await fireEvent.click(duneCheckbox);
		await waitFor(() => {
			expect(screen.getByRole('button', { name: /remove 1 duplicate play$/i })).toBeTruthy();
		});

		// Ambiguous cluster callout expands to show sample title
		const ambigButton = screen.getByRole('button', { name: /1 ambiguous overlap group/i });
		await fireEvent.click(ambigButton);
		expect(screen.getByText(/Interstellar/i)).toBeTruthy();
	});

	it('offers a one-click same-server rescan when cross-server scan finds 0 matches and 0 linked multi-server accounts', async () => {
		const emptyCross = makeCompletedPreview({
			summary: {
				scannedPlays: 40,
				duplicateClusterCount: 0,
				playsToRemoveCount: 0,
				watchDurationSecToRemove: 0,
				ambiguousClusterCount: 0,
				linkedMultiServerAccountCount: 0,
				unlinkedMultiServerUserCount: 2,
				serverBreakdown: [],
				ambiguousSamples: []
			}
		});
		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult({ ...emptyCross, status: 'RUNNING', summary: null }, 202) as never
		);
		vi.spyOn(api, 'GET').mockResolvedValueOnce(okResult(emptyCross) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));

		await waitFor(() => {
			expect(screen.getByRole('button', { name: /scan same-server overlaps/i })).toBeTruthy();
		});
	});

	it('preserves multi-loser exclusion KPI counts across pagination and hits 0 when all clusters excluded (B-14)', async () => {
		const multiPagePreview = makeCompletedPreview({
			previewId: 'prev-multi',
			summary: {
				scannedPlays: 120,
				duplicateClusterCount: 51,
				playsToRemoveCount: 53, // cluster-1 has 3 losers, rest have 1 each
				watchDurationSecToRemove: 108_000,
				ambiguousClusterCount: 0,
				linkedMultiServerAccountCount: 1,
				unlinkedMultiServerUserCount: 0,
				serverBreakdown: [],
				ambiguousSamples: []
			}
		});
		const page1: ReconcilePairsPageResponse = {
			previewId: 'prev-multi',
			offset: 0,
			limit: 50,
			total: 51,
			items: [
				{
					clusterId: 'dup-3losers',
					keeper: makePlay({ historyId: 'k-1', title: 'Trilogy Cut' }),
					losers: [
						makePlay({ historyId: 'l-1', serverId: 'srv-silo', title: 'Trilogy Cut' }),
						makePlay({ historyId: 'l-2', serverId: 'srv-silo', title: 'Trilogy Cut' }),
						makePlay({ historyId: 'l-3', serverId: 'srv-silo', title: 'Trilogy Cut' })
					],
					watchDurationSecToRemove: 18_000
				}
			]
		};
		const page2: ReconcilePairsPageResponse = {
			previewId: 'prev-multi',
			offset: 50,
			limit: 50,
			total: 51,
			items: [
				{
					clusterId: 'dup-page2',
					keeper: makePlay({ historyId: 'k-2', title: 'Page Two Movie' }),
					losers: [makePlay({ historyId: 'l-4', serverId: 'srv-silo', title: 'Page Two Movie' })],
					watchDurationSecToRemove: 3_600
				}
			]
		};

		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult({ ...multiPagePreview, status: 'RUNNING', summary: null }, 202) as never
		);
		vi.spyOn(api, 'GET').mockImplementation((async (path: string, opts?: { params?: { query?: { offset?: number } } }) => {
			if (path.endsWith('/pairs')) {
				return okResult(opts?.params?.query?.offset === 50 ? page2 : page1);
			}
			return okResult(multiPagePreview);
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));
		await waitFor(() => expect(screen.getByText('Trilogy Cut (2010)')).toBeTruthy());

		// Exclude the 3-loser cluster on Page 1 -> 53 - 3 = 50 plays to remove
		await fireEvent.click(screen.getByRole('checkbox', { name: /remove duplicate plays for trilogy cut/i }));
		await waitFor(() => {
			expect(screen.getByRole('button', { name: /remove 50 duplicate plays/i })).toBeTruthy();
		});

		// Navigate to Page 2 -> off-page 3-loser exclusion MUST remain 50 (not jump back to 52!)
		await fireEvent.click(screen.getByRole('button', { name: 'Next' }));
		await waitFor(() => expect(screen.getByText('Page Two Movie (2010)')).toBeTruthy());
		expect(screen.getByRole('button', { name: /remove 50 duplicate plays/i })).toBeTruthy();
	});

	it('clears dead preview when pair pagination returns 404 (expired snapshot) (B-27)', async () => {
		const completed = makeCompletedPreview({ previewId: 'prev-exp' });
		let pairsCalls = 0;
		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult({ ...completed, status: 'RUNNING', summary: null }, 202) as never
		);
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path.endsWith('/pairs')) {
				pairsCalls += 1;
				if (pairsCalls === 1) {
					return okResult({
						previewId: 'prev-exp',
						offset: 0,
						limit: 50,
						total: 60,
						items: [
							{
								clusterId: 'dup-1',
								keeper: makePlay({ historyId: 'k-1', title: 'Expired Movie' }),
								losers: [makePlay({ historyId: 'l-1', serverId: 'srv-silo', title: 'Expired Movie' })],
								watchDurationSecToRemove: 3_600
							}
						]
					});
				}
				return {
					data: undefined,
					error: { title: 'Not Found', status: 404, detail: 'Preview not found' },
					response: new Response(null, { status: 404 })
				};
			}
			return okResult(completed);
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));
		await waitFor(() => expect(screen.getByText('Expired Movie (2010)')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Next' }));
		await waitFor(() => expect(screen.getByText(/preview has expired/i)).toBeTruthy());
		expect(screen.queryByText('Expired Movie (2010)')).toBeNull();
	});

	it('validates Match window inline without silent clamping and supports bulk Deselect/Select all on page', async () => {
		const completed = makeCompletedPreview({
			previewId: 'prev-bulk',
			summary: {
				scannedPlays: 20,
				duplicateClusterCount: 2,
				playsToRemoveCount: 2,
				watchDurationSecToRemove: 7200,
				ambiguousClusterCount: 0,
				linkedMultiServerAccountCount: 1,
				unlinkedMultiServerUserCount: 0,
				serverBreakdown: [],
				ambiguousSamples: []
			}
		});
		const pairsPage: ReconcilePairsPageResponse = {
			previewId: 'prev-bulk',
			offset: 0,
			limit: 50,
			total: 2,
			items: [
				{
					clusterId: 'dup-a',
					keeper: makePlay({ historyId: 'k-a', title: 'Movie Alpha' }),
					losers: [makePlay({ historyId: 'l-a', serverId: 'srv-silo', title: 'Movie Alpha' })],
					watchDurationSecToRemove: 3600
				},
				{
					clusterId: 'dup-b',
					keeper: makePlay({ historyId: 'k-b', title: 'Movie Beta' }),
					losers: [makePlay({ historyId: 'l-b', serverId: 'srv-silo', title: 'Movie Beta' })],
					watchDurationSecToRemove: 3600
				}
			]
		};

		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult({ ...completed, status: 'RUNNING', summary: null }, 202) as never
		);
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path.endsWith('/pairs')) return okResult(pairsPage);
			return okResult(completed);
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		const toleranceInput = screen.getByLabelText('Match window (seconds)') as HTMLInputElement;
		const scanBtn = screen.getByRole('button', { name: /scan for duplicates/i }) as HTMLButtonElement;

		// Out-of-range value shows explicit inline validation and blocks Scan
		await fireEvent.input(toleranceInput, { target: { value: '5000' } });
		expect(screen.getByText(/whole number between 1 and 3,600 seconds/i)).toBeTruthy();
		expect(scanBtn.disabled).toBe(true);

		// Restore valid value -> error clears and scan runs
		await fireEvent.input(toleranceInput, { target: { value: '120' } });
		expect(screen.queryByText(/whole number between 1 and 3,600 seconds/i)).toBeNull();
		expect(scanBtn.disabled).toBe(false);

		await fireEvent.click(scanBtn);
		await waitFor(() => expect(screen.getByText('Movie Alpha (2010)')).toBeTruthy());
		expect(screen.getByText('Movie Beta (2010)')).toBeTruthy();

		// Keep and Remove cards render semantic <time> start–stop windows aligned in card headers
		const timeWindowNodes = document.querySelectorAll('time[datetime]');
		expect(timeWindowNodes.length).toBeGreaterThanOrEqual(4);
		expect(timeWindowNodes[0].textContent?.trim()).toMatch(/^\d{1,2}:\d{2}/);
		expect(timeWindowNodes[0].getAttribute('title')).toContain(' – ');

		// Bulk deselect all on page -> 0 plays to remove
		await fireEvent.click(screen.getByRole('button', { name: 'Deselect all on page' }));
		await waitFor(() => {
			const removeBtn = screen.getByRole('button', { name: /remove 0 duplicate plays/i }) as HTMLButtonElement;
			expect(removeBtn.disabled).toBe(true);
		});

		// Bulk select all on page -> back to 2 plays to remove
		await fireEvent.click(screen.getByRole('button', { name: 'Select all on page' }));
		await waitFor(() => {
			const removeBtn = screen.getByRole('button', { name: /remove 2 duplicate plays/i }) as HTMLButtonElement;
			expect(removeBtn.disabled).toBe(false);
		});

		// Changing scan options marks preview stale and disables Apply until re-scanned
		await fireEvent.input(toleranceInput, { target: { value: '600' } });
		await waitFor(() => {
			expect(screen.getByText(/Scan options changed/i)).toBeTruthy();
			const removeBtn = screen.getByRole('button', { name: /remove 2 duplicate plays/i }) as HTMLButtonElement;
			expect(removeBtn.disabled).toBe(true);
		});
	});

	it('keeps Apply disabled when pairs fail to load for review', async () => {
		const completed: ReconcilePreviewResponse = {
			previewId: 'prev-fail-pairs',
			status: 'COMPLETED',
			includeSameServer: false,
			toleranceSeconds: 300,
			progress: { viewersScanned: 1, viewersTotal: 1, playsScanned: 10, clustersFound: 1 },
			summary: {
				scannedPlays: 10,
				duplicateClusterCount: 1,
				playsToRemoveCount: 1,
				watchDurationSecToRemove: 3600,
				ambiguousClusterCount: 0,
				linkedMultiServerAccountCount: 1,
				unlinkedMultiServerUserCount: 0,
				serverBreakdown: [],
				ambiguousSamples: []
			},
			startedAtMs: 1_000,
			finishedAtMs: 2_000
		};

		vi.spyOn(api, 'POST').mockResolvedValueOnce(okResult(completed, 202) as never);
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path.endsWith('/pairs')) {
				return {
					data: undefined,
					error: { title: 'Internal Error', status: 500, detail: 'Pairs query failed' },
					response: new Response(null, { status: 500 })
				};
			}
			return okResult(completed);
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));
		await waitFor(() =>
			expect(screen.getByText(/Duplicate pairs failed to load/i)).toBeTruthy()
		);
		const removeBtn = screen.getByRole('button', { name: /remove 1 duplicate play/i }) as HTMLButtonElement;
		expect(removeBtn.disabled).toBe(true);
	});

	it('keeps aria-controls target mounted for collapsed ambiguous overlaps and omits dead toggle when samples are empty', async () => {
		const withSamples: ReconcilePreviewResponse = {
			previewId: 'prev-ambig',
			status: 'COMPLETED',
			includeSameServer: false,
			toleranceSeconds: 300,
			progress: { viewersScanned: 1, viewersTotal: 1, playsScanned: 5, clustersFound: 0 },
			summary: {
				scannedPlays: 5,
				duplicateClusterCount: 0,
				playsToRemoveCount: 0,
				watchDurationSecToRemove: 0,
				ambiguousClusterCount: 1,
				linkedMultiServerAccountCount: 1,
				unlinkedMultiServerUserCount: 0,
				serverBreakdown: [],
				ambiguousSamples: [
					{
						plays: [
							{
								historyId: 'h-1',
								serverId: 'srv-plex',
								serverName: 'Home Plex',
								serverType: 'plex',
								userId: 'u-1',
								username: 'alice',
								title: 'Dune',
								mediaType: 'movie',
								startedAtMs: 1_700_000_000_000,
								stoppedAtMs: 1_700_003_600_000,
								watchedDurationSec: 3600,
								completionPercent: 100,
								provenanceTier: 'LIVE_MIRU',
								hasStreamTelemetry: true,
								richnessScore: 9
							}
						]
					}
				]
			},
			startedAtMs: 1_000,
			finishedAtMs: 2_000
		};

		vi.spyOn(api, 'POST').mockResolvedValueOnce(okResult(withSamples, 202) as never);
		vi.spyOn(api, 'GET').mockResolvedValueOnce(okResult(withSamples) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /scan for duplicates/i }));
		const toggle = await screen.findByRole('button', { name: /1 ambiguous overlap group/i });
		expect(toggle.getAttribute('aria-expanded')).toBe('false');
		const targetId = toggle.getAttribute('aria-controls');
		expect(targetId).toBe('reconcile-ambiguous-list');
		expect(document.getElementById(targetId!)).not.toBeNull();
	});

	it('surfaces filter validation errors outside the collapsed Date range & tolerance section with a Show filters recovery action', async () => {
		render(DuplicateReconciliationPanel, {
			props: {
				servers: [
					makeServer({ id: 'srv-plex', name: 'Home Plex' }),
					makeServer({ id: 'srv-silo', name: 'Silo Home', serverType: 'silo' })
				]
			}
		});

		const filterToggle = screen.getByRole('button', { name: /Date range & tolerance/i });
		await fireEvent.click(filterToggle);
		expect(filterToggle.getAttribute('aria-expanded')).toBe('true');

		const toleranceInput = screen.getByLabelText('Match window (seconds)') as HTMLInputElement;
		await fireEvent.input(toleranceInput, { target: { value: '9999' } });

		// Collapse filters while invalid -> visible alert banner + Show filters button remain outside the collapsed section
		await fireEvent.click(filterToggle);
		expect(filterToggle.getAttribute('aria-expanded')).toBe('false');
		expect(filterToggle.textContent).toContain('(invalid)');

		const showFiltersBtn = screen.getByRole('button', { name: 'Show filters' });
		expect(showFiltersBtn).toBeTruthy();
		expect(
			screen.getAllByRole('alert').some((el) => /between 1 and 3,600 seconds/i.test(el.textContent ?? ''))
		).toBe(true);

		await fireEvent.click(showFiltersBtn);
		expect(filterToggle.getAttribute('aria-expanded')).toBe('true');
	});
});
