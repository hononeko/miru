import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	ActiveStreamDto,
	AdminServerStatusDto,
	LibraryStatsResponse,
	WrappedStatsResponse
} from '$api/types';
import { goto } from '$app/navigation';
import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
import LibrarySectionDetail from '$components/miru/LibrarySectionDetail.svelte';
import TerminateStreamSheet from '$components/miru/TerminateStreamSheet.svelte';
import WrappedSection from '$components/miru/WrappedSection.svelte';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import AdminPage from './admin/+page.svelte';
import InfoPage from './info/+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/info') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	replaceState: vi.fn()
}));

function makeAdminPrincipal() {
	return {
		accountId: 'acc-1',
		username: 'admin',
		email: null,
		role: 'ADMIN' as const,
		linkedMediaUserIds: [],
		authSource: 'SESSION_COOKIE' as const,
		authProvider: 'LOCAL' as const,
		avatarUrl: null
	};
}

function makeWrappedWithCollidingRatingKeys(): WrappedStatsResponse {
	return {
		year: 2026,
		timeZone: 'UTC',
		totalPlays: 4,
		totalWatchDurationSec: 14_400,
		completedPlays: 4,
		averageCompletionPercent: 95,
		longestBingeStreakDays: 2,
		activeDaysCount: 2,
		uniqueMoviesCount: 2,
		uniqueShowsCount: 2,
		uniqueTracksCount: 0,
		totalMusicPlays: 0,
		totalListenDurationSec: 0,
		peakMonth: 'Nov',
		peakDayOfWeek: 'Saturday',
		topMovies: [
			{
				ratingKey: '42',
				serverId: 'srv-plex-1',
				title: 'The Matrix',
				year: 1999,
				playCount: 2,
				watchDurationSec: 7_200,
				completedPlayCount: 2,
				thumbUrl: '/api/v1/media/42/thumb?serverId=srv-plex-1',
				mediaAvailable: true
			},
			{
				ratingKey: '42',
				serverId: 'srv-plex-2',
				title: 'Spirited Away',
				year: 2001,
				playCount: 2,
				watchDurationSec: 7_200,
				completedPlayCount: 2,
				thumbUrl: '/api/v1/media/42/thumb?serverId=srv-plex-2',
				mediaAvailable: true
			}
		],
		topShows: [
			{
				ratingKey: '100',
				serverId: 'srv-plex-1',
				title: 'Breaking Bad',
				playCount: 3,
				watchDurationSec: 9_000,
				completedPlayCount: 3,
				thumbUrl: '/api/v1/media/100/thumb?serverId=srv-plex-1',
				mediaAvailable: true
			},
			{
				ratingKey: '100',
				serverId: 'srv-plex-2',
				title: 'Severance',
				playCount: 2,
				watchDurationSec: 6_000,
				completedPlayCount: 2,
				thumbUrl: '/api/v1/media/100/thumb?serverId=srv-plex-2',
				mediaAvailable: true
			}
		],
		mostRewatched: [
			{
				ratingKey: '77',
				serverId: 'srv-plex-1',
				mediaType: 'movie',
				title: 'Dune',
				playCount: 3,
				rewatchCount: 2,
				watchDurationSec: 21_000,
				thumbUrl: '/api/v1/media/77/thumb?serverId=srv-plex-1',
				mediaAvailable: true
			},
			{
				ratingKey: '77',
				serverId: 'srv-plex-2',
				mediaType: 'movie',
				title: 'Akira',
				playCount: 2,
				rewatchCount: 1,
				watchDurationSec: 12_000,
				thumbUrl: '/api/v1/media/77/thumb?serverId=srv-plex-2',
				mediaAvailable: true
			}
		],
		topPlatforms: [],
		topClients: [],
		decisionBreakdown: {
			directPlay: 4,
			directStream: 0,
			transcode: 0,
			hwTranscode: 0,
			total: 4,
			directPlayPercent: 100,
			directStreamPercent: 0,
			transcodePercent: 0,
			hwTranscodePercent: 0
		},
		playsByMonth: [{ month: 11, monthName: 'Nov', playCount: 4, watchDurationSec: 14_400 }]
	};
}

describe('Multi-Plex / Multi-Jellyfin frontend defect coverage', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.setupRequired = false;
		authStore.principal = makeAdminPrincipal();
		serversStore.servers = [];
		serversStore.loaded = false;
		serversStore.loading = false;
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		authStore.loading = true;
		pageState.url = new URL('http://localhost/info');
	});

	it('F1: /info preserves serverId when redirecting to /history?media=...', async () => {
		pageState.url = new URL('http://localhost/info?rating_key=42&serverId=srv-plex-2');
		render(InfoPage);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/history?media=42&serverId=srv-plex-2', {
				replaceState: true
			});
		});
	});

	it('F2: WrappedSection renders topMovies/topShows/mostRewatched without each_key_duplicate when two Plex servers share ratingKeys', async () => {
		const wrapped = makeWrappedWithCollidingRatingKeys();
		render(WrappedSection, {
			props: {
				wrapped,
				year: 2026,
				years: [2026],
				onyearchange: () => {},
				subjectName: 'Alice',
				analyticsMetric: 'plays',
				loading: false,
				error: null
			}
		});

		const openBtn = screen.getByRole('button', { name: /view|open|review|highlights|explore/i });
		await fireEvent.click(openBtn);

		await waitFor(() => {
			expect(screen.getAllByText('The Matrix').length).toBeGreaterThan(0);
			expect(screen.getAllByText('Spirited Away').length).toBeGreaterThan(0);
			expect(screen.getAllByText('Breaking Bad').length).toBeGreaterThan(0);
			expect(screen.getAllByText('Severance').length).toBeGreaterThan(0);
		});
	});

	it('F3: LibrarySectionDetail renders multi-server stale media items without each_key_duplicate when Plex A and Plex B share ratingKey', async () => {
		const stats: LibraryStatsResponse = {
			section: {
				id: '1',
				serverId: 'srv-plex-1',
				sectionKey: '1',
				title: 'Movies',
				sectionType: 'movie',
				itemCount: 2,
				childCount: 0,
				leafCount: 2,
				totalSizeBytes: 2_000,
				totalDurationMs: 2_000,
				updatedAtMs: 1_000
			},
			byResolution: {},
			byVideoCodec: {},
			byAudioCodec: {},
			snapshots: [],
			growth: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/{id}/stale') {
				return {
					data: {
						items: [
							{
								serverId: 'srv-plex-1',
								serverName: 'Plex A',
								serverType: 'plex',
								sectionKey: '1',
								ratingKey: '42',
								title: 'The Matrix',
								mediaType: 'movie',
								year: 1999,
								fileSizeBytes: 5_000_000_000,
								addedAtMs: 1_600_000_000_000,
								lastPlayedAtMs: null,
								daysSinceActivity: 400,
								playCount: 0,
								neverPlayed: true
							},
							{
								serverId: 'srv-plex-2',
								serverName: 'Plex B',
								serverType: 'plex',
								sectionKey: '1',
								ratingKey: '42',
								title: 'Spirited Away',
								mediaType: 'movie',
								year: 2001,
								fileSizeBytes: 6_000_000_000,
								addedAtMs: 1_600_000_000_000,
								lastPlayedAtMs: null,
								daysSinceActivity: 350,
								playCount: 0,
								neverPlayed: true
							}
						],
						totalCount: 2,
						totalStaleCount: 2,
						totalSizeBytes: 11_000_000_000,
						totalStaleSizeBytes: 11_000_000_000,
						neverPlayedCount: 2,
						dormantCount: 0,
						totalItems: 2,
						inactiveDays: 180,
						offset: 0,
						limit: 25
					},
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: null,
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as typeof api.GET);

		render(LibrarySectionDetail, {
			props: {
				stats,
				recentItems: [],
				initialTab: 'hygiene'
			}
		});

		await waitFor(() => {
			expect(screen.getAllByText('The Matrix').length).toBeGreaterThan(0);
			expect(screen.getAllByText('Spirited Away').length).toBeGreaterThan(0);
		});
	});

	it('F4: BarChart renders stacked segments for two unlinked users sharing the same display name without each_key_duplicate', () => {
		const points: BarPoint[] = [
			{
				id: '2026-05-10',
				label: '10',
				subLabel: 'May',
				value: 5,
				ariaLabel: 'May 10: 5 plays',
				segments: [
					{ label: 'Alex', value: 3, colorClass: 'bg-accent' },
					{ label: 'Alex', value: 2, colorClass: 'bg-indigo' }
				]
			}
		];

		expect(() => render(BarChart, { props: { points } })).not.toThrow();
	});

	it('F5: AdminPage still offers a Connect/Reconnect action when disconnecting one of two Plex servers', async () => {
		pageState.url = new URL('http://localhost/admin?section=servers');
		const twoPlexServers: AdminServerStatusDto[] = [
			{
				id: 'srv-plex-1',
				name: 'Plex One',
				serverType: 'plex',
				configured: true,
				credentialSource: 'STORED_ENCRYPTED',
				envManaged: false,
				envKey: null,
				machineId: 'mach-1',
				baseUrl: 'http://plex1:32400',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: true,
				canRemove: true
			},
			{
				id: 'srv-plex-2',
				name: 'Plex Two',
				serverType: 'plex',
				configured: false,
				credentialSource: 'NOT_CONFIGURED',
				envManaged: false,
				envKey: null,
				machineId: 'mach-2',
				baseUrl: 'http://plex2:32400',
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				canDisconnect: false,
				canRemove: true
			}
		];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/servers') {
				return {
					data: {
						servers: twoPlexServers,
						encryptionKeyConfigured: true,
						maxServers: 10,
						activeCount: 1
					},
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { keys: [], rules: [], entries: [], items: [], totalCount: 0, targets: [], jobs: [] },
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as typeof api.GET);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Plex Two')).toBeTruthy();
		});

		// Disconnected Plex Two must STILL have a Connect with Plex action even while Plex One is configured.
		expect(screen.getByRole('button', { name: /connect with plex/i })).toBeTruthy();
	});

	it('F6: TerminateStreamSheet always sends stream.serverId even if serversStore.hasMultipleServers is false', async () => {
		serversStore.servers = [];
		serversStore.loaded = false;
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				sessionKey: '1',
				sessionId: 'sess-b-1',
				status: 'TERMINATED',
				message: 'Terminated'
			},
			error: undefined,
			response: new Response(null, { status: 200 })
		} as Awaited<ReturnType<typeof api.POST>>);

		const stream: ActiveStreamDto = {
			serverId: 'srv-plex-2',
			serverName: 'Plex Two',
			serverType: 'plex',
			sessionKey: '1',
			sessionId: 'sess-b-1',
			state: 'playing',
			progressPercent: 50,
			viewOffsetMs: 60_000,
			startedAtMs: 1_700_000_000_000,
			lastSeenAtMs: 1_700_000_060_000,
			pausedDurationSec: 0,
			user: { id: 'u-2', username: 'bob', displayName: 'Bob' },
			media: { ratingKey: '100', mediaType: 'movie', title: 'Spirited Away', durationMs: 120_000 },
			player: { name: 'Shield', product: 'Plex', platform: 'Android', location: 'lan' },
			technical: { streamDecision: 'direct_play', hwTranscode: false, throttled: false }
		};

		render(TerminateStreamSheet, {
			props: {
				stream,
				open: true,
				onOpenChange: () => {}
			}
		});

		const submitBtn = screen.getByRole('button', { name: /terminate stream/i });
		await fireEvent.click(submitBtn);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/streams/{sessionId}/terminate',
				expect.objectContaining({
					params: expect.objectContaining({
						query: { serverId: 'srv-plex-2' }
					})
				})
			);
		});
	});
});
