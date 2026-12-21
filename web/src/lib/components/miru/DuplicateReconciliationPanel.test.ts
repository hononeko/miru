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
});
