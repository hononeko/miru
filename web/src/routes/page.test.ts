import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	ActiveStreamDto,
	HistoryItemDto,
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

function makeHistoryItem(id: string, title: string, overrides: Partial<HistoryItemDto> = {}): HistoryItemDto {
	return {
		id,
		serverId: 'srv-1',
		userId: 'u-1',
		username: 'vehkiya',
		displayName: 'Vehkiya',
		userDeactivated: false,
		ratingKey: `rk-${id}`,
		mediaType: 'movie',
		title,
		thumbUrl: `/api/v1/media/rk-${id}/thumb`,
		durationMs: 7_200_000,
		viewOffsetMs: 7_200_000,
		watchedDurationSec: 5_400,
		pausedDurationSec: 0,
		completionPercent: 100,
		isWatched: true,
		streamDecision: 'direct_play',
		hwTranscode: false,
		startedAtMs: 1_700_000_000_000,
		stoppedAtMs: 1_700_005_400_000,
		...overrides
	};
}

function makeOverview(): OverviewStatsResponse {
	return {
		range: '30d',
		fromMs: 1_700_000_000_000,
		totalPlays: 24,
		totalWatchDurationSec: 28_200,
		activeUsers: 2,
		playsPerDay: [],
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

describe('Live Activity page', () => {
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
			if (url === '/api/v1/history') {
				return {
					data: { items: [], page: 1, pageSize: 5, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/overview') {
				return { data: makeOverview(), response: new Response(null, { status: 200 }) };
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
		serversStore.reset();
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

	it('shows Offline on the Live Activity header badge when all configured servers are down without triggering SSE stall notice', async () => {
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
	});

	it('renders Recently Watched with link to /history and does not render historical analytics charts on Live Activity', async () => {
		const stream = makeStream('s-1', 'rk-live', 'Ep 1');
		streamsStore.streams = [stream];
		serversStore.applyServers([
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		]);

		let historyFetches = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/history') {
				historyFetches += 1;
				return {
					data: {
						items:
							historyFetches === 1
								? [makeHistoryItem('h-1', 'Spirited Away'), makeHistoryItem('h-2', 'Dune')]
								: [
										makeHistoryItem('h-3', 'Archer Finale'),
										makeHistoryItem('h-1', 'Spirited Away'),
										makeHistoryItem('h-2', 'Dune')
									],
						page: 1,
						pageSize: 5,
						totalCount: 2,
						totalPages: 1
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/overview') {
				return { data: makeOverview(), response: new Response(null, { status: 200 }) };
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(LiveActivityPage);

		expect(await screen.findByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		expect(await screen.findByText('Spirited Away')).toBeTruthy();
		expect(screen.getByText('Dune')).toBeTruthy();
		expect(container.querySelector('img[src="/api/v1/media/rk-h-1/thumb?serverId=srv-1"]')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe('/history');

		// Full historical charts live in /history, not on /
		expect(screen.queryByRole('heading', { name: 'Activity Overview' })).toBeNull();
		expect(screen.queryByRole('heading', { name: /Viewing Heatmap/ })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Top Players & Apps' })).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Time range' })).toBeNull();
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/clients', expect.anything());
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/heatmap', expect.anything());

		// Selecting a server preserves serverId on the Analytics & History link
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		await waitFor(() => {
			expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe(
				'/history?serverId=srv-jf'
			);
			expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
				params: {
					query: {
						page: 1,
						pageSize: 5,
						sortBy: 'stopped_at',
						sortDir: 'desc',
						serverId: 'srv-jf'
					}
				}
			});
		});

		// Stopping an active stream refreshes Recently Watched & Top Watched
		const historyCallCount = () =>
			(getSpy.mock.calls as unknown as Array<[string]>).filter(([u]) => u === '/api/v1/history').length;
		const countBeforeStop = historyCallCount();
		streamsStore.applyStopped({
			timestampMs: 1_700_000_020_000,
			serverId: 'srv-1',
			sessionKey: 's-1',
			ratingKey: 'rk-live',
			userId: 'u-1',
			reason: 'explicit_stop',
			mergedIntoHistory: true,
			stream
		});
		await waitFor(() => {
			expect(screen.getByText('Archer Finale')).toBeTruthy();
			expect(historyCallCount()).toBeGreaterThan(countBeforeStop);
		});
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
			if (url === '/api/v1/history') {
				return {
					data: { items: [], page: 1, pageSize: 5, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/overview') {
				return { data: overviewWithTop, response: new Response(null, { status: 200 }) };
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
