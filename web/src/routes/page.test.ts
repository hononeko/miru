import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	ActiveStreamDto,
	HistoryItemDto
} from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import { clearRouteCache } from '$lib/routeCache';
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
		streamsStore.status = 'connected';
		streamsStore.lastUpdatedAtMs = null;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/history') {
				return {
					data: { items: [], page: 1, pageSize: 6, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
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
		clearRouteCache();
		serversStore.reset();
		streamsStore.streams = [];
		streamsStore.status = 'connected';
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
		// Hoisted above LiveSummaryCard so stale telemetry is flagged before KPI numbers
		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		expect(
			Boolean(notice.compareDocumentPosition(liveMetrics) & Node.DOCUMENT_POSITION_FOLLOWING)
		).toBe(true);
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
		await fireEvent.click(
			await screen.findByRole('button', { name: 'Terminate Stream' }, { timeout: 5_000 })
		);
		await waitFor(() => {
			expect(screen.getByTestId('stream-card-termination-status').textContent).toContain(
				'Termination sent — waiting for client check-in.'
			);
		});
	}

	it('keeps pending termination feedback inline on StreamCard and reserves the top banner for the Stopped toast', async () => {
		const stream = makeStream('s-1', 'rk-1', 'Ep 1');
		streamsStore.streams = [stream];
		render(LiveActivityPage);

		await terminateFirstStream();
		// Pending state stays inline on StreamCard with no duplicate top notice
		const inlineStatus = screen.getByTestId('stream-card-termination-status');
		expect(inlineStatus.getAttribute('role')).toBe('status');
		expect(screen.queryByText(/Termination requested for/)).toBeNull();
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
			expect(screen.queryByTestId('stream-card-termination-status')).toBeNull();
			expect(screen.getByTestId('termination-completed-notice').textContent).toContain(
				'Stopped Vehkiya — Ep 1'
			);
			expect(screen.getByTestId('live-streams-announcer').textContent).toContain(
				'Stopped Vehkiya — Ep 1'
			);
		});
	});

	it('switches the StreamCard button to Send again when overdue and disables sheet submit if browser goes offline or stream stops', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		try {
			streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
			render(LiveActivityPage);

			await terminateFirstStream();
			await vi.advanceTimersByTimeAsync(60_000);

			const inlineAlert = screen.getByTestId('stream-card-termination-status');
			expect(inlineAlert.getAttribute('role')).toBe('alert');
			expect(inlineAlert.textContent).toContain('Still active');
			expect(screen.queryByRole('button', { name: /^Terminate$/ })).toBeNull();
			const sendAgainBtn = screen.getByRole('button', { name: 'Send again' });
			expect(sendAgainBtn).toHaveProperty('disabled', false);

			// Clicking "Send again" on StreamCard reopens TerminateStreamSheet prefilled with the prior message
			await fireEvent.click(sendAgainBtn);
			const textarea = (await screen.findByPlaceholderText(/Optional message shown/i)) as HTMLTextAreaElement;
			expect(textarea.value).toBe('Maintenance');

			// Going offline while the sheet is open disables submission
			streamsStore.status = 'offline';
			await waitFor(() => {
				expect(screen.getByTestId('terminate-stream-offline').textContent).toContain('offline');
				expect(screen.getByRole('button', { name: 'Offline' })).toHaveProperty('disabled', true);
			});

			// Recovering online re-enables, and if the stream stops while the sheet is open submit disables with ended notice
			streamsStore.status = 'connected';
			streamsStore.streams = [];
			await waitFor(() => {
				expect(screen.getByTestId('terminate-stream-ended').textContent).toContain('already stopped');
				expect(screen.getByRole('button', { name: 'Stream Stopped' })).toHaveProperty('disabled', true);
			});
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
				params: { path: { sessionId: 's-1' }, query: { serverId: 'srv-1' } },
				body: { reason: 'Custom maintenance stop' }
			});
			expect(screen.getByTestId('stream-card-termination-status').textContent).toContain(
				'Termination sent'
			);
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
		await fireEvent.click(
			await screen.findByRole('button', { name: 'Terminate Stream' }, { timeout: 5_000 })
		);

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
		// Suppresses duplicate < md pill because AppShell's mobile top bar already displays global Offline
		expect(badge.className).toContain('hidden md:inline-flex');
		expect(badge.querySelector('[data-badge="status"]')?.className).toContain('text-danger');
		expect(screen.getByRole('heading', { level: 2, name: 'Active Streams' })).toBeTruthy();
		expect(screen.queryByRole('heading', { level: 2, name: 'Active Streams (0)' })).toBeNull();
		expect(screen.queryByTestId('live-stale-notice')).toBeNull();
		expect(screen.getByText('All media servers are offline')).toBeTruthy();
		expect(screen.queryByText('No active streams right now')).toBeNull();
		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		expect(liveMetrics.dataset.offline).toBe('true');
		expect(liveMetrics.textContent).toContain('unreachable');
		expect(screen.getByRole('link', { name: 'Check in Admin' }).getAttribute('href')).toBe('/admin');
	});

	it('scopes Live Activity ServerFilterBar to configured live servers so counts match the page subtitle', async () => {
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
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
			},
			{
				id: 'srv-silo',
				name: 'Archive Silo',
				serverType: 'jellyfin',
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			}
		]);

		render(LiveActivityPage);

		const filterGroup = await screen.findByRole('group', { name: 'Filter by media server' }, { timeout: 5_000 });
		expect(within(filterGroup).getByRole('button', { name: /Home Plex/ })).toBeTruthy();
		expect(within(filterGroup).getByRole('button', { name: /Studio Jellyfin/ })).toBeTruthy();
		expect(within(filterGroup).queryByRole('button', { name: /Archive Silo/ })).toBeNull();
	});

	it('surfaces a partial-outage banner hoisted above Live metrics and shows an explicit offline badge when filtered to the offline server', async () => {
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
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
				reachable: false,
				websocketEnabled: true,
				websocketState: 'BACKOFF'
			}
		]);

		render(LiveActivityPage);

		const badge = screen.getByTestId('live-page-connection');
		expect(badge.textContent?.trim()).toBe('Degraded');
		// Global Degraded matches AppShell's mobile top bar, so PageHeader suppresses the duplicate < md pill
		expect(badge.className).toContain('hidden md:inline-flex');
		const partialNotice = screen.getByTestId('live-partial-outage-notice');
		expect(partialNotice.textContent).toContain('Studio Jellyfin is offline');
		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		expect(
			Boolean(partialNotice.compareDocumentPosition(liveMetrics) & Node.DOCUMENT_POSITION_FOLLOWING)
		).toBe(true);

		await fireEvent.click(
			await screen.findByRole('button', { name: /Studio Jellyfin/ }, { timeout: 5_000 })
		);
		await waitFor(() => {
			expect(badge.textContent?.trim()).toBe('Offline');
			// Scoped Offline differs from AppShell's global Degraded, so it stays visible on < sm
			expect(badge.className).not.toContain('hidden sm:inline-flex');
			expect(badge.className).toContain('inline-flex');
			expect(screen.getByText('Studio Jellyfin is offline')).toBeTruthy();
			expect(screen.queryByTestId('live-partial-outage-notice')).toBeNull();
			expect(screen.getByRole('region', { name: 'Live metrics' }).dataset.offline).toBe('true');
		});
	});

	it('provides a Reconnect now button during SSE reconnecting backoff that invokes streamsStore.reconnectNow', async () => {
		const reconnectSpy = vi.spyOn(streamsStore, 'reconnectNow').mockImplementation(() => {});
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
		streamsStore.status = 'reconnecting';
		streamsStore.lastEventAtMs = Date.now() - 20_000;

		render(LiveActivityPage);

		const btn = screen.getByRole('button', { name: 'Reconnect now' });
		await fireEvent.click(btn);
		expect(reconnectSpy).toHaveBeenCalledOnce();
	});

	it('sorts buffering and lagging transcoding streams ahead of healthy playing and paused streams without rendering a sort switcher', () => {
		const olderPlaying = { ...makeStream('s-1', 'rk-1', 'Ep 1'), startedAtMs: 1_000, state: 'playing' };
		const middlePaused = {
			...makeStream('s-2', 'rk-2', 'Ep 2'),
			media: { ...makeStream('s-2', 'rk-2', 'Ep 2').media, grandparentTitle: 'Severance' },
			startedAtMs: 2_000,
			state: 'paused'
		};
		const newestBuffering = {
			...makeStream('s-3', 'rk-3', 'Ep 3'),
			media: { ...makeStream('s-3', 'rk-3', 'Ep 3').media, grandparentTitle: 'Dune' },
			startedAtMs: 3_000,
			state: 'buffering'
		};
		streamsStore.streams = [olderPlaying, middlePaused, newestBuffering];
		streamsStore.status = 'connected';

		render(LiveActivityPage);

		const headings = () =>
			Array.from(document.querySelectorAll('article h3')).map((el) => el.textContent?.trim());
		expect(headings()).toEqual(['Dune', 'Archer (2009)', 'Severance']);
		expect(screen.queryByRole('radiogroup', { name: 'Sort active streams' })).toBeNull();
	});

	it('keeps a stream (including a healthy transcode) at the end of active playing streams when unpaused instead of jumping back to its original slot', async () => {
		const firstBase = makeStream('s-1', 'rk-1', 'Ep 1');
		const first = {
			...firstBase,
			media: { ...firstBase.media, grandparentTitle: 'Futurama' },
			technical: {
				...firstBase.technical,
				streamDecision: 'transcode',
				hwTranscode: true,
				transcodeSpeed: 12.5
			},
			startedAtMs: 1_000,
			state: 'playing'
		};
		const secondBase = makeStream('s-2', 'rk-2', 'Ep 2');
		const second = {
			...secondBase,
			media: { ...secondBase.media, grandparentTitle: 'Severance' },
			startedAtMs: 2_000,
			state: 'playing'
		};
		streamsStore.streams = [first, second];
		streamsStore.status = 'connected';

		render(LiveActivityPage);

		const headings = () =>
			Array.from(document.querySelectorAll('article h3')).map((el) => el.textContent?.trim());
		expect(headings()).toEqual(['Futurama', 'Severance']);

		// Pausing the first stream moves it to the end
		streamsStore.streams[0].state = 'paused';
		await waitFor(() => {
			expect(headings()).toEqual(['Severance', 'Futurama']);
		});

		// Unpausing keeps it at the end instead of jumping back ahead of Severance
		streamsStore.streams[0].state = 'playing';
		await waitFor(() => {
			expect(screen.getAllByText('Playing').length).toBe(2);
		});
		expect(headings()).toEqual(['Severance', 'Futurama']);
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
						pageSize: 6,
						totalCount: 2,
						totalPages: 1
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(LiveActivityPage);

		expect(await screen.findByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		expect(await screen.findByText('Spirited Away')).toBeTruthy();
		expect(screen.getByText('Dune')).toBeTruthy();
		expect(container.querySelector('img[src="/api/v1/media/rk-h-1/thumb?serverId=srv-1&w=160"]')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe('/history');

		// All historical analytics (including Top Watched) live in /history, not on /
		expect(screen.queryByRole('heading', { name: /Top Watched/ })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Activity Overview' })).toBeNull();
		expect(screen.queryByRole('heading', { name: /Viewing Heatmap/ })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Top Players & Apps' })).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Time range' })).toBeNull();
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/overview', expect.anything());
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/clients', expect.anything());
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/heatmap', expect.anything());

		// Selecting a server preserves serverId on the Analytics & History link
		await fireEvent.click(
			await screen.findByRole('button', { name: /Studio Jellyfin/ }, { timeout: 5_000 })
		);
		await waitFor(() => {
			expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe(
				'/history?serverId=srv-jf'
			);
			expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
				params: {
					query: {
						page: 1,
						pageSize: 6,
						sortBy: 'stopped_at',
						sortDir: 'desc',
						includeTotal: false,
						mediaType: ['movie', 'episode', 'clip'],
						serverId: 'srv-jf'
					}
				},
				signal: expect.any(AbortSignal)
			});
		});

		// Stopping an active stream refreshes Recently Watched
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

	it('renders live music streams and recent music plays without video/watched mislabeling', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const musicStream: ActiveStreamDto = {
			serverId: 'srv-1',
			sessionKey: 's-music',
			sessionId: 's-music',
			user: { id: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', avatarUrl: null },
			media: {
				ratingKey: 'trk-301',
				mediaType: 'track',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: 'Nujabes',
				year: 2005,
				thumbUrl: '/api/v1/media/trk-301/thumb',
				librarySectionKey: '3',
				durationMs: 175_000
			},
			player: { name: 'iPhone', platform: 'iOS', product: 'Plexamp', location: 'wan' },
			technical: {
				streamDecision: 'transcode',
				videoDecision: null,
				audioDecision: 'transcode',
				hwTranscode: false,
				videoCodec: null,
				videoResolution: null,
				audioCodec: 'flac',
				transcodeAudioCodec: 'opus',
				bandwidthKbps: 320,
				throttled: false
			},
			state: 'playing',
			viewOffsetMs: 60_000,
			progressPercent: 34,
			startedAtMs: 1_700_000_000_000,
			lastSeenAtMs: 1_700_000_005_000,
			pausedDurationSec: 0
		};
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1'), musicStream];

		let historyQueryParams: Record<string, unknown> | undefined;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			if (url === '/api/v1/history') {
				historyQueryParams = init?.params?.query;
				return {
					data: {
						items: [
							makeHistoryItem('h-trk-1', 'Luv(sic.) pt3', {
								ratingKey: 'trk-302',
								mediaType: 'track',
								parentTitle: 'Modal Soul',
								grandparentTitle: 'Nujabes',
								watchedDurationSec: 336,
								streamDecision: 'direct_play',
								audioDecision: 'direct_play',
								videoDecision: null,
								playerProduct: 'Plexamp',
								playerName: 'iPhone'
							}),
							makeHistoryItem('h-mov-1', 'Spirited Away')
						],
						page: 1,
						pageSize: 6,
						totalCount: 2,
						totalPages: 1
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { configured: true, connected: true, credentialSource: 'OAUTH' }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(LiveActivityPage);

		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		expect(liveMetrics.textContent).toContain('Audio Transcode');
		expect(liveMetrics.textContent).not.toContain('SW Transcode');

		// Video and music streams split into dedicated sections when both are active
		expect(screen.getByRole('heading', { name: 'Video Streams (1)' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Music Streams (1)' })).toBeTruthy();
		const musicSection = screen.getByTestId('music-streams-section');
		const musicCard = await within(musicSection).findByTestId('music-stream-card');
		expect(musicCard.textContent).toContain('Feather');
		expect(musicCard.textContent).toContain('Nujabes · Modal Soul');
		expect(musicCard.textContent).toContain('Audio Transcode');
		expect(musicCard.textContent).toContain('FLAC → OPUS');
		expect(musicCard.textContent).not.toContain('SW Transcode');

		// Recently Watched queries non-music media types and omits tracks
		const recentMovieBtn = await screen.findByRole('button', { name: 'Spirited Away' });
		expect(screen.getByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Recently Played' })).toBeNull();
		expect(historyQueryParams?.mediaType).toEqual(['movie', 'episode', 'clip']);
		expect(screen.queryByText('Luv(sic.) pt3')).toBeNull();
		await fireEvent.click(recentMovieBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-h-mov-1', expect.objectContaining({ serverId: 'srv-1' }));
	});

	it('leads directly with Music Streams without an empty video box when only music is playing', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const musicOnly: ActiveStreamDto = {
			serverId: 'srv-navi',
			serverType: 'navidrome',
			serverName: 'Home Navidrome',
			sessionKey: 's-navi-1',
			sessionId: 's-navi-1',
			user: { id: 'u-1', username: 'alice', displayName: 'Alice', avatarUrl: null },
			media: {
				ratingKey: 'track:trk-1',
				mediaType: 'track',
				title: 'Aruarian Dance',
				parentTitle: 'Samurai Champloo',
				grandparentTitle: 'Nujabes',
				year: 2004,
				thumbUrl: null,
				librarySectionKey: 'music-1',
				durationMs: 250_000
			},
			player: { name: 'Symfonium', platform: 'Android', product: 'Symfonium', location: 'lan' },
			technical: {
				streamDecision: 'direct_play',
				videoDecision: null,
				audioDecision: 'direct_play',
				hwTranscode: false,
				videoCodec: null,
				videoResolution: null,
				audioCodec: 'flac',
				bandwidthKbps: 900,
				throttled: false
			},
			state: 'playing',
			viewOffsetMs: 0,
			progressPercent: 0,
			startedAtMs: 1_700_000_000_000,
			lastSeenAtMs: 1_700_000_005_000,
			pausedDurationSec: 0
		};
		streamsStore.streams = [musicOnly];
		render(LiveActivityPage);

		expect(screen.getByRole('heading', { name: 'Music Streams (1)' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: /^Active Streams/i })).toBeNull();
		expect(screen.queryByText('No active streams right now')).toBeNull();
		expect((await screen.findByTestId('music-stream-card')).textContent).toContain('Aruarian Dance');
	});

	it('hides Music Streams section and track streams when music feature is disabled', () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: false };
		const musicStream: ActiveStreamDto = {
			...makeStream('s-music', 'trk-1', 'Feather'),
			media: {
				ratingKey: 'trk-1',
				mediaType: 'track',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: 'Nujabes',
				year: 2005,
				thumbUrl: null,
				librarySectionKey: '3',
				durationMs: 175_000
			}
		};
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1'), musicStream];

		render(LiveActivityPage);

		expect(screen.getByRole('heading', { name: 'Active Streams (1)' })).toBeTruthy();
		expect(screen.queryByTestId('music-streams-section')).toBeNull();
		expect(screen.queryByText('Feather')).toBeNull();
	});

	it('freezes stream card order while pointer hovers over the grid and applies priority order once pointer leaves', async () => {
		const first = {
			...makeStream('s-1', 'rk-1', 'Ep 1'),
			media: { ...makeStream('s-1', 'rk-1', 'Ep 1').media, grandparentTitle: 'Alpha' },
			startedAtMs: 1_000,
			state: 'playing'
		};
		const second = {
			...makeStream('s-2', 'rk-2', 'Ep 2'),
			media: { ...makeStream('s-2', 'rk-2', 'Ep 2').media, grandparentTitle: 'Beta' },
			startedAtMs: 2_000,
			state: 'playing'
		};
		streamsStore.streams = [first, second];
		render(LiveActivityPage);

		const headings = () =>
			Array.from(document.querySelectorAll('article h3')).map((el) => el.textContent?.trim());
		expect(headings()).toEqual(['Alpha', 'Beta']);

		const grid = screen.getByTestId('active-streams-grid');
		await fireEvent.pointerEnter(grid);

		// Second stream begins buffering while hovered -> order stays frozen under the cursor
		streamsStore.streams[1].state = 'buffering';
		await waitFor(() => {
			expect(screen.getByText('Buffering')).toBeTruthy();
		});
		expect(headings()).toEqual(['Alpha', 'Beta']);

		// Leaving the grid unlocks ordering -> buffering stream moves to front
		await fireEvent.pointerLeave(grid);
		await waitFor(() => {
			expect(headings()).toEqual(['Beta', 'Alpha']);
		});
	});

	it('shows only one Reconnect now button when stale with zero streams, refreshes streams on R key, and uses a compact idle strip for viewers', async () => {
		// 1) Stale + 0 streams renders EmptyState only (no duplicate live-stale-notice)
		streamsStore.streams = [];
		streamsStore.status = 'reconnecting';
		streamsStore.lastEventAtMs = Date.now() - 30_000;
		const { unmount } = render(LiveActivityPage);

		expect(screen.queryByTestId('live-stale-notice')).toBeNull();
		expect(screen.getAllByRole('button', { name: 'Reconnect now' })).toHaveLength(1);
		unmount();

		// 2) Pressing R while connected triggers streamsStore.refresh() and shows brief Refreshed indicator
		const refreshSpy = vi.spyOn(streamsStore, 'refresh').mockResolvedValue(undefined);
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		const connectedView = render(LiveActivityPage);
		await fireEvent.keyDown(window, { key: 'r' });
		expect(refreshSpy).toHaveBeenCalledOnce();
		await waitFor(() => {
			expect(screen.getByTestId('live-refreshed-indicator').textContent?.trim()).toBe('Refreshed');
		});
		connectedView.unmount();

		// 3) Idle non-admin viewer gets compact 1-line strip instead of full ops telemetry
		authStore.principal = {
			accountId: 'acc-2',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		streamsStore.streams = [];
		streamsStore.status = 'connected';
		render(LiveActivityPage);

		expect(screen.getByTestId('viewer-idle-strip').textContent).toContain('No active streams right now');
		expect(screen.queryByRole('region', { name: 'Live metrics' })).toBeNull();
	});

	it('renders a neutral non-pulsing No servers badge and first-run EmptyState when zero servers are configured', async () => {
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		serversStore.applyServers([]);

		render(LiveActivityPage);

		const badge = screen.getByTestId('live-page-connection');
		expect(badge.textContent?.trim()).toBe('No servers');
		expect(badge.querySelector('.animate-ping-ring')).toBeNull();
		expect(badge.querySelector('[data-badge="status"]')?.className).toContain('bg-elevated');
		expect(screen.getByTestId('empty-state').textContent).toContain('Connect your Media Server');
		expect(screen.getByRole('link', { name: 'Connect in Admin' }).getAttribute('href')).toBe('/admin');
		expect(screen.queryByRole('region', { name: 'Live metrics' })).toBeNull();
		expect(screen.queryByTestId('live-refresh-button')).toBeNull();
	});

	it('opens Play Details sheet from Recently Watched and guards R shortcut against Shift+R and open dialogs', async () => {
		const refreshSpy = vi.spyOn(streamsStore, 'refresh').mockResolvedValue(undefined);
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		serversStore.applyServers([
			{
				id: 'srv-1',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		]);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/history') {
				return {
					data: {
						items: [makeHistoryItem('h-1', 'Spirited Away')],
						page: 1,
						pageSize: 6,
						totalCount: 1,
						totalPages: 1
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/history/{id}') {
				return {
					data: {
						id: 'h-1',
						serverId: 'srv-1',
						serverName: 'Home Plex',
						serverType: 'plex',
						userId: 'u-1',
						username: 'vehkiya',
						displayName: 'Vehkiya',
						userDeactivated: false,
						startedAtMs: 1_700_000_000_000,
						stoppedAtMs: 1_700_005_400_000,
						watchedDurationSec: 5_400,
						pausedDurationSec: 0,
						viewOffsetMs: 7_200_000,
						completionPercent: 100,
						isWatched: true,
						media: {
							ratingKey: 'rk-h-1',
							mediaType: 'movie',
							title: 'Spirited Away',
							durationMs: 7_200_000,
							thumbUrl: '/api/v1/media/rk-h-1/thumb'
						},
						streamTech: {
							streamDecision: 'transcode',
							hwTranscode: true,
							videoDecision: 'transcode',
							videoCodec: 'hevc',
							transcodeVideoCodec: 'h264',
							videoResolution: '4k',
							audioDecision: 'direct_play',
							audioCodec: 'ac3',
							bandwidthKbps: 14_000,
							primaryTranscodeCause: 'VIDEO_CODEC',
							transcodeCauses: ['VIDEO_CODEC']
						},
						player: {
							playerName: 'Living Room TV',
							playerProduct: 'Plex for WebOS',
							playerPlatform: 'webOS',
							location: 'lan',
							ipAddress: '192.168.1.50'
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(LiveActivityPage);

		// Clickable Refresh button in PageHeader triggers manual refresh
		const refreshBtn = screen.getByTestId('live-refresh-button');
		expect(refreshBtn.getAttribute('title')).toBe('Refresh (R)');
		await fireEvent.click(refreshBtn);
		expect(refreshSpy).toHaveBeenCalledTimes(1);

		// Shift+R must NOT trigger refresh
		await fireEvent.keyDown(window, { key: 'R', shiftKey: true });
		expect(refreshSpy).toHaveBeenCalledTimes(1);

		// Open Play Details sheet from Recently Watched card's Details action
		const detailsBtn = await screen.findByRole('button', { name: 'Details for Spirited Away' });
		await fireEvent.click(detailsBtn);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Play Details' })).toBeTruthy();
			expect(screen.getByText('Living Room TV')).toBeTruthy();
			expect(screen.getByTestId('play-detail-transcode-causes')).toBeTruthy();
		});

		// Pressing R while Play Details sheet (a dialog) is open must NOT trigger refresh
		await fireEvent.keyDown(window, { key: 'r' });
		expect(refreshSpy).toHaveBeenCalledTimes(1);

		// Any external open <dialog open> also blocks R shortcut
		await fireEvent.click(screen.getByRole('button', { name: 'Close panel' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Play Details' })).toBeNull());
		const nativeDialog = document.createElement('dialog');
		nativeDialog.setAttribute('open', '');
		document.body.appendChild(nativeDialog);
		try {
			await fireEvent.keyDown(window, { key: 'r' });
			expect(refreshSpy).toHaveBeenCalledTimes(1);
		} finally {
			nativeDialog.remove();
		}
	});

	it('hides LiveSummaryCard for non-admin viewers with <= 1 stream, adapts idle partial-outage copy, and uses xl:items-start on the stream grid', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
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
				reachable: false,
				websocketEnabled: true,
				websocketState: 'BACKOFF'
			}
		]);

		// Viewer with 0 streams during partial outage: no "Active counts" reference
		streamsStore.streams = [];
		const idleView = render(LiveActivityPage);
		expect(screen.queryByRole('region', { name: 'Live metrics' })).toBeNull();
		const partialNotice = screen.getByTestId('live-partial-outage-notice');
		expect(partialNotice.textContent).toContain('Streams from Studio Jellyfin are currently unavailable.');
		expect(partialNotice.textContent).not.toContain('Active counts');
		idleView.unmount();

		// Viewer with 1 active stream: StreamCard renders, LiveSummaryCard stays hidden
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1')];
		const singleView = render(LiveActivityPage);
		expect(screen.queryByRole('region', { name: 'Live metrics' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Archer (2009)' })).toBeTruthy();
		expect(screen.getByTestId('live-partial-outage-notice').textContent).toContain(
			'Streams from Studio Jellyfin are currently unavailable.'
		);
		const grid = screen.getByTestId('active-streams-grid');
		expect(grid.className).toContain('xl:items-start');
		expect(grid.className).not.toContain('xl:auto-rows-fr');
		singleView.unmount();

		// Viewer with 2 active streams: LiveSummaryCard appears
		streamsStore.streams = [
			makeStream('s-1', 'rk-1', 'Ep 1'),
			makeStream('s-2', 'rk-2', 'Ep 2')
		];
		render(LiveActivityPage);
		expect(screen.getByRole('region', { name: 'Live metrics' })).toBeTruthy();
		expect(screen.getByTestId('live-partial-outage-notice').textContent).toContain('Active counts');
	});

	it('hides Recently Watched and skips history fetch on music-only setups when no server filter is selected', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { items: [], page: 1, pageSize: 6, totalCount: 0, totalPages: 0 },
			response: new Response(null, { status: 200 })
		} as never);
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [];
		serversStore.applyServers([
			{
				id: 'srv-nd',
				name: 'Navidrome',
				serverType: 'navidrome',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: true,
					supportsUserRoster: true,
					supportsTermination: false,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportsMediaDetails: true,
					supportsPlaybackProgress: false,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					historyExportMode: 'NONE',
					supportedMediaTypes: ['artist', 'album', 'track']
				}
			}
		]);

		render(LiveActivityPage);

		expect(screen.queryByRole('heading', { name: 'Recently Watched' })).toBeNull();
		const historyCalls = getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/history');
		expect(historyCalls).toHaveLength(0);
	});

	it('renders dedicated Live TV section and includes live_tv in Recently Watched only when capabilitiesStore.liveTv is enabled', async () => {
		const liveTvStream: ActiveStreamDto = {
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			serverName: 'Dispatcharr',
			sessionKey: 'disp:ch-1:abc',
			sessionId: 'disp:ch-1:abc',
			user: { id: 'u-tivimate', username: 'TiviMate', displayName: 'TiviMate', avatarUrl: null },
			media: {
				ratingKey: 'channel:ch-1',
				mediaType: 'live_tv',
				title: 'SportsCenter',
				grandparentTitle: 'ESPN HD',
				thumbUrl: '/api/v1/media/channel%3Ach-1/thumb?serverId=srv-disp',
				durationMs: 0
			},
			player: { name: 'TiviMate', platform: 'Android TV', product: 'TiviMate', location: 'lan', ipAddress: '192.168.1.50' },
			technical: {
				streamDecision: 'direct_stream',
				videoDecision: 'direct_stream',
				audioDecision: 'direct_stream',
				hwTranscode: false,
				videoCodec: 'h264',
				videoResolution: '1080p',
				audioCodec: 'aac',
				bandwidthKbps: 6_400,
				throttled: false
			},
			state: 'playing',
			viewOffsetMs: 0,
			progressPercent: 0,
			startedAtMs: Date.now() - 10 * 60_000,
			lastSeenAtMs: Date.now(),
			pausedDurationSec: 0
		};

		let lastMediaTypes: unknown;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			if (url === '/api/v1/history') {
				lastMediaTypes = init?.params?.query?.mediaType;
				return {
					data: { items: [], page: 1, pageSize: 6, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [makeStream('s-1', 'rk-1', 'Ep 1'), liveTvStream];

		// 1. Disabled by default: Live TV section stays hidden and Recently Watched omits live_tv
		capabilitiesStore.reset();
		const disabledView = render(LiveActivityPage);
		expect(screen.queryByTestId('live-tv-streams-section')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Active Streams (1)' })).toBeTruthy();
		await waitFor(() => expect(lastMediaTypes).toEqual(['movie', 'episode', 'clip']));
		disabledView.unmount();

		// 2. Enabled: Live TV renders in its own section with channel-primary title and Recently Watched includes live_tv
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: true,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		render(LiveActivityPage);
		const liveTvSection = screen.getByTestId('live-tv-streams-section');
		expect(within(liveTvSection).getByRole('heading', { name: 'Live TV (1)' })).toBeTruthy();
		expect(within(liveTvSection).getByText('ESPN HD')).toBeTruthy();
		expect(within(liveTvSection).getByText('SportsCenter')).toBeTruthy();
		expect(within(liveTvSection).getByText('LIVE')).toBeTruthy();
		await waitFor(() => expect(lastMediaTypes).toEqual(['movie', 'episode', 'clip', 'live_tv']));
		capabilitiesStore.reset();
	});

	it('excludes capability-filtered music and live TV streams from LiveSummaryCard totals/bandwidth and empty heading', () => {
		const videoStream: ActiveStreamDto = {
			...makeStream('s-vid', 'rk-vid', 'Video Ep'),
			player: { name: 'Apple TV', platform: 'tvOS', product: 'Plex', location: 'wan' },
			technical: {
				streamDecision: 'direct_play',
				hwTranscode: false,
				videoCodec: 'hevc',
				audioCodec: 'ac3',
				videoResolution: '1080p',
				bandwidthKbps: 10_000,
				throttled: false
			}
		};
		const musicStream: ActiveStreamDto = {
			...makeStream('s-mus', 'rk-mus', 'Feather'),
			media: {
				ratingKey: 'rk-mus',
				mediaType: 'track',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: 'Nujabes',
				durationMs: 180_000
			},
			player: { name: 'Symfonium', platform: 'Android', product: 'Symfonium', location: 'lan' },
			technical: {
				streamDecision: 'direct_play',
				hwTranscode: false,
				audioCodec: 'flac',
				bandwidthKbps: 2_000,
				throttled: false
			}
		};
		const liveTvStream: ActiveStreamDto = {
			...makeStream('s-tv', 'rk-tv', 'SportsCenter'),
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			media: {
				ratingKey: 'channel:espn',
				mediaType: 'live_tv',
				title: 'SportsCenter',
				grandparentTitle: 'ESPN HD',
				durationMs: 0
			},
			player: { name: 'TiviMate', platform: 'Android TV', product: 'TiviMate', location: 'lan' },
			technical: {
				streamDecision: 'direct_stream',
				hwTranscode: false,
				videoCodec: 'h264',
				audioCodec: 'aac',
				bandwidthKbps: 6_400,
				throttled: false
			}
		};

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: { items: [], page: 1, pageSize: 6, totalCount: 0, totalPages: 0 },
			response: new Response(null, { status: 200 })
		} as never);

		capabilitiesStore.reset();
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [videoStream, musicStream, liveTvStream];

		const mixed = render(LiveActivityPage);
		const summary = screen.getByRole('region', { name: 'Live metrics' });
		expect(summary.textContent).toContain('1 active');
		expect(summary.textContent).not.toContain('3 active');
		expect(summary.textContent).toContain('10.0');
		expect(summary.textContent).not.toContain('18.4');
		mixed.unmount();

		// When only hidden music + live TV streams exist, summary and empty heading both report 0
		streamsStore.streams = [musicStream, liveTvStream];
		render(LiveActivityPage);
		const emptySummary = screen.getByRole('region', { name: 'Live metrics' });
		expect(emptySummary.textContent).toContain('0 idle');
		expect(emptySummary.textContent).not.toContain('2 active');
		expect(emptySummary.textContent).toContain('0 Mbps');
		expect(screen.getByRole('heading', { name: 'Active Streams (0)' })).toBeTruthy();
	});

	it('clears hover-freeze when a hovered music grid unmounts without firing pointerleave', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: { items: [], page: 1, pageSize: 6, totalCount: 0, totalPages: 0 },
			response: new Response(null, { status: 200 })
		} as never);

		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: true,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;

		const vid1 = { ...makeStream('s-1', 'rk-1', 'First Video'), startedAtMs: 1_700_000_001_000 };
		const vid2 = { ...makeStream('s-2', 'rk-2', 'Second Video'), startedAtMs: 1_700_000_002_000 };
		const music = {
			...makeStream('s-m', 'rk-m', 'Hover Track'),
			startedAtMs: 1_700_000_003_000,
			media: {
				ratingKey: 'rk-m',
				mediaType: 'track',
				title: 'Hover Track',
				parentTitle: 'Album',
				grandparentTitle: 'Artist',
				durationMs: 180_000
			}
		};

		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [vid1, vid2, music];

		render(LiveActivityPage);
		const musicGrid = screen.getByTestId('music-streams-grid');
		const videoGrid = screen.getByTestId('active-streams-grid');

		// Hovering the music grid locks stream order
		await fireEvent.pointerEnter(musicGrid);
		await tick();

		// Second video stream starts buffering -> stays in slot 2 while hover-frozen
		streamsStore.streams = [vid1, { ...vid2, state: 'buffering' }, music];
		await tick();
		const frozenTitles = Array.from(videoGrid.querySelectorAll('article')).map((el) => el.textContent ?? '');
		expect(frozenTitles[0]).toContain('First Video');
		expect(frozenTitles[1]).toContain('Second Video');

		// Music stream stops (musicGrid unmounts without pointerleave) -> hover-freeze unlocks and buffering rises to slot 1
		streamsStore.streams = [vid1, { ...vid2, state: 'buffering' }];
		await waitFor(() => {
			expect(screen.queryByTestId('music-streams-grid')).toBeNull();
			const titles = Array.from(videoGrid.querySelectorAll('article')).map((el) => el.textContent ?? '');
			expect(titles[0]).toContain('Second Video');
			expect(titles[1]).toContain('First Video');
		});
		capabilitiesStore.reset();
	});

	it('gates live header state on unpaused healthy streams, suppresses dishonest Refreshed on failure/offline, and hides single-target jump rails', async () => {
		const paused = { ...makeStream('s-p', 'rk-p', 'Paused Movie'), state: 'paused' };
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [paused];

		const { unmount } = render(LiveActivityPage);
		// Paused-only streams must not trigger data-live on the page header
		expect(screen.getByTestId('page-header').getAttribute('data-live')).toBeNull();
		// Single active category with no history must not render a 1-pill jump rail
		expect(screen.queryByRole('navigation', { name: 'Jump to dashboard section' })).toBeNull();

		// Failed manual refresh surfaces an error instead of falsely flashing Refreshed
		const failRefresh = vi.spyOn(streamsStore, 'refresh').mockRejectedValue(new Error('network down'));
		await fireEvent.click(screen.getByTestId('live-refresh-button'));
		await waitFor(() => {
			expect(screen.getByTestId('live-refresh-error').textContent?.trim()).toBe('Refresh failed');
		});
		expect(screen.queryByTestId('live-refreshed-indicator')).toBeNull();
		failRefresh.mockRestore();
		unmount();

		// When reconnecting/offline, header button labels as Reconnect and never flashes Refreshed
		const reconnectSpy = vi.spyOn(streamsStore, 'reconnectNow').mockImplementation(() => {});
		streamsStore.status = 'reconnecting';
		render(LiveActivityPage);
		const reconnectBtn = screen.getByTestId('live-refresh-button');
		expect(reconnectBtn.textContent).toContain('Reconnect');
		await fireEvent.click(reconnectBtn);
		expect(reconnectSpy).toHaveBeenCalledOnce();
		expect(screen.queryByTestId('live-refreshed-indicator')).toBeNull();
		reconnectSpy.mockRestore();
	});

	it('supports keyboard server switching (S and 0-9) and surfaces an order-paused notice when priority diverges while inspecting', async () => {
		serversStore.applyServers([
			{
				id: 'srv-1',
				name: 'Home Plex',
				serverType: 'plex',
				slug: 'home-plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-2',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				slug: 'studio-jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		]);
		const first = {
			...makeStream('s-1', 'rk-1', 'Alpha Stream'),
			serverId: 'srv-1',
			serverName: 'Home Plex',
			startedAtMs: 1_000,
			state: 'playing'
		};
		const second = {
			...makeStream('s-2', 'rk-2', 'Beta Stream'),
			serverId: 'srv-2',
			serverName: 'Studio Jellyfin',
			startedAtMs: 2_000,
			state: 'playing'
		};
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [first, second];

		render(LiveActivityPage);

		// Hovering freezes order; no banner until priority actually diverges
		const grid = screen.getByTestId('active-streams-grid');
		await fireEvent.pointerEnter(grid);
		expect(screen.queryByTestId('live-order-paused-notice')).toBeNull();

		// Second stream starts buffering -> banner appears with explicit Update order action
		streamsStore.streams = [first, { ...second, state: 'buffering' }];
		const pausedNotice = await waitFor(() => screen.getByTestId('live-order-paused-notice'));
		expect(pausedNotice.textContent).toContain('Stream order paused');

		// Pressing Escape unlocks order immediately and clears the notice
		await fireEvent.keyDown(window, { key: 'Escape' });
		await waitFor(() => {
			expect(screen.queryByTestId('live-order-paused-notice')).toBeNull();
		});

		// Pressing S cycles through servers; pressing 2 jumps to server 2; pressing 0 resets to All Servers
		const filterGroup = await screen.findByRole('group', { name: 'Filter by media server' }, { timeout: 5_000 });
		await fireEvent.keyDown(window, { key: 's' });
		await waitFor(() => {
			expect(within(filterGroup).getByRole('button', { name: /Home Plex/ }).getAttribute('aria-pressed')).toBe('true');
			expect(screen.getByText(/Alpha Stream/)).toBeTruthy();
			expect(screen.queryByText(/Beta Stream/)).toBeNull();
		});
		await fireEvent.keyDown(window, { key: '2' });
		await waitFor(() => {
			expect(within(filterGroup).getByRole('button', { name: /Studio Jellyfin/ }).getAttribute('aria-pressed')).toBe('true');
			expect(screen.getByText(/Beta Stream/)).toBeTruthy();
			expect(screen.queryByText(/Alpha Stream/)).toBeNull();
		});
		await fireEvent.keyDown(window, { key: '0' });
		await waitFor(() => {
			expect(within(filterGroup).getByRole('button', { name: 'All Servers' }).getAttribute('aria-pressed')).toBe('true');
			expect(screen.getByText(/Alpha Stream/)).toBeTruthy();
			expect(screen.getByText(/Beta Stream/)).toBeTruthy();
		});
	});

	it('filters active stream sections via the below-summary media-type filter bar and adapts video/music grids', async () => {
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: true,
			liveTv: true,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;

		const historyMediaTypeCalls: Array<string[] | undefined> = [];
		vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: { mediaType?: string[] } } }) => {
			if (url === '/api/v1/history') {
				const types = init?.params?.query?.mediaType;
				historyMediaTypeCalls.push(types);
				const items =
					types?.length === 1 && types[0] === 'live_tv'
						? [makeHistoryItem('h-tv-1', 'SportsCenter Live', { mediaType: 'live_tv' })]
						: [makeHistoryItem('h-vid-1', 'Blade Runner 2049', { mediaType: 'movie' })];
				return {
					data: { items, page: 1, pageSize: 6, totalCount: items.length, totalPages: 1 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const video1 = makeStream('s-vid-1', 'rk-vid-1', 'Video One');
		const video2 = makeStream('s-vid-2', 'rk-vid-2', 'Video Two');
		const liveTv: ActiveStreamDto = {
			...makeStream('s-tv-1', 'channel:espn', 'NBA Today'),
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			state: 'buffering',
			media: {
				ratingKey: 'channel:espn',
				mediaType: 'live_tv',
				title: 'NBA Today',
				grandparentTitle: 'ESPN HD',
				durationMs: 0
			}
		};
		const music: ActiveStreamDto = {
			...makeStream('s-mus-1', 'trk-1', 'Feather'),
			serverId: 'srv-navi',
			serverType: 'navidrome',
			media: {
				ratingKey: 'trk-1',
				mediaType: 'track',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: 'Nujabes',
				durationMs: 175_000
			}
		};

		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [video1, liveTv, music];

		render(LiveActivityPage);

		// Solo cards across Video, Music, and Live TV expand full-width (no empty grid columns)
		const videoGrid = screen.getByTestId('active-streams-grid');
		const musicGrid = screen.getByTestId('music-streams-grid');
		const liveTvGrid = screen.getByTestId('live-tv-streams-grid');
		const musicSection = screen.getByTestId('music-streams-section');
		const liveTvSection = screen.getByTestId('live-tv-streams-section');
		expect(videoGrid.className).not.toContain('xl:grid-cols-2');
		expect(videoGrid.className).not.toContain('max-w-3xl');
		expect(musicGrid.className).not.toContain('xl:grid-cols-2');
		expect(liveTvGrid.className).not.toContain('xl:grid-cols-2');
		// Sections render in Video -> Music -> Live TV order
		expect(Boolean(videoGrid.compareDocumentPosition(musicSection) & Node.DOCUMENT_POSITION_FOLLOWING)).toBe(true);
		expect(Boolean(musicSection.compareDocumentPosition(liveTvSection) & Node.DOCUMENT_POSITION_FOLLOWING)).toBe(true);

		// Filter bar sits below Live metrics in All -> Video -> Music -> Live TV order with alert cue on Live TV
		const filterBar = screen.getByTestId('live-media-type-filter');
		const liveMetrics = screen.getByRole('region', { name: 'Live metrics' });
		expect(
			Boolean(liveMetrics.compareDocumentPosition(filterBar) & Node.DOCUMENT_POSITION_FOLLOWING)
		).toBe(true);
		const radios = within(filterBar).getAllByRole('radio');
		expect(radios.map((r) => r.textContent?.trim())).toEqual([
			expect.stringMatching(/^All/),
			expect.stringMatching(/^Video/),
			expect.stringMatching(/^Music/),
			expect.stringMatching(/^Live TV/)
		]);
		const videoRadio = within(filterBar).getByRole('radio', { name: /Video/ });
		const liveTvRadio = within(filterBar).getByRole('radio', { name: /Live TV/ });
		expect(liveTvRadio.textContent).toContain('1 needing attention');

		// Initial "All" queries both VOD + live_tv and shows no category filter tag on Recently Watched
		await waitFor(() => {
			expect(historyMediaTypeCalls[0]).toEqual(['movie', 'episode', 'clip', 'live_tv']);
		});
		expect(screen.queryByTestId('recently-watched-filter-tag')).toBeNull();

		// Filtering to Video scopes Recently Watched to VOD, tags its heading, and updates Analytics & History link
		await fireEvent.click(videoRadio);
		await waitFor(() => {
			expect(historyMediaTypeCalls.at(-1)).toEqual(['movie', 'episode', 'clip']);
			expect(screen.getByText('Blade Runner 2049')).toBeTruthy();
			expect(screen.getByTestId('recently-watched-filter-tag').textContent?.trim()).toBe('Video');
			expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe(
				'/history?mediaType=movie&mediaType=episode&mediaType=clip'
			);
		});

		// Filtering to Live TV synchronously unmounts Video & Music sections (no lingering outro under target)
		// and scopes Recently Watched to live_tv
		await fireEvent.click(liveTvRadio);
		expect(liveTvRadio.getAttribute('aria-checked')).toBe('true');
		expect(screen.getByTestId('live-tv-streams-section')).toBeTruthy();
		expect(screen.queryByTestId('active-streams-grid')).toBeNull();
		expect(screen.queryByTestId('music-streams-section')).toBeNull();
		await waitFor(() => {
			expect(historyMediaTypeCalls.at(-1)).toEqual(['live_tv']);
			expect(screen.getByText('SportsCenter Live')).toBeTruthy();
			expect(screen.getByTestId('recently-watched-filter-tag').textContent?.trim()).toBe('Live TV');
			expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe(
				'/history?mediaType=live_tv'
			);
		});

		// ArrowLeft from Live TV synchronously unmounts Live TV (never briefly rendered under Music),
		// moves selection to Music, and hides Recently Watched without fetching history
		const callsBeforeMusic = historyMediaTypeCalls.length;
		await fireEvent.keyDown(liveTvRadio, { key: 'ArrowLeft' });
		expect(within(filterBar).getByRole('radio', { name: /Music/ }).getAttribute('aria-checked')).toBe('true');
		expect(screen.getByTestId('music-streams-section')).toBeTruthy();
		expect(screen.queryByTestId('live-tv-streams-section')).toBeNull();
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'Recently Watched' })).toBeNull();
		});
		expect(historyMediaTypeCalls.length).toBe(callsBeforeMusic);

		// Switching Music -> Video synchronously unmounts Music so it never lingers underneath Video
		await fireEvent.click(videoRadio);
		expect(screen.getByTestId('active-streams-grid')).toBeTruthy();
		expect(screen.queryByTestId('music-streams-section')).toBeNull();
		await fireEvent.click(within(filterBar).getByRole('radio', { name: /Music/ }));
		expect(screen.getByTestId('music-streams-section')).toBeTruthy();
		expect(screen.queryByTestId('active-streams-grid')).toBeNull();

		// When Music stops while filtered to Music, active filter falls back and reveals remaining streams + Recently Watched
		streamsStore.streams = [video1, video2, liveTv];
		await waitFor(() => {
			expect(screen.queryByTestId('music-streams-section')).toBeNull();
			expect(screen.getByTestId('active-streams-grid').className).toContain('xl:grid-cols-2');
			expect(screen.getByTestId('live-tv-streams-section')).toBeTruthy();
			expect(screen.getByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		});

		capabilitiesStore.reset();
	});

	it('isolates matching streams when clicking delivery buckets in LiveSummaryCard and clears cleanly', async () => {
		const directPlay = makeStream('s-dp', 'rk-dp', 'Direct Film');
		const swTranscode: ActiveStreamDto = {
			...makeStream('s-sw', 'rk-sw', 'Heavy Transcode'),
			technical: {
				...makeStream('s-sw', 'rk-sw', 'Heavy Transcode').technical,
				streamDecision: 'transcode',
				videoDecision: 'transcode',
				hwTranscode: false,
				transcodeSpeed: 1.0
			}
		};
		streamsStore.status = 'connected';
		streamsStore.lastEventAtMs = Date.now();
		streamsStore.streams = [directPlay, swTranscode];

		render(LiveActivityPage);

		const breakdown = screen.getByTestId('live-delivery-breakdown');
		const swButton = within(breakdown).getByRole('button', { name: /SW Transcode/ });
		await fireEvent.click(swButton);

		expect(swButton.getAttribute('aria-pressed')).toBe('true');
		expect(screen.getByText(/Heavy Transcode/)).toBeTruthy();
		await waitFor(() => {
			expect(screen.queryByText(/Direct Film/)).toBeNull();
		});

		const chip = screen.getByTestId('live-triage-filter-chip');
		expect(chip.textContent).toContain('Delivery: SW Transcode');
		await fireEvent.click(chip);

		await waitFor(() => {
			expect(screen.queryByTestId('live-triage-filter-chip')).toBeNull();
			expect(screen.getByText(/Direct Film/)).toBeTruthy();
			expect(screen.getByText(/Heavy Transcode/)).toBeTruthy();
		});
	});
});
