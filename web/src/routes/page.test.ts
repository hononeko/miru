import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	ActiveStreamDto,
	ClientStatsResponse,
	HeatmapStatsResponse,
	OverviewStatsResponse
} from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import LiveActivityPage from './+page.svelte';

function makeStream(sessionKey: string, ratingKey: string, title: string): ActiveStreamDto {
	return {
		serverId: 'srv-1',
		sessionKey,
		sessionId: sessionKey,
		user: { id: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', avatarUrl: null },
		media: {
			ratingKey,
			mediaType: 'episode',
			title,
			grandparentTitle: 'Archer (2009)',
			parentIndex: 6,
			mediaIndex: 11,
			year: 2015,
			thumbUrl: null,
			librarySectionKey: '2',
			durationMs: 1_291_000
		},
		player: { name: 'cachy-stardust', platform: 'Linux', product: 'Plezy', location: 'lan' },
		technical: {
			streamDecision: 'direct_play',
			hwTranscode: false,
			videoCodec: 'hevc',
			audioCodec: 'ac3',
			videoResolution: '1080p',
			bandwidthKbps: 8_300,
			throttled: false
		},
		state: 'playing',
		viewOffsetMs: 479_000,
		progressPercent: 37,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_005_000,
		pausedDurationSec: 0
	};
}

function makeOverview(): OverviewStatsResponse {
	const days = Array.from({ length: 20 }, (_, i) => {
		const date = i === 0 ? '2026-10-30' : `2026-11-${String(i).padStart(2, '0')}`;
		const isPeak = i === 18;
		return {
			date,
			playCount: isPeak ? 5 : 1,
			watchDurationSec: isPeak ? 5_400 : 1_200,
			media: [
				{
					ratingKey: isPeak ? 'rk-archer' : `rk-${i}`,
					mediaType: isPeak ? 'show' : 'movie',
					title: isPeak ? 'Archer (2009)' : `Movie ${i}`,
					playCount: isPeak ? 4 : 1,
					watchDurationSec: isPeak ? 4_200 : 1_200,
					users: isPeak ? ['Vehkiya', 'Alice'] : ['Vehkiya']
				}
			],
			users: isPeak
				? [
						{ userId: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', deactivated: false, playCount: 3, watchDurationSec: 3_600 },
						{ userId: 'u-2', username: 'alice', displayName: 'Alice', deactivated: false, playCount: 2, watchDurationSec: 1_800 }
					]
				: [{ userId: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', deactivated: false, playCount: 1, watchDurationSec: 1_200 }]
		};
	});
	return {
		range: '30d',
		fromMs: 1_700_000_000_000,
		totalPlays: 24,
		totalWatchDurationSec: 28_200,
		activeUsers: 2,
		playsPerDay: days,
		topMovies: [],
		topShows: [],
		decisionBreakdown: {
			directPlay: 24,
			directStream: 0,
			transcode: 0,
			hwTranscode: 0,
			total: 24,
			directPlayPercent: 100,
			directStreamPercent: 0,
			transcodePercent: 0,
			hwTranscodePercent: 0
		}
	};
}

const emptyClients: ClientStatsResponse = {
	range: '30d',
	fromMs: 1_700_000_000_000,
	totalPlays: 24,
	totalWatchDurationSec: 28_200,
	transcodeOrRemuxPlays: 0,
	players: [{ name: 'Plezy', playCount: 24, watchDurationSec: 28_200, percent: 100 }],
	platforms: [],
	videoCodecs: [],
	audioCodecs: [],
	transcodeReasons: []
};

const emptyHeatmap: HeatmapStatsResponse = {
	range: '7d',
	fromMs: 1_700_000_000_000,
	totalPlays: 24,
	totalWatchDurationSec: 28_200,
	maxCellPlays: 0,
	maxCellWatchDurationSec: 0,
	peakDayName: null,
	peakHour: null,
	cells: []
};

describe('Live Activity page fixes', () => {
	beforeEach(() => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		streamsStore.streams = [];
		streamsStore.lastUpdatedAtMs = null;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: makeOverview(), response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					configured: true,
					connected: true,
					credentialSource: 'OAUTH'
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		streamsStore.streams = [];
		streamsStore.lastUpdatedAtMs = null;
		streamsStore.lastEventAtMs = null;
		streamsStore.status = 'offline';
		authStore.principal = null;
	});

	it('shows integrated Stream Delivery breakdown inside Live metrics for even active stream counts', () => {
		streamsStore.streams = [
			makeStream('s-1', 'rk-1', 'Ep 1'),
			makeStream('s-2', 'rk-2', 'Ep 2')
		];

		render(LiveActivityPage);

		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		const deliveryHeading = screen.getByRole('heading', { name: 'Stream Delivery' });
		expect(liveMetrics.contains(deliveryHeading)).toBe(true);
		expect(liveMetrics.textContent).toContain('Direct Play');
	});

	it('says plainly when it is not receiving live updates, and how old the streams it shows are', async () => {
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();

		render(LiveActivityPage);

		const header = screen.getByTestId('live-page-connection');
		expect(header.dataset.status).toBe('connected');
		expect(header.textContent).toContain('Live');
		expect(screen.queryByTestId('live-stale-notice')).toBeNull();
		expect(document.querySelector('article')?.dataset.stale).toBeUndefined();

		streamsStore.lastEventAtMs = Date.now() - 41_000;
		streamsStore.status = 'reconnecting';

		const notice = await waitFor(() => screen.getByTestId('live-stale-notice'));
		// Static status heading carries role="status" so the 1 Hz age counter outside it doesn't spam screen readers
		expect(notice.getAttribute('role')).toBeNull();
		const statusRegion = notice.querySelector('[role="status"]');
		expect(statusRegion?.textContent).toContain('Not receiving live updates');
		expect(statusRegion?.textContent).not.toMatch(/\d+s ago/);
		expect(notice.textContent).toMatch(/what was playing 4[1-3]s ago/);
		expect(header.textContent).toContain('Reconnecting');
		expect(header.textContent).toMatch(/Last update 4[1-3]s ago/);
		expect(document.querySelector('article')?.dataset.stale).toBe('true');

		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		await waitFor(() => expect(screen.queryByTestId('live-stale-notice')).toBeNull());
	});

	async function terminateFirstStream() {
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				sessionId: 's-1',
				sessionKey: 's-1',
				reason: 'Maintenance',
				auditEventId: 'aud-1',
				terminatedAtMs: 1_700_000_010_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: /^Terminate$/ }));
		await fireEvent.click(await screen.findByRole('button', { name: 'Terminate Stream' }));
		await waitFor(() => {
			expect(screen.getByRole('status').textContent).toContain('Termination requested for');
		});
	}

	it('reports a termination as requested only until the stream stops', async () => {
		const stream = makeStream('s-1', 'rk-1', 'Ep 1');
		streamsStore.streams = [stream];
		render(LiveActivityPage);

		await terminateFirstStream();
		expect(screen.getByRole('status').textContent).toContain('Vehkiya — Ep 1');
		expect(screen.getByRole('button', { name: 'Terminating…' })).toHaveProperty('disabled', true);

		streamsStore.applyStopped({
			timestampMs: 1_700_000_020_000,
			serverId: 'srv-1',
			sessionKey: 's-1',
			ratingKey: 'rk-1',
			userId: 'u-1',
			reason: 'explicit_stop',
			mergedIntoHistory: false,
			stream
		});
		await waitFor(() => {
			expect(screen.queryByRole('status')).toBeNull();
		});
	});

	it('offers to terminate again when the stream is still active a minute later', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		try {
			streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
			render(LiveActivityPage);

			await terminateFirstStream();
			await vi.advanceTimersByTimeAsync(60_000);

			expect(screen.getByRole('alert').textContent).toContain('Still active:');
			expect(screen.queryByRole('status')).toBeNull();
			expect(screen.getByRole('button', { name: /^Terminate$/ })).toHaveProperty('disabled', false);
		} finally {
			vi.useRealTimers();
		}
	});

	it('renders full Plays Per Day history with click popover breakdown and places Viewing Heatmap at bottom', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		render(LiveActivityPage);

		await waitFor(() => {
			expect(screen.getByRole('button', { name: /2026-10-30: 1 play/ })).toBeTruthy();
		});

		const peakBar = screen.getByRole('button', { name: /2026-11-18: 5 plays/ });
		await fireEvent.click(peakBar);

		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getByText('Played Media')).toBeTruthy();
		});

		const mediaBtn = screen.getByRole('button', { name: /Archer \(2009\)/ });
		await fireEvent.click(mediaBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-archer', { preferSeries: true });

		// Viewing Heatmap sits below Top Players & Apps at the bottom of the page.
		const playersHeading = screen.getByRole('heading', { name: 'Top Players & Apps' });
		const heatmapHeading = screen.getByRole('heading', { name: 'Viewing Heatmap (7d)' });
		expect(
			Boolean(playersHeading.compareDocumentPosition(heatmapHeading) & Node.DOCUMENT_POSITION_FOLLOWING)
		).toBe(true);
	});

	it('allows admins to open Terminate sheet, fill preset/custom reason, submit, and shows error or confirmation', async () => {
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				sessionId: 's-1',
				sessionKey: 's-1',
				reason: 'Custom maintenance stop',
				auditEventId: 'aud-1',
				terminatedAtMs: Date.now()
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(LiveActivityPage);

		const terminateBtn = screen.getByRole('button', { name: 'Terminate' });
		await fireEvent.click(terminateBtn);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Terminate Active Stream' })).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Maintenance' }));
		const textarea = screen.getByPlaceholderText(/Optional message shown/i) as HTMLTextAreaElement;
		expect(textarea.value).toContain('maintenance');

		await fireEvent.input(textarea, { target: { value: 'Custom maintenance stop' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Terminate Stream' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/streams/{sessionId}/terminate', {
				params: { path: { sessionId: 's-1' } },
				body: { reason: 'Custom maintenance stop' }
			});
			expect(screen.getByRole('status').textContent).toContain('Termination requested for Vehkiya');
			expect(screen.getByRole('button', { name: 'Terminating…' })).toBeTruthy();
		});
	});

	it('displays RFC 7807 error inside Terminate sheet and hides Terminate buttons for USER role', async () => {
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
		vi.spyOn(api, 'POST').mockResolvedValueOnce({
			error: {
				type: 'https://miru.hononeko.app/errors/upstream-unavailable',
				title: 'Upstream Unavailable',
				status: 502,
				detail: 'Plex server is unavailable'
			},
			response: new Response(null, { status: 502 })
		} as never);

		render(LiveActivityPage);

		await fireEvent.click(screen.getByRole('button', { name: 'Terminate' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Terminate Stream' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Plex server is unavailable');
		});

		cleanup();
		authStore.principal = {
			accountId: 'acc-2',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(LiveActivityPage);
		expect(screen.getByRole('heading', { name: 'Archer (2009)' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Terminate' })).toBeNull();
	});

	it('renders unified linked viewer in Plays Per Day legend and bar popover across servers', async () => {
		const unifiedOverview: OverviewStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 5,
			totalWatchDurationSec: 5_400,
			activeUsers: 2,
			playsPerDay: [
				{
					date: '2026-11-18',
					playCount: 5,
					watchDurationSec: 5_400,
					media: [
						{
							ratingKey: 'rk-dune',
							mediaType: 'movie',
							title: 'Dune',
							playCount: 5,
							watchDurationSec: 5_400,
							users: ['Elena']
						}
					],
					users: [
						{ userId: 'acc-elena', username: 'elena', displayName: 'Elena', deactivated: false, playCount: 4, watchDurationSec: 4_200 },
						{ userId: 'u-bob', username: 'bob', displayName: 'Bob', deactivated: false, playCount: 1, watchDurationSec: 1_200 }
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 5,
				directStream: 0,
				transcode: 0,
				hwTranscode: 0,
				total: 5,
				directPlayPercent: 100,
				directStreamPercent: 0,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: unifiedOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(LiveActivityPage);

		const rangeGroup = screen.getByRole('radiogroup', { name: 'Time range' });
		expect(Array.from(rangeGroup.querySelectorAll('[role="radio"]'), (el) => el.textContent?.trim())).toEqual([
			'7d',
			'30d',
			'90d'
		]);

		await waitFor(() => {
			expect(screen.getByText('5 plays · 2 active users')).toBeTruthy();
		});

		// Clean single-tone bars by default; viewer legend appears when toggled on
		expect(screen.queryByRole('group', { name: 'Highlight viewer' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'By viewer' }));
		await waitFor(() => {
			expect(screen.getAllByText('Elena').length).toBeGreaterThanOrEqual(1);
			expect(screen.getAllByText('Bob').length).toBeGreaterThanOrEqual(1);
		});

		const bar = screen.getByRole('button', { name: /2026-11-18: 5 plays/ });
		await fireEvent.click(bar);

		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getByText('Played Media')).toBeTruthy();
			expect(screen.getAllByText('5 plays · 1h 30m').length).toBeGreaterThanOrEqual(1);
			expect(screen.getAllByText('Elena').length).toBeGreaterThanOrEqual(2);
			expect(screen.getAllByText('4').length).toBeGreaterThanOrEqual(1);
		});
	});

	it('labels a viewer who lost access to the server as deactivated in the legend and the day popover', async () => {
		const overview: OverviewStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 3,
			totalWatchDurationSec: 3_600,
			activeUsers: 2,
			playsPerDay: [
				{
					date: '2026-11-18',
					playCount: 3,
					watchDurationSec: 3_600,
					media: [],
					users: [
						{ userId: 'u-yuki', username: 'yuki', displayName: 'Yuki', deactivated: false, playCount: 2, watchDurationSec: 2_400 },
						{ userId: 'u-old', username: 'old_roommate', displayName: 'Old Roommate', deactivated: true, playCount: 1, watchDurationSec: 1_200 }
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 3,
				directStream: 0,
				transcode: 0,
				hwTranscode: 0,
				total: 3,
				directPlayPercent: 100,
				directStreamPercent: 0,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: overview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(LiveActivityPage);

		await waitFor(() => expect(screen.getByRole('button', { name: 'By viewer' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'By viewer' }));
		await waitFor(() => expect(screen.getAllByText('Old Roommate (deactivated)').length).toBeGreaterThanOrEqual(1));
		await fireEvent.click(screen.getByRole('button', { name: /2026-11-18: 3 plays/ }));
		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getAllByText('Old Roommate (deactivated)').length).toBeGreaterThanOrEqual(2);
			expect(screen.queryByText('Yuki (deactivated)')).toBeNull();
		});
		expect(screen.getByTestId('page-header').textContent).not.toMatch(/SSE|telemetry/i);
	});

	it('shows dashes and "No plays yet" on empty Direct Play and Watch Time KPIs without 0.0% or Remux jargon', async () => {
		const emptyOverview: OverviewStatsResponse = {
			range: '30d',
			fromMs: Date.parse('2024-05-17T00:00:00Z'),
			totalPlays: 0,
			totalWatchDurationSec: 0,
			activeUsers: 0,
			playsPerDay: [],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 0,
				directStream: 0,
				transcode: 0,
				hwTranscode: 0,
				total: 0,
				directPlayPercent: 0,
				directStreamPercent: 0,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: emptyOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(LiveActivityPage);

		await waitFor(() => expect(screen.getAllByText('No plays yet').length).toBeGreaterThanOrEqual(2));
		expect(container.textContent).not.toMatch(/(?<!\d)0\.0%/);
		expect(container.textContent).not.toMatch(/\bRemux\b/i);
	});

	it('fills sparse 30d Plays Per Day with zero-play days and uses singular pluralisation with Direct Stream copy', async () => {
		const sparseOverview: OverviewStatsResponse = {
			range: '30d',
			fromMs: Date.parse('2024-05-17T00:00:00Z'),
			totalPlays: 1,
			totalWatchDurationSec: 1_800,
			activeUsers: 1,
			playsPerDay: [
				{
					date: '2024-06-15',
					playCount: 1,
					watchDurationSec: 1_800,
					media: [
						{
							ratingKey: 'rk-1',
							mediaType: 'movie',
							title: 'Spirited Away',
							playCount: 1,
							watchDurationSec: 1_800,
							users: ['Vehkiya']
						}
					],
					users: [
						{
							userId: 'u-1',
							username: 'vehkiya',
							displayName: 'Vehkiya',
							deactivated: false,
							playCount: 1,
							watchDurationSec: 1_800
						}
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 0,
				directStream: 1,
				transcode: 0,
				hwTranscode: 0,
				total: 1,
				directPlayPercent: 0,
				directStreamPercent: 100,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: sparseOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(LiveActivityPage);

		await waitFor(() => expect(screen.getByText('1 play · 1 active user')).toBeTruthy());
		expect(container.textContent).toContain('1 Direct Stream');
		expect(container.textContent).not.toContain('Remux');

		// Zero-play days within the 30d window are filled and clickable
		const zeroDayButton = screen.getByRole('button', { name: /2024-05-17: 0 plays/ });
		await fireEvent.click(zeroDayButton);
		await waitFor(() => expect(screen.getByText('No plays recorded')).toBeTruthy());
	});

	it('shows Offline on the Live Activity header badge when all configured servers are down without triggering SSE stall notice', async () => {
		try {
			streamsStore.status = 'connected';
			streamsStore.lastEventAtMs = Date.now();
			serversStore.applyServers([
				{
					id: 'srv-plex',
					name: 'Home Plex',
					serverType: 'plex',
					configured: true,
					reachable: false,
					websocketEnabled: true,
					websocketState: 'BACKOFF'
				},
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: false,
					websocketEnabled: true,
					websocketState: 'BACKOFF'
				}
			]);

			render(LiveActivityPage);

			const badge = screen.getByTestId('live-page-connection');
			expect(badge.textContent?.trim()).toBe('Offline');
			expect(badge.querySelector('[data-badge="status"]')?.className).toContain('text-danger');
			expect(screen.queryByTestId('live-stale-notice')).toBeNull();
		} finally {
			serversStore.reset();
		}
	});

	it('renders up to 5 Top Watched entries with share bars (without posters) and opens MediaDetailsModal on click', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const overviewWithTop: OverviewStatsResponse = {
			...makeOverview(),
			topShows: [
				{
					ratingKey: 'rk-sev',
					title: 'Severance',
					playCount: 6,
					watchDurationSec: 21_600,
					thumbUrl: '/api/v1/media/rk-sev/thumb'
				},
				{
					ratingKey: 'rk-andor',
					title: 'Andor',
					playCount: 5,
					watchDurationSec: 18_000,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-shogun',
					title: 'Shogun',
					playCount: 4,
					watchDurationSec: 14_400,
					thumbUrl: null
				}
			],
			topMovies: [
				{
					ratingKey: 'rk-dune',
					title: 'Dune',
					playCount: 3,
					watchDurationSec: 9_000,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-akira',
					title: 'Akira',
					playCount: 2,
					watchDurationSec: 7_200,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-sixth',
					title: 'Overflow Sixth',
					playCount: 1,
					watchDurationSec: 1_800,
					thumbUrl: null
				}
			]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: overviewWithTop, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: emptyClients, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: emptyHeatmap, response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(LiveActivityPage);

		const showBtn = await screen.findByRole('button', { name: /Severance/ });
		expect(showBtn.getAttribute('title')).toBe('View details for Severance');
		expect(container.querySelector('img[src="/api/v1/media/rk-sev/thumb"]')).toBeNull();
		expect(screen.getByText('05')).toBeTruthy();
		expect(screen.getByRole('button', { name: /Akira/ })).toBeTruthy();
		expect(screen.queryByText('Overflow Sixth')).toBeNull();

		await fireEvent.click(showBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-sev', { preferSeries: true });

		const movieBtn = screen.getByRole('button', { name: /Dune/ });
		await fireEvent.click(movieBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-dune', { preferSeries: false });
	});
});
