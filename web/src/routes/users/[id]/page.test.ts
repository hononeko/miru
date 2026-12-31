import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { page } from '$app/state';
import { api } from '$api/client';
import type { UserDetailResponse, UserStatsResponse, WrappedStatsResponse } from '$api/types';
import { consumePendingUsersNotice } from '$lib/accounts';
import { queryKeys } from '$lib/query/queryKeys';
import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
import { resolveBrowserTimeZone } from '$lib/wrappedHighlights';
import { getDefaultWrappedYear } from '$lib/wrappedSeason';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import UserProfilePage from './+page.svelte';

vi.mock('$app/state', async () => {
	const { SvelteMap } = await import('svelte/reactivity');
	const paramMap = new SvelteMap<string, string>([['id', 'u-1']]);
	return {
		page: {
			params: {
				get id() {
					return paramMap.get('id') ?? '';
				},
				set id(value: string) {
					paramMap.set('id', value);
				}
			},
			url: new URL('http://localhost/users/u-1')
		}
	};
});

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

const sampleDetail: UserDetailResponse = {
	user: {
		id: 'u-1',
		serverId: 'srv-1',
		externalUserId: '101',
		username: 'vehkiya',
		displayName: 'Vehkiya',
		hasCustomDisplayName: false,
		isAdmin: true,
		isStreaming: false,
		activeStreamCount: 0,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 10,
		totalWatchDurationSec: 36_000,
		avatarUrl: null,
		trackingIgnored: false
	},
	activeStreams: [],
	recentPlays: [],
	totalPlays: 10,
	totalWatchDurationSec: 36_000,
	topClients: [],
	topPlatforms: [],
	decisionBreakdown: {
		directPlay: 10,
		directStream: 0,
		transcode: 0,
		hwTranscode: 0,
		total: 10,
		directPlayPercent: 100,
		directStreamPercent: 0,
		transcodePercent: 0,
		hwTranscodePercent: 0
	},
	libraryBreakdown: []
};

const sampleStats: UserStatsResponse = {
	userId: 'u-1',
	username: 'vehkiya',
	displayName: 'Vehkiya',
	range: '30d',
	fromMs: 1_700_000_000_000,
	timeZone: 'UTC',
	totalPlays: 10,
	totalWatchDurationSec: 36_000,
	averageCompletionPercent: 95,
	completedPlays: 9,
	longestBingeStreakDays: 3,
	maxDailyPlays: 4,
	playsPerDay: [],
	topMovies: [],
	topShows: [],
	mostRewatched: [],
	decisionBreakdown: {
		directPlay: 10,
		directStream: 0,
		transcode: 0,
		hwTranscode: 0,
		total: 10,
		directPlayPercent: 100,
		directStreamPercent: 0,
		transcodePercent: 0,
		hwTranscodePercent: 0
	},
	topPlatforms: [],
	topPlayerPlatforms: [],
	libraryBreakdown: []
};

const sampleWrapped: WrappedStatsResponse = {
	year: getDefaultWrappedYear(),
	timeZone: 'UTC',
	userId: 'u-1',
	username: 'vehkiya',
	displayName: 'Vehkiya',
	totalPlays: 10,
	totalWatchDurationSec: 36_000,
	completedPlays: 9,
	averageCompletionPercent: 95,
	longestBingeStreakDays: 3,
	activeDaysCount: 5,
	uniqueMoviesCount: 2,
	uniqueShowsCount: 1,
	uniqueTracksCount: 0,
	totalMusicPlays: 0,
	totalListenDurationSec: 0,
	peakMonth: 'Nov',
	peakDayOfWeek: 'Tue',
	topMovies: [],
	topShows: [],
	mostRewatched: [],
	topPlatforms: [],
	topClients: [],
	decisionBreakdown: sampleStats.decisionBreakdown,
	playsByMonth: []
};

describe('User profile Most Rewatched card', () => {
	beforeEach(() => {
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		streamsStore.disconnect();
		serversStore.reset();
		authStore.principal = null;
	});

	it('renders the Most Rewatched heading with displayed range and without a confusing refresh-like repeat icon (F19)', async () => {
		render(UserProfilePage);

		const heading = await screen.findByRole('heading', { name: 'Most Rewatched (30d)' });
		await waitFor(() => {
			expect(heading).toBeTruthy();
		});
		expect(heading.parentElement?.querySelector('svg')).toBeNull();
	});

	it('renders Most Rewatched items with qualifying completedPlayCount, interactive affordances, and opens MediaDetailsModal on click', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const rewatchedStats: UserStatsResponse = {
			...sampleStats,
			mostRewatched: [
				{
					ratingKey: 'rk-ep',
					mediaType: 'episode',
					title: 'Pilot',
					grandparentTitle: 'Severance',
					playCount: 6,
					completedPlayCount: 4,
					rewatchCount: 3,
					watchDurationSec: 14_400
				}
			]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: rewatchedStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);

		const btn = await screen.findByRole('button', { name: /Severance · Pilot/ });
		expect(btn.className).toContain('bg-elevated');
		expect(btn.className).not.toContain('border-border/70');
		expect(btn.querySelector('svg')).toBeTruthy();
		expect(screen.getByText('4x')).toBeTruthy();
		expect(screen.queryByText('6x')).toBeNull();
		expect(screen.getByText('4 watches · 4h 0m')).toBeTruthy();

		await fireEvent.click(btn);
		expect(openSpy).toHaveBeenCalledWith(
			'rk-ep',
			expect.objectContaining({ serverId: 'srv-1', title: 'Severance · Pilot' })
		);
		expect(screen.getByRole('link', { name: /View full history/ }).getAttribute('href')).toBe('/history?userId=u-1');
	});

	it('renders the Players & OS card with combined Player · OS rows and deduplicates identical or unknown labels', async () => {
		const pairedStats: UserStatsResponse = {
			...sampleStats,
			totalPlays: 10,
			topPlatforms: [
				{ platform: 'tvOS', playCount: 4, watchDurationSec: 14_400, percent: 40 },
				{ platform: 'Android TV', playCount: 6, watchDurationSec: 21_600, percent: 60 }
			],
			topPlayerPlatforms: [
				{ player: 'Infuse', platform: 'tvOS', playCount: 4, watchDurationSec: 14_400, percent: 40 },
				{ player: 'Android TV', platform: 'Android TV', playCount: 3, watchDurationSec: 10_800, percent: 30 },
				{ player: 'Unknown', platform: 'Chrome', playCount: 2, watchDurationSec: 7_200, percent: 20 },
				{ player: 'Custom Player', platform: null, playCount: 1, watchDurationSec: 3_600, percent: 10 }
			]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: pairedStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(UserProfilePage);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Players & OS' })).toBeTruthy();
		});
		expect(screen.queryByRole('heading', { name: 'Top Platforms' })).toBeNull();

		// Paired Player · OS row
		expect(container.querySelector('[title="Infuse · tvOS"]')).toBeTruthy();
		// Deduplicated identical Player == OS row
		expect(container.querySelector('[title="Android TV"]')).toBeTruthy();
		expect(container.querySelector('[title="Android TV · Android TV"]')).toBeNull();
		// Unknown player falls back to OS without "Unknown ·"
		expect(container.querySelector('[title="Chrome"]')).toBeTruthy();
		expect(container.querySelector('[title="Unknown · Chrome"]')).toBeNull();
		// Missing platform renders player alone
		expect(container.querySelector('[title="Custom Player"]')).toBeTruthy();
	});

	it('renders linked ServerBadges, recent play server badges, and narrows endpoints via ServerFilterBar', async () => {
		serversStore.servers = [
			{
				id: 'srv-1',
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
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISABLED'
			}
		];
		serversStore.loaded = true;

		const multiDetail: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'acc-vehkiya',
				accountId: 'acc-vehkiya',
				linkedProfiles: [
					{
						userId: 'u-1',
						serverId: 'srv-1',
						serverName: 'Home Plex',
						serverType: 'plex',
						externalUserId: '101',
						username: 'vehkiya',
						displayName: 'Vehkiya',
						isAdmin: true,
						trackingIgnored: false
					},
					{
						userId: 'u-jf',
						serverId: 'srv-jf',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						externalUserId: 'jf-101',
						username: 'vehkiya_jf',
						displayName: 'Vehkiya',
						isAdmin: false,
						trackingIgnored: false
					}
				]
			},
			recentPlays: [
				{
					id: 'play-jf-1',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					ratingKey: 'jf-m1',
					mediaType: 'movie',
					title: 'Arrival',
					durationMs: 6_000_000,
					viewOffsetMs: 6_000_000,
					watchedDurationSec: 6_000,
					pausedDurationSec: 0,
					completionPercent: 100,
					isWatched: true,
					streamDecision: 'direct_play',
					hwTranscode: false,
					startedAtMs: 1_700_000_000_000,
					stoppedAtMs: 1_700_000_006_000
				}
			]
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: multiDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await waitFor(() => {
			expect(screen.getByText(/Linked across 2 servers/)).toBeTruthy();
			expect(screen.getAllByText('PLEX · Home Plex').length).toBeGreaterThan(0);
			expect(screen.getAllByText('JELLYFIN · Studio Jellyfin · Disconnected').length).toBeGreaterThan(0);
			expect(screen.getAllByText('Studio Jellyfin · Disconnected').length).toBeGreaterThan(0);
		});

		const expectedTz = resolveBrowserTimeZone();
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/, pressed: false }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/users/{id}', {
				params: { path: { id: 'u-1' }, query: { serverId: 'srv-jf' } },
				signal: expect.any(AbortSignal)
			});
			expect(getSpy).toHaveBeenCalledWith('/api/v1/users/{id}/stats', {
				params: {
					path: { id: 'u-1' },
					query: { range: '30d', metric: 'plays', serverId: 'srv-jf', ...(expectedTz ? { tz: expectedTz } : {}) }
				},
				signal: expect.any(AbortSignal)
			});
		});
		// Year in Review stays aggregated across all servers, never sends serverId, and shows explicit All servers scope note (F6)
		const wrappedCalls = (getSpy.mock.calls as unknown as Array<[string, unknown]>).filter(
			([url]) => url === '/api/v1/stats/wrapped/{year}'
		);
		expect(wrappedCalls).toHaveLength(1);
		expect(wrappedCalls[0][1]).toEqual({
			params: {
				path: { year: getDefaultWrappedYear() },
				query: {
					userId: 'u-1',
					metric: 'plays',
					...(expectedTz ? { tz: expectedTz } : {})
				}
			},
			signal: expect.any(AbortSignal)
		});
		expect(screen.getByText('All servers')).toBeTruthy();
		expect(screen.getByText(/Combined across all servers.*not filtered to Studio Jellyfin/)).toBeTruthy();
	});
});

describe('User profile name', () => {
	const detailNamed = (name: string, custom: boolean): UserDetailResponse => ({
		...sampleDetail,
		user: {
			...sampleDetail.user,
			username: 'mom42',
			displayName: name,
			hasCustomDisplayName: custom,
			isAdmin: false,
			linkedProfiles: [
				{
					userId: 'u-1',
					serverId: 'srv-1',
					serverName: 'Home Plex',
					serverType: 'plex',
					externalUserId: '101',
					username: 'mom42',
					displayName: 'Margaret',
					isAdmin: false,
					trackingIgnored: false
				}
			]
		}
	});

	let currentDetail: UserDetailResponse;

	beforeEach(() => {
		authStore.loading = false;
		currentDetail = detailNamed('Margaret', false);
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: currentDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		streamsStore.disconnect();
		serversStore.reset();
		authStore.principal = null;
	});

	it('lets an admin rename the person in place, and shows the name they are saved with', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async () => {
			currentDetail = detailNamed('Grandma', true);
			return { data: currentDetail, response: new Response(null, { status: 200 }) };
		}) as never);
		render(UserProfilePage);

		expect(await screen.findByRole('heading', { name: 'Margaret' })).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		expect(screen.getByText('Home Plex · Margaret')).toBeTruthy();

		await fireEvent.input(screen.getByLabelText('Name'), { target: { value: 'Grandma' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save' }));

		await waitFor(() => expect(screen.getByRole('heading', { name: 'Grandma' })).toBeTruthy());
		expect(patchSpy).toHaveBeenCalledWith('/api/v1/users/{id}', {
			params: { path: { id: 'u-1' } },
			body: { displayName: 'Grandma' }
		});
		expect(screen.getByRole('status').textContent).toContain('Name saved.');
		expect(document.title).toContain('Grandma');

		// Set in Miru now, so it can go back to the server's name
		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		expect((screen.getByLabelText('Name') as HTMLInputElement).value).toBe('Grandma');
		expect(screen.getByRole('button', { name: 'Use server names' })).toBeTruthy();
	});

	it('shows no name editor to someone without the admin role', async () => {
		authStore.principal = {
			accountId: 'acc-2',
			username: 'mom',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const patchSpy = vi.spyOn(api, 'PATCH');
		render(UserProfilePage);

		expect(await screen.findByText('Administrator role is required to view user profiles.')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Edit name' })).toBeNull();
		expect(screen.queryByLabelText('Name')).toBeNull();
		expect(patchSpy).not.toHaveBeenCalled();
	});

	it('shows truthful paused/playing stream badge, adaptive transcodes, library names, zero-day slots, and em-dash empty tiles', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date('2026-11-30T12:00:00.000Z'));
			authStore.principal = {
				accountId: 'acc-1',
				username: 'admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: [],
				authSource: 'SESSION_COOKIE',
				avatarUrl: null
			};
			serversStore.servers = [
				{
					id: 'srv-1',
					name: 'Home Plex',
					serverType: 'plex',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				},
				{
					id: 'srv-2',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				}
			];
			serversStore.loaded = true;

			const pausedStream = {
				serverId: 'srv-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				sessionKey: 's-1',
				sessionId: 's-1',
				user: { id: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', avatarUrl: null },
				media: {
					ratingKey: 'rk-bear',
					mediaType: 'episode',
					title: 'Tomorrow',
					grandparentTitle: 'The Bear',
					parentIndex: 3,
					mediaIndex: 1,
					durationMs: 2_100_000
				},
				player: { name: 'TV', platform: 'tvOS', product: 'Plex', location: 'lan' },
				technical: { streamDecision: 'transcode', hwTranscode: false, throttled: false },
				state: 'paused',
				viewOffsetMs: 500_000,
				progressPercent: 24,
				startedAtMs: 1_700_000_000_000,
				lastSeenAtMs: 1_700_000_010_000,
				pausedDurationSec: 30
			};
			streamsStore.status = 'connected';
			streamsStore.streams = [pausedStream];

			const pausedDetail: UserDetailResponse = {
				...sampleDetail,
				user: { ...sampleDetail.user, isStreaming: true, activeStreamCount: 1 },
				activeStreams: [pausedStream]
			};

			const swTranscodeStats: UserStatsResponse = {
				...sampleStats,
				totalPlays: 20,
				playsPerDay: [
					{ date: '2026-11-09', playCount: 2, watchDurationSec: 3_600, media: [], users: [] },
					{ date: '2026-11-14', playCount: 3, watchDurationSec: 5_400, media: [], users: [] }
				],
				decisionBreakdown: {
					directPlay: 1,
					directStream: 0,
					transcode: 19,
					hwTranscode: 0,
					total: 20,
					directPlayPercent: 5,
					directStreamPercent: 0,
					transcodePercent: 95,
					hwTranscodePercent: 0
				},
				libraryBreakdown: [
					{ librarySectionKey: '2', librarySectionTitle: 'TV Shows', playCount: 14, watchDurationSec: 25_000, percent: 70 },
					{ librarySectionKey: '1', librarySectionTitle: 'Movies', playCount: 6, watchDurationSec: 11_000, percent: 30 }
				]
			};

			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/users/{id}') {
					return { data: pausedDetail, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/users/{id}/stats') {
					return { data: swTranscodeStats, response: new Response(null, { status: 200 }) };
				}
				return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
			}) as never);

			const { container } = render(UserProfilePage);

			await waitFor(() => {
				expect(screen.getByText('Paused · The Bear S03E01 · Home Plex')).toBeTruthy();
			});
			expect(container.textContent).not.toContain('WATCHING');
			expect(container.textContent).not.toContain('Last seen Active now');
			expect(container.textContent).toContain('Active now');

			// Adaptive Transcodes tile shows 95.0% and "19 SW transcodes" instead of "0.0% · 0 GPU"
			expect(screen.getAllByText('95.0%').length).toBeGreaterThanOrEqual(1);
			expect(screen.getByText('19 SW transcodes')).toBeTruthy();
			expect(container.textContent).not.toContain('0 GPU');
			expect(container.textContent).not.toContain('Remux');

			// Library breakdown shows library names, not "Sec 2"
			expect(screen.getByText('TV Shows · 70%')).toBeTruthy();
			expect(screen.getByText('Movies · 30%')).toBeTruthy();
			expect(container.textContent).not.toContain('Sec 2');

			// 30d Daily Activity fills all 30 day slots
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ })).toHaveLength(30);

			// Zero plays shows em-dash + "No plays yet" rather than 0.0%
			cleanup();
			const emptyStats: UserStatsResponse = {
				...sampleStats,
				totalPlays: 0,
				totalWatchDurationSec: 0,
				averageCompletionPercent: 0,
				completedPlays: 0,
				longestBingeStreakDays: 0,
				maxDailyPlays: 0,
				playsPerDay: [],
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
				if (url === '/api/v1/users/{id}') {
					return { data: { ...sampleDetail, totalPlays: 0, totalWatchDurationSec: 0 }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/users/{id}/stats') {
					return { data: emptyStats, response: new Response(null, { status: 200 }) };
				}
				return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
			}) as never);

			const emptyRender = render(UserProfilePage);
			await waitFor(() => {
				expect(screen.getAllByText('No plays in 30d').length).toBe(4);
				expect(screen.getAllByText('No plays yet').length).toBe(3);
			});
			expect(emptyRender.container.textContent).not.toContain('0.0%');

			// Audio-only track transcodes are broken out separately instead of being lumped into SW transcodes
			cleanup();
			const audioOnlyStats: UserStatsResponse = {
				...sampleStats,
				totalPlays: 10,
				decisionBreakdown: {
					directPlay: 7,
					directStream: 0,
					transcode: 3,
					hwTranscode: 1,
					audioTranscode: 2,
					total: 10,
					directPlayPercent: 70,
					directStreamPercent: 0,
					transcodePercent: 30,
					hwTranscodePercent: 10,
					audioTranscodePercent: 20
				}
			};
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/users/{id}') {
					return { data: sampleDetail, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/users/{id}/stats') {
					return { data: audioOnlyStats, response: new Response(null, { status: 200 }) };
				}
				return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
			}) as never);

			render(UserProfilePage);
			await waitFor(() => {
				expect(screen.getByText('1 HW · 2 Audio')).toBeTruthy();
			});
			expect(screen.queryByText(/SW/)).toBeNull();
		} finally {
			vi.useRealTimers();
		}
	});

	it('shows Miru account role badge and Manage button when linked, or Connect Account when media-only', async () => {
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const linkedDetail: UserDetailResponse = {
			...sampleDetail,
			user: { ...sampleDetail.user, id: 'acc-2', accountId: 'acc-2', isAdmin: true }
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: linkedDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: {
						accounts: [
							{
								id: 'acc-2',
								username: 'vehkiya',
								email: null,
								role: 'USER',
								roleMode: 'MANUAL',
								disabled: false,
								authProvider: 'LOCAL',
								linkedMediaUserIds: ['u-1'],
								mediaUserLinkMode: 'MANUAL',
								emailVerified: null,
								createdAtMs: 1_700_000_000_000,
								updatedAtMs: 1_700_000_000_000
							}
						],
						emailLinkingEnabled: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		// Favors Miru role ('User') instead of Plex isAdmin: true
		await waitFor(() => expect(screen.getByRole('button', { name: 'Manage' })).toBeTruthy());
		expect(screen.getByText('User')).toBeTruthy();
		expect(screen.queryByText('Admin')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Manage' }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · vehkiya' })).toBeTruthy(), {
			timeout: 5000
		});
	});

	it('links the Year in Review Full Page action to /wrapped during Dec 1–Jan 7 and omits it off-season', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date(2026, 11, 15, 12, 0, 0));
			const year = getDefaultWrappedYear();
			authStore.principal = {
				accountId: 'acc-1',
				username: 'admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: [],
				authSource: 'SESSION_COOKIE',
				avatarUrl: null
			};
			render(UserProfilePage);

			const fullPageLink = await screen.findByRole('link', { name: /Full Page/ });
			expect(fullPageLink.getAttribute('href')).toBe(`/wrapped?userId=u-1&year=${year}`);

			// Changing the Wrapped year updates the Full Page link
			await fireEvent.click(screen.getByRole('radio', { name: String(year - 1) }));
			await waitFor(() => {
				expect(screen.getByRole('link', { name: /Full Page/ }).getAttribute('href')).toBe(
					`/wrapped?userId=u-1&year=${year - 1}`
				);
			});

			// Viewing own linked profile omits userId so /wrapped opens directly in personal mode
			cleanup();
			authStore.principal = {
				accountId: 'acc-1',
				username: 'admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: ['u-1'],
				authSource: 'SESSION_COOKIE',
				avatarUrl: null
			};
			render(UserProfilePage);

			const ownFullPageLink = await screen.findByRole('link', { name: /Full Page/ });
			expect(ownFullPageLink.getAttribute('href')).toBe(`/wrapped?year=${year}`);

			// Off-season (Jul 15): omits Full Page link while keeping inline WrappedSection
			cleanup();
			vi.setSystemTime(new Date(2026, 6, 15, 12, 0, 0));
			render(UserProfilePage);
			await screen.findByRole('heading', { name: 'Highlights' });
			expect(screen.queryByRole('link', { name: /Full Page/ })).toBeNull();
		} finally {
			vi.useRealTimers();
		}
	});

	it('avoids crowning a 1-play movie in the WrappedSection summary tile when a top show exists', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const onePlayMovieWrapped: WrappedStatsResponse = {
			...sampleWrapped,
			uniqueMoviesCount: 3,
			topMovies: [{ ratingKey: 'm-1', title: 'Three Hour Epic', playCount: 1, watchDurationSec: 10_800 }],
			topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 12, watchDurationSec: 43_200 }]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			return { data: onePlayMovieWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);

		await waitFor(() => expect(screen.getByText('Top Show & Movies')).toBeTruthy());
		expect(screen.getByText('Severance')).toBeTruthy();
		expect(screen.getByText('3 movies watched')).toBeTruthy();
		expect(screen.queryByText('Three Hour Epic')).toBeNull();
	});
});

interface Deferred<T> {
	promise: Promise<T>;
	resolve: (value: T) => void;
}

function deferred<T>(): Deferred<T> {
	let resolve!: (value: T) => void;
	const promise = new Promise<T>((res) => {
		resolve = res;
	});
	return { promise, resolve };
}

describe('User profile flicker prevention (MRU-131)', () => {
	const twoServers = [
		{
			id: 'srv-1',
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
	];

	const linkedAccountDetail = (canonicalId: string, serverId: string, totalPlays: number): UserDetailResponse => ({
		...sampleDetail,
		user: {
			...sampleDetail.user,
			id: canonicalId,
			accountId: 'acc-vehkiya',
			serverId,
			displayName: 'Vehkiya',
			linkedProfiles: [
				{
					userId: 'u-1',
					serverId: 'srv-1',
					serverName: 'Home Plex',
					serverType: 'plex',
					externalUserId: '101',
					username: 'vehkiya',
					displayName: 'Vehkiya',
					isAdmin: true,
					trackingIgnored: false
				},
				{
					userId: 'u-jf',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					externalUserId: 'jf-101',
					username: 'vehkiya_jf',
					displayName: 'Vehkiya',
					isAdmin: false,
					trackingIgnored: false
				}
			]
		},
		totalPlays,
		totalWatchDurationSec: totalPlays * 1_800
	});

	beforeEach(() => {
		clearRouteCache();
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		serversStore.servers = twoServers;
		serversStore.loaded = true;
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		serversStore.reset();
		authStore.principal = null;
	});

	it('keeps the page, UserNameEditor, and WrappedSection mounted with zero loading flashes when switching servers on a linked account where detail.user.id !== routeId', async () => {
		const jfDetailDeferred = deferred<{ data: UserDetailResponse; response: Response }>();
		const jfStatsDeferred = deferred<{ data: UserStatsResponse; response: Response }>();

		vi.spyOn(api, 'GET').mockImplementation(((url: string, opts?: { params?: { query?: Record<string, unknown> } }) => {
			const sid = opts?.params?.query?.serverId;
			if (url === '/api/v1/users/{id}') {
				if (sid === 'srv-jf') return jfDetailDeferred.promise;
				return Promise.resolve({
					data: linkedAccountDetail('acc-vehkiya', 'srv-1', 42),
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/users/{id}/stats') {
				if (sid === 'srv-jf') return jfStatsDeferred.promise;
				return Promise.resolve({
					data: { ...sampleStats, range: '30d', totalPlays: 42 },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/stats/wrapped/{year}') {
				return Promise.resolve({
					data: { ...sampleWrapped, totalPlays: 42 },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: { accounts: [], users: [] }, response: new Response(null, { status: 200 }) });
		}) as never);

		render(UserProfilePage);

		const headingBefore = await screen.findByRole('heading', { level: 1, name: 'Vehkiya' });
		expect(await screen.findByText(/42 plays across/)).toBeTruthy();

		// Switch to Studio Jellyfin while detail & stats responses are still in flight
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/, pressed: false }));
		await tick();

		// Zero full-page or WrappedSection loading flashes while in flight
		expect(screen.queryByText(/Loading user profile/)).toBeNull();
		expect(screen.queryByText(/Loading .* Year in Review/)).toBeNull();
		expect(screen.getByRole('heading', { level: 1, name: 'Vehkiya' })).toBe(headingBefore);
		expect(screen.getByText(/42 plays across/)).toBeTruthy();

		// Resolve with a server-scoped detail.user.id ('u-jf') that differs from routeId ('u-1')
		jfDetailDeferred.resolve({
			data: linkedAccountDetail('u-jf', 'srv-jf', 12),
			response: new Response(null, { status: 200 })
		});
		jfStatsDeferred.resolve({
			data: { ...sampleStats, range: '30d', totalPlays: 12 },
			response: new Response(null, { status: 200 })
		});

		await waitFor(() => {
			expect(screen.getByText('12')).toBeTruthy();
		});
		// Year in Review stays all-servers aggregated and UserNameEditor heading remained mounted
		expect(screen.getByText(/42 plays across/)).toBeTruthy();
		expect(screen.getByRole('heading', { level: 1, name: 'Vehkiya' })).toBe(headingBefore);
	});

	it('keeps DailyActivityPanel and KPI labels on the loaded stats.range until 90d/all resolves and skips redundant /users/{id} refetches', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date('2026-11-30T12:00:00.000Z'));
			const stats90dDeferred = deferred<{ data: UserStatsResponse; response: Response }>();
			const statsAllDeferred = deferred<{ data: UserStatsResponse; response: Response }>();

			const plays30d = [
				{ date: '2026-11-10', playCount: 2, watchDurationSec: 3_600, media: [], users: [] },
				{ date: '2026-11-29', playCount: 5, watchDurationSec: 9_000, media: [], users: [] }
			];
			const plays90d = [
				{ date: '2026-09-10', playCount: 3, watchDurationSec: 5_400, media: [], users: [] },
				...plays30d
			];
			const playsAll = [
				{ date: '2026-05-01', playCount: 1, watchDurationSec: 1_800, media: [], users: [] },
				...plays90d
			];

			let detailCallCount = 0;
			vi.spyOn(api, 'GET').mockImplementation(((url: string, opts?: { params?: { query?: Record<string, unknown> } }) => {
				if (url === '/api/v1/users/{id}') {
					detailCallCount += 1;
					return Promise.resolve({
						data: linkedAccountDetail('acc-vehkiya', 'srv-1', 50),
						response: new Response(null, { status: 200 })
					});
				}
				if (url === '/api/v1/users/{id}/stats') {
					const r = opts?.params?.query?.range;
					if (r === '90d') return stats90dDeferred.promise;
					if (r === 'all') return statsAllDeferred.promise;
					return Promise.resolve({
						data: { ...sampleStats, range: '30d', totalPlays: 7, playsPerDay: plays30d },
						response: new Response(null, { status: 200 })
					});
				}
				if (url === '/api/v1/stats/wrapped/{year}') {
					return Promise.resolve({ data: sampleWrapped, response: new Response(null, { status: 200 }) });
				}
				return Promise.resolve({ data: { accounts: [], users: [] }, response: new Response(null, { status: 200 }) });
			}) as never);

			render(UserProfilePage);

			await waitFor(() => {
				expect(screen.getByRole('heading', { name: 'Plays Per Day (30d)' })).toBeTruthy();
			});
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ })).toHaveLength(30);
			expect(screen.getByText('Plays (30d)')).toBeTruthy();
			expect(screen.getByText('Watch Time (30d)')).toBeTruthy();
			expect(detailCallCount).toBe(1);

			// Click 90d while the 90d stats response is still pending
			await fireEvent.click(screen.getByRole('radio', { name: '90d' }));
			await tick();

			// Must NOT flash loading, must NOT prematurely switch to 90 zero-filled bars, must NOT refetch /users/{id}
			expect(screen.queryByText(/Loading user profile/)).toBeNull();
			expect(screen.getByRole('heading', { name: 'Plays Per Day (30d)' })).toBeTruthy();
			expect(screen.getByText('Plays (30d)')).toBeTruthy();
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ })).toHaveLength(30);
			expect(detailCallCount).toBe(1);

			// Resolve 90d -> updates atomically to 90d bars & KPI labels
			stats90dDeferred.resolve({
				data: { ...sampleStats, range: '90d', totalPlays: 10, playsPerDay: plays90d },
				response: new Response(null, { status: 200 })
			});

			await waitFor(() => {
				expect(screen.getByRole('heading', { name: 'Plays Per Day (90d)' })).toBeTruthy();
				expect(screen.getByText('Plays (90d)')).toBeTruthy();
			});
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ })).toHaveLength(90);

			// Click all while pending -> stays on 90d until 'all' resolves and still skips /users/{id}
			await fireEvent.click(screen.getByRole('radio', { name: 'all' }));
			await tick();

			expect(screen.queryByText(/Loading user profile/)).toBeNull();
			expect(screen.getByRole('heading', { name: 'Plays Per Day (90d)' })).toBeTruthy();
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ })).toHaveLength(90);
			expect(detailCallCount).toBe(1);

			statsAllDeferred.resolve({
				data: { ...sampleStats, range: 'all', totalPlays: 11, playsPerDay: playsAll },
				response: new Response(null, { status: 200 })
			});

			await waitFor(() => {
				expect(screen.getByRole('heading', { name: 'Plays Per Day (all)' })).toBeTruthy();
				expect(screen.getByText('Plays (all)')).toBeTruthy();
			});
			expect(screen.getAllByRole('button', { name: /\d{4}-\d{2}-\d{2}:/ }).length).toBeGreaterThan(90);
		} finally {
			vi.useRealTimers();
		}
	});

	it('discards stale out-of-order responses cleanly during rapid range and server switches', async () => {
		const slow90dStats = deferred<{ data: UserStatsResponse; response: Response }>();
		const fastAllStats = deferred<{ data: UserStatsResponse; response: Response }>();
		const slowPlexDetail = deferred<{ data: UserDetailResponse; response: Response }>();
		const slowPlexStats = deferred<{ data: UserStatsResponse; response: Response }>();
		const fastJfDetail = deferred<{ data: UserDetailResponse; response: Response }>();
		const fastJfStats = deferred<{ data: UserStatsResponse; response: Response }>();

		vi.spyOn(api, 'GET').mockImplementation(((url: string, opts?: { params?: { query?: Record<string, unknown> } }) => {
			const sid = opts?.params?.query?.serverId;
			const r = opts?.params?.query?.range;
			if (url === '/api/v1/users/{id}') {
				if (sid === 'srv-1') return slowPlexDetail.promise;
				if (sid === 'srv-jf') return fastJfDetail.promise;
				return Promise.resolve({
					data: linkedAccountDetail('acc-vehkiya', 'srv-1', 25),
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/users/{id}/stats') {
				if (sid === 'srv-1') return slowPlexStats.promise;
				if (sid === 'srv-jf') return fastJfStats.promise;
				if (r === '90d') return slow90dStats.promise;
				if (r === 'all') return fastAllStats.promise;
				return Promise.resolve({
					data: { ...sampleStats, range: '30d', totalPlays: 25 },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/stats/wrapped/{year}') {
				return Promise.resolve({ data: sampleWrapped, response: new Response(null, { status: 200 }) });
			}
			return Promise.resolve({ data: { accounts: [], users: [] }, response: new Response(null, { status: 200 }) });
		}) as never);

		render(UserProfilePage);
		await waitFor(() => expect(screen.getByText('Plays (30d)')).toBeTruthy());

		// Rapid range switch: 30d -> 90d -> all (all resolves before stale 90d)
		await fireEvent.click(screen.getByRole('radio', { name: '90d' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'all' }));

		fastAllStats.resolve({
			data: { ...sampleStats, range: 'all', totalPlays: 99 },
			response: new Response(null, { status: 200 })
		});
		await waitFor(() => {
			expect(screen.getByText('Plays (all)')).toBeTruthy();
			expect(screen.getByText('99')).toBeTruthy();
		});

		// Late 90d response must be ignored
		slow90dStats.resolve({
			data: { ...sampleStats, range: '90d', totalPlays: 55 },
			response: new Response(null, { status: 200 })
		});
		await tick();
		expect(screen.getByText('Plays (all)')).toBeTruthy();
		expect(screen.getByText('99')).toBeTruthy();
		expect(screen.queryByText('55')).toBeNull();

		// Rapid server switch: All -> Home Plex -> Studio Jellyfin (Jellyfin resolves before stale Home Plex)
		await fireEvent.click(screen.getByRole('button', { name: /Home Plex/, pressed: false }));
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/, pressed: false }));
		expect(screen.queryByText(/Loading user profile/)).toBeNull();

		fastJfDetail.resolve({
			data: linkedAccountDetail('u-jf', 'srv-jf', 14),
			response: new Response(null, { status: 200 })
		});
		fastJfStats.resolve({
			data: { ...sampleStats, range: 'all', totalPlays: 14 },
			response: new Response(null, { status: 200 })
		});
		await waitFor(() => expect(screen.getByText('14')).toBeTruthy());

		// Stale Home Plex response arrives late and must be ignored
		slowPlexDetail.resolve({
			data: linkedAccountDetail('u-1', 'srv-1', 88),
			response: new Response(null, { status: 200 })
		});
		slowPlexStats.resolve({
			data: { ...sampleStats, range: 'all', totalPlays: 88 },
			response: new Response(null, { status: 200 })
		});
		await tick();
		expect(screen.getByText('14')).toBeTruthy();
		expect(screen.queryByText('88')).toBeNull();
	});

	it('renders WrappedSection titled Highlights (outside Dec 1–Jan 7) below DailyActivityPanel, Players & OS, and Recent Plays (F14)', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date(2026, 6, 15)); // Jul 15 (off-season)

			vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
				if (url === '/api/v1/users/{id}') {
					return Promise.resolve({
						data: linkedAccountDetail('acc-vehkiya', 'srv-1', 25),
						response: new Response(null, { status: 200 })
					});
				}
				if (url === '/api/v1/users/{id}/stats') {
					return Promise.resolve({
						data: { ...sampleStats, range: '30d', totalPlays: 25 },
						response: new Response(null, { status: 200 })
					});
				}
				if (url === '/api/v1/stats/wrapped/{year}') {
					return Promise.resolve({
						data: sampleWrapped,
						response: new Response(null, { status: 200 })
					});
				}
				return Promise.resolve({ data: { accounts: [], users: [] }, response: new Response(null, { status: 200 }) });
			}) as never);

			render(UserProfilePage);

			const highlightsHeading = await screen.findByRole('heading', { name: 'Highlights' });
			const dailyHeading = await screen.findByRole('heading', { name: /per day/i });
			const playersHeading = await screen.findByRole('heading', { name: 'Players & OS' });
			const recentPlaysHeading = await screen.findByRole('heading', { name: 'Recent Plays' });

			// Operational telemetry (Daily Activity, Players & OS, Recent Plays) must appear BEFORE Highlights (F14)
			expect(
				dailyHeading.compareDocumentPosition(highlightsHeading) & Node.DOCUMENT_POSITION_FOLLOWING
			).toBeTruthy();
			expect(
				playersHeading.compareDocumentPosition(highlightsHeading) & Node.DOCUMENT_POSITION_FOLLOWING
			).toBeTruthy();
			expect(
				recentPlaysHeading.compareDocumentPosition(highlightsHeading) & Node.DOCUMENT_POSITION_FOLLOWING
			).toBeTruthy();
		} finally {
			vi.useRealTimers();
		}
	});

	it('updates Wrapped year options and default year reactively when profile timezone loads across the Dec 1 boundary', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			// 2026-11-30T23:30:00Z is Nov 30 in UTC (default 2025) and Dec 1 in Asia/Tokyo (default 2026)
			vi.setSystemTime(new Date('2026-11-30T23:30:00.000Z'));
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };

			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { path?: { year?: number } } }) => {
				if (url === '/api/v1/users/{id}') {
					return {
						data: linkedAccountDetail('acc-vehkiya', 'srv-1', 25),
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/users/{id}/stats') {
					return {
						data: { ...sampleStats, range: '30d', totalPlays: 25 },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/stats/wrapped/{year}') {
					const year = opts?.params?.path?.year ?? 2025;
					return {
						data: { ...sampleWrapped, year },
						response: new Response(null, { status: 200 })
					};
				}
				return { data: { accounts: [], users: [] }, response: new Response(null, { status: 200 }) };
			}) as never);

			render(UserProfilePage);

			await waitFor(() => {
				expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year: 2025 },
						query: expect.objectContaining({ tz: 'UTC' })
					},
					signal: expect.any(AbortSignal)
				});
			});
			expect(screen.queryByRole('radio', { name: '2026' })).toBeNull();

			// Profile timezone loads as Asia/Tokyo -> Dec 1 -> switches Wrapped to 2026 and shows Year in Review
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
			await waitFor(() => {
				expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year: 2026 },
						query: expect.objectContaining({ tz: 'Asia/Tokyo' })
					},
					signal: expect.any(AbortSignal)
				});
			});
			const radio2026 = await screen.findByRole('radio', { name: '2026' });
			expect(radio2026.getAttribute('aria-checked')).toBe('true');
		} finally {
			vi.useRealTimers();
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		}
	});
});

describe('User profile P1 critique fixes (F4, F5, F7, F12, F13)', () => {
	beforeEach(() => {
		clearRouteCache();
		sessionStorage.clear();
		streamsStore.disconnect();
		(page.params as { id: string }).id = 'u-1';
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		sessionStorage.clear();
		streamsStore.disconnect();
		serversStore.reset();
		(page.params as { id: string }).id = 'u-1';
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
	});

	it('mounts CreateUnclaimedProfileSheet on /users/[id] and shows Connect Account in OIDC-only mode with synced media users (F12)', async () => {
		authStore.authMode = 'oidc';
		authStore.localEnabled = false;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		const connectBtn = await screen.findByRole('button', { name: 'Connect Account' });
		await fireEvent.click(connectBtn);

		const createUnclaimedBtn = await screen.findByRole('button', { name: 'Create Viewer Profile' });
		await fireEvent.click(createUnclaimedBtn);
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Create Viewer Profile' })).toBeTruthy()
		);
	});

	it('propagates accountsMetaQuery errors with Retry and gates Manage/Connect Account buttons (F5)', async () => {
		let failMeta = true;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				if (failMeta) {
					return {
						error: { status: 503, title: 'Unavailable', detail: 'Accounts store unavailable' },
						response: new Response(null, { status: 503 })
					};
				}
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		const alert = await screen.findByRole('alert');
		expect(alert.textContent).toContain('Accounts store unavailable');
		expect(screen.queryByRole('button', { name: 'Connect Account' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Manage' })).toBeNull();

		failMeta = false;
		await fireEvent.click(within(alert).getByRole('button', { name: 'Retry' }));
		await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Account' })).toBeTruthy());
	});

	it('redirects cleanly to /users with a preserved deletion notice when deleting the current merged account id (F13)', async () => {
		(page.params as { id: string }).id = 'acc-unclaimed-1';
		const unclaimedAccount = {
			id: 'acc-unclaimed-1',
			username: 'unclaimed-1',
			displayName: 'Alex Family',
			role: 'USER' as const,
			roleMode: 'MANUAL' as const,
			disabled: true,
			authProvider: 'UNCLAIMED' as const,
			linkedMediaUserIds: ['u-1'],
			mediaUserLinkMode: 'MANUAL' as const,
			emailVerified: null,
			createdAtMs: 1_700_000_000_000,
			updatedAtMs: 1_700_000_000_000
		};
		const mergedDetail: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'acc-unclaimed-1',
				accountId: 'acc-unclaimed-1',
				displayName: 'Alex Family'
			}
		};

		let detailFetchCount = 0;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				detailFetchCount += 1;
				return { data: mergedDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [unclaimedAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue({
			response: new Response(null, { status: 204 })
		} as never);
		const gotoMock = vi.mocked(goto);
		gotoMock.mockClear();

		render(UserProfilePage);
		await fireEvent.click(await screen.findByRole('button', { name: 'Manage' }));

		const tabs = await screen.findByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Account & Danger' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Delete' }));

		const confirmDialog = await screen.findByRole('dialog', {
			name: "Delete unclaimed profile 'Alex Family'?"
		});
		const fetchCountBeforeDelete = detailFetchCount;
		await fireEvent.click(within(confirmDialog).getByRole('button', { name: 'Hold to delete unclaimed profile' }));
		await fireEvent.click(
			within(confirmDialog).getByRole('button', { name: 'Click again to delete unclaimed profile' })
		);

		await waitFor(() =>
			expect(gotoMock).toHaveBeenCalledWith('/users', { replaceState: true })
		);
		expect(consumePendingUsersNotice()).toBe("Deleted unclaimed profile 'Alex Family'.");
		// Must NOT refetch the deleted profile id (which would 404)
		expect(detailFetchCount).toBe(fetchCountBeforeDelete);
	});

	it('disables pulse and labels active stream Stale when SSE is disconnected or server is stale (F7)', async () => {
		const playingStream = {
			serverId: 'srv-1',
			serverName: 'Home Plex',
			serverType: 'plex',
			sessionKey: 's-1',
			sessionId: 's-1',
			user: { id: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', avatarUrl: null },
			media: {
				ratingKey: 'rk-dune',
				mediaType: 'movie',
				title: 'Dune',
				durationMs: 7_200_000
			},
			player: { name: 'TV', platform: 'tvOS', product: 'Plex', location: 'lan' },
			technical: { streamDecision: 'direct_play', hwTranscode: false, throttled: false },
			state: 'playing',
			viewOffsetMs: 500_000,
			progressPercent: 7,
			startedAtMs: 1_700_000_000_000,
			lastSeenAtMs: 1_700_000_010_000,
			pausedDurationSec: 0
		};
		streamsStore.status = 'offline';
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return {
					data: { ...sampleDetail, user: { ...sampleDetail.user, isStreaming: true, activeStreamCount: 1 }, activeStreams: [playingStream] },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(UserProfilePage);
		await waitFor(() => expect(screen.getByText('Playing · Dune · Stale')).toBeTruthy());
		const statusPill = container.querySelector('[data-badge="status"]')!;
		expect(statusPill.className).toContain('bg-elevated');
		expect(statusPill.querySelector('.animate-ping-ring')).toBeNull();

		// Connecting live SSE immediately switches to pulsing green Playing
		streamsStore.status = 'connected';
		streamsStore.streams = [playingStream];
		await waitFor(() => expect(screen.getByText('Playing · Dune')).toBeTruthy());
		expect(container.querySelector('[data-badge="status"] .animate-ping-ring')).toBeTruthy();

		// Marking serversStore.stale stops pulse and flips back to Stale
		serversStore.stale = true;
		await waitFor(() => expect(screen.getByText('Playing · Dune · Stale')).toBeTruthy());
		expect(container.querySelector('[data-badge="status"] .animate-ping-ring')).toBeNull();
	});

	it('shows @username and truncated 32-char Jellyfin externalUserId with tooltip, range-honest empty copy, Libraries heading, and Recent Plays scope note (F18, F19, F27)', async () => {
		const jellyfinUuid = 'a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6';
		const unlinkedJellyfinDetail: UserDetailResponse = {
			...sampleDetail,
			totalPlays: 412,
			totalWatchDurationSec: 100_000,
			user: {
				...sampleDetail.user,
				username: 'jf_viewer',
				displayName: 'Jellyfin Viewer',
				externalUserId: jellyfinUuid,
				accountId: null
			}
		};
		const empty7dStats: UserStatsResponse = {
			...sampleStats,
			range: '7d',
			totalPlays: 0,
			totalWatchDurationSec: 0,
			completedPlays: 0,
			averageCompletionPercent: 0,
			longestBingeStreakDays: 0,
			maxDailyPlays: 0,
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
			},
			libraryBreakdown: [
				{ librarySectionTitle: 'Movies', playCount: 4, watchDurationSec: 7_200, percent: 100 }
			]
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: unlinkedJellyfinDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: empty7dStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		const { container } = render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Jellyfin Viewer' });

		// F18: Unlinked header shows @username and truncated UUID with full-ID tooltip
		const header = screen.getByTestId('page-header');
		expect(header.textContent).toContain('@jf_viewer');
		expect(header.textContent).toContain('#a1b2c3d4…');
		expect(header.textContent).not.toContain(jellyfinUuid);
		expect(container.querySelector(`[title="External ID: ${jellyfinUuid}"]`)).toBeTruthy();

		// F19: Range-honest empty copy, Most Rewatched (7d), and Recent Plays scope note
		expect(screen.getAllByText('No plays in 7d').length).toBe(4);
		expect(screen.getByText('412 lifetime plays')).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Most Rewatched (7d)' })).toBeTruthy();
		expect(screen.getByText('Latest across all time')).toBeTruthy();

		// F27: Libraries subheading above libraryBreakdown tags
		expect(screen.getByRole('heading', { name: 'Libraries' })).toBeTruthy();
	});

	it('decouples statsQuery.error from detailQuery so header, Manage, and Recent Plays stay usable with Retry buttons (F24)', async () => {
		let failStats = true;
		let failWrapped = true;
		const linkedAccount = {
			id: 'acc-1',
			username: 'vehkiya',
			email: 'v@miru.local',
			displayName: 'Vehkiya',
			role: 'USER' as const,
			roleMode: 'MANUAL' as const,
			disabled: false,
			authProvider: 'LOCAL' as const,
			linkedMediaUserIds: ['u-1'],
			mediaUserLinkMode: 'MANUAL' as const,
			createdAtMs: 1_700_000_000_000,
			updatedAtMs: 1_700_000_000_000
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return {
					data: { ...sampleDetail, user: { ...sampleDetail.user, accountId: 'acc-1' } },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				if (failStats) {
					return {
						error: { status: 500, title: 'Error', detail: 'Stats timeout' },
						response: new Response(null, { status: 500 })
					};
				}
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/wrapped/{year}') {
				if (failWrapped) {
					return {
						error: { status: 500, title: 'Error', detail: 'Wrapped unavailable' },
						response: new Response(null, { status: 500 })
					};
				}
				return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [linkedAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);

		// Profile header, Manage button, and Recent Plays remain usable even when statsQuery fails!
		await screen.findByRole('heading', { name: 'Vehkiya' });
		await waitFor(() => expect(screen.getByRole('button', { name: 'Manage' })).toBeTruthy());
		expect(screen.getByRole('heading', { name: 'Recent Plays' })).toBeTruthy();

		const alerts = await screen.findAllByRole('alert');
		const statsAlert = alerts.find((a) => a.textContent?.includes('Stats timeout'))!;
		const wrappedAlert = alerts.find((a) => a.textContent?.includes('Wrapped unavailable'))!;
		expect(statsAlert).toBeTruthy();
		expect(wrappedAlert).toBeTruthy();

		// Retry buttons recover both stats and wrapped independently
		failStats = false;
		await fireEvent.click(within(statsAlert).getByRole('button', { name: 'Retry' }));
		await screen.findByRole('heading', { name: 'Most Rewatched (30d)' });

		failWrapped = false;
		await fireEvent.click(within(wrappedAlert).getByRole('button', { name: 'Retry' }));
		await waitFor(() => expect(screen.queryByText('Wrapped unavailable')).toBeNull());
	});

	it('resets transient state (actionNotice, server filter, and open sheet) when navigating between two /users/[id] routes (F23)', async () => {
		serversStore.servers = [
			{
				id: 'srv-1',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-2',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { path?: { id?: string } } }) => {
			if (url === '/api/v1/users/{id}') {
				const id = opts?.params?.path?.id ?? 'u-1';
				return {
					data: {
						...sampleDetail,
						user: {
							...sampleDetail.user,
							id,
							username: id === 'u-2' ? 'second_user' : 'vehkiya',
							displayName: id === 'u-2' ? 'Second User' : 'Vehkiya'
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		const originalId = page.params.id;
		try {
			render(UserProfilePage);
			await screen.findByRole('heading', { name: 'Vehkiya' });

			// Select a server filter and open Connect Account sheet
			await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/, pressed: false }));
			expect(
				screen.getByRole('button', { name: /Studio Jellyfin/, pressed: true })
			).toBeTruthy();

			await fireEvent.click(await screen.findByRole('button', { name: 'Connect Account' }));
			await screen.findByRole('dialog', { name: /Connect Account · Vehkiya/ });

			// Navigate to another /users/[id] route -> server filter resets to All and sheet closes
			page.params.id = 'u-2';
			await tick();
			await screen.findByRole('heading', { name: 'Second User' });
			expect(screen.queryByRole('dialog')).toBeNull();
			expect(
				screen.getByRole('button', { name: /All servers/i, pressed: true })
			).toBeTruthy();
		} finally {
			page.params.id = originalId;
		}
	});

	it('excludes non-user-identity Live TV servers (Dispatcharr) from ServerFilterBar on /users/[id]', async () => {
		const userCapable = {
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
			supportedMediaTypes: ['movie' as const, 'episode' as const],
			historyExportMode: 'PER_PLAY_LOG' as const
		};
		serversStore.applyServers([
			{
				id: 'srv-1',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: userCapable
			},
			{
				id: 'srv-2',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: userCapable
			},
			{
				id: 'srv-disp',
				name: 'Dispatcharr',
				serverType: 'dispatcharr',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: {
					...userCapable,
					supportsLibraries: false,
					supportsLibraryAccess: false,
					supportsUserRoster: false,
					supportsTermination: false,
					supportsRealtime: false,
					supportsDeepLinks: false,
					supportsMediaChildren: false,
					supportsMediaDetails: false,
					supportsPlaybackProgress: false,
					supportsUserIdentity: false,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['live_tv' as const],
					historyExportMode: 'NONE' as const
				}
			}
		]);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya' });

		const filterGroup = screen.getByRole('group', { name: 'Filter by media server' });
		expect(within(filterGroup).getByRole('button', { name: /Home Plex/ })).toBeTruthy();
		expect(within(filterGroup).getByRole('button', { name: /Studio Jellyfin/ })).toBeTruthy();
		expect(within(filterGroup).queryByRole('button', { name: /Dispatcharr/ })).toBeNull();
	});

	it('preserves an early range tab selection when async preferences finish loading', async () => {
		preferencesStore.clearLoadedAccount();
		expect(preferencesStore.loaded).toBe(false);

		vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			opts?: { params?: { query?: { range?: string } } }
		) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				const requestedRange = opts?.params?.query?.range ?? '30d';
				return {
					data: { ...sampleStats, range: requestedRange },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Most Rewatched (30d)' });

		// User clicks 90d before preferences finish loading
		await fireEvent.click(screen.getByRole('radio', { name: '90d' }));
		await screen.findByRole('heading', { name: 'Most Rewatched (90d)' });

		// Async preferences finish loading with saved defaultStatsRange = '7d'
		preferencesStore.prefs = { ...preferencesStore.prefs, defaultStatsRange: '7d' };
		preferencesStore.loadedAccountId = 'acc-1';

		// The user's explicit 90d selection must NOT be clobbered by cold preference hydration
		await waitFor(() => {
			expect(screen.getByRole('radio', { name: '90d' }).getAttribute('aria-checked')).toBe('true');
			expect(screen.getByRole('heading', { name: 'Most Rewatched (90d)' })).toBeTruthy();
		});
	});

	it('supports turning off tracking with confirmation and resuming tracking on single-profile and multi-server detail pages', async () => {
		let ignored = false;
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (url: string, opts?: { body?: { trackingIgnored?: boolean } }) => {
			if (url === '/api/v1/users/{id}/tracking') {
				ignored = Boolean(opts?.body?.trackingIgnored);
				return {
					data: {
						userId: 'u-1',
						serverId: 'srv-1',
						trackingIgnored: ignored,
						discardedStreamCount: ignored ? 1 : 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return {
					data: {
						...sampleDetail,
						user: {
							...sampleDetail.user,
							trackingIgnored: ignored
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') {
				return {
					data: {
						rules: [
							{
								ruleType: 'CONCURRENT_STREAMS',
								mode: 'ENFORCE',
								threshold: 2,
								thresholdUnit: 'streams',
								message: 'Cap',
								defaultMessage: 'Cap',
								isOverridden: true
							}
						],
						trackingIgnoredUserCount: ignored ? 1 : 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [{ ...sampleDetail.user, trackingIgnored: ignored }] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/streams') {
				return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		const turnOffBtn = await screen.findByRole('button', { name: 'Turn off tracking' });
		// Activity heading uses h2 under page h1 (no skipped heading level)
		expect(screen.getByRole('heading', { level: 2, name: /Plays Per Day/i })).toBeTruthy();
		await fireEvent.click(turnOffBtn);

		// Confirmation dialog warns about guardrails bypass (including active rule)
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Turn off tracking for Vehkiya?' })).toBeTruthy();
			expect(screen.getByText(/Per-User Concurrent Stream Cap \(Enforce\)/)).toBeTruthy();
		});

		await fireEvent.click(
			within(screen.getByRole('dialog')).getByRole('button', { name: 'Turn off tracking' })
		);

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-1' } },
				body: { trackingIgnored: true }
			});
			expect(screen.getByTestId('user-detail-tracking-ignored-banner')).toBeTruthy();
		});

		// Resume applies immediately without a confirmation dialog and offers Undo
		const banner = screen.getByTestId('user-detail-tracking-ignored-banner');
		const resumeBtn = await within(banner).findByRole('button', { name: 'Resume tracking' });
		// Only the warning banner renders Resume tracking (no duplicate header button)
		expect(screen.getAllByRole('button', { name: 'Resume tracking' })).toHaveLength(1);
		expect(screen.queryByRole('button', { name: 'Turn off tracking' })).toBeNull();
		await fireEvent.click(resumeBtn);
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-1' } },
				body: { trackingIgnored: false }
			});
			expect(screen.queryByTestId('user-detail-tracking-ignored-banner')).toBeNull();
			expect(screen.getByRole('button', { name: 'Turn off again' })).toBeTruthy();
		});
	});

	it('renders multi-server Live Tracking by Server rows, partial badges, and surfaces 503 API errors in confirmation dialog without closing', async () => {
		let plexIgnored = true;
		let jfIgnored = false;
		let failNextPut = true;

		const multiDetail: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'acc-multi',
				accountId: 'acc-multi',
				trackingIgnored: false,
				linkedProfiles: [
					{
						userId: 'u-plex-1',
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						externalUserId: '10',
						username: 'vehkiya',
						displayName: 'Vehkiya',
						isAdmin: true,
						trackingIgnored: true
					},
					{
						userId: 'u-jf-1',
						serverId: 'srv-jf',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						externalUserId: '20',
						username: 'vehkiya_jf',
						displayName: 'Vehkiya',
						isAdmin: false,
						trackingIgnored: false
					}
				]
			}
		};

		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (
			url: string,
			opts?: { params?: { path?: { id?: string } }; body?: { trackingIgnored?: boolean } }
		) => {
			if (url === '/api/v1/users/{id}/tracking') {
				if (failNextPut) {
					failNextPut = false;
					return {
						error: {
							status: 503,
							title: 'Service Unavailable',
							detail: 'This instance is a standby replica; retry against the leader.'
						},
						response: new Response(null, { status: 503 })
					};
				}
				const targetId = opts?.params?.path?.id;
				if (targetId === 'u-jf-1') jfIgnored = Boolean(opts?.body?.trackingIgnored);
				if (targetId === 'u-plex-1') plexIgnored = Boolean(opts?.body?.trackingIgnored);
				return {
					data: {
						userId: targetId ?? 'u-jf-1',
						serverId: targetId === 'u-jf-1' ? 'srv-jf' : 'srv-plex',
						trackingIgnored: Boolean(opts?.body?.trackingIgnored),
						discardedStreamCount: 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return {
					data: {
						...multiDetail,
						user: {
							...multiDetail.user,
							trackingIgnored: plexIgnored && jfIgnored,
							linkedProfiles: (multiDetail.user.linkedProfiles ?? []).map((p) =>
								p.userId === 'u-plex-1'
									? { ...p, trackingIgnored: plexIgnored }
									: { ...p, trackingIgnored: jfIgnored }
							)
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') {
				return { data: { rules: [], trackingIgnoredUserCount: 1 }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') return { data: sampleStats, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/streams') return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		const trackingCard = await screen.findByTestId('user-detail-tracking-section');
		const partialBadge = screen.getByText('1/2 Tracking off');
		expect(partialBadge.closest('[data-badge="status"]')).toBeTruthy();

		// Section stays fixed below Recent Plays while a mild top warning banner smoothly scrolls to it
		const recentPlaysHeading = screen.getByRole('heading', { name: 'Recent Plays' });
		expect(
			recentPlaysHeading.compareDocumentPosition(trackingCard) & Node.DOCUMENT_POSITION_FOLLOWING
		).toBeTruthy();
		const multiBanner = screen.getByTestId('user-detail-tracking-ignored-banner');
		expect(multiBanner.textContent).toContain('Live tracking is off on Home Plex (1 of 2 servers)');
		const scrollSpy = vi.fn();
		trackingCard.scrollIntoView = scrollSpy;
		await fireEvent.click(within(multiBanner).getByRole('button', { name: 'Manage tracking' }));
		expect(scrollSpy).toHaveBeenCalledWith({ behavior: 'smooth', block: 'center' });
		expect(document.activeElement).toBe(trackingCard);
		expect(trackingCard.getAttribute('data-highlighted')).toBe('true');

		// Clicking Turn off for Studio Jellyfin opens confirmation dialog with non-mono ServerBadge target
		await fireEvent.click(
			within(trackingCard).getByRole('button', { name: 'Turn off tracking for Vehkiya on Studio Jellyfin' })
		);
		await waitFor(() => {
			const dialog = screen.getByRole('dialog');
			expect(dialog.textContent).toContain('Vehkiya');
			expect(dialog.textContent).toContain('Studio Jellyfin');
		});

		// First attempt returns 503 -> dialog stays open and displays standby replica detail
		await fireEvent.click(
			within(screen.getByRole('dialog')).getByRole('button', { name: 'Turn off tracking' })
		);
		await waitFor(() => {
			expect(screen.getByText(/standby replica/)).toBeTruthy();
		});

		// Retry succeeds -> updates only Studio Jellyfin, now 2/2 are ignored ('Tracking off')
		await fireEvent.click(
			within(screen.getByRole('dialog')).getByRole('button', { name: 'Turn off tracking' })
		);
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-jf-1' } },
				body: { trackingIgnored: true }
			});
			expect(screen.queryByText('1/2 Tracking off')).toBeNull();
		});
	});

	it('hides tracking controls when a linked account has no profile on the selected server or for anonymous client profiles', async () => {
		const scopedEmptyDetail: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'acc-plex-only',
				accountId: 'acc-plex-only',
				trackingIgnored: false,
				linkedProfiles: []
			}
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') return { data: scopedEmptyDetail, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users/{id}/stats') return { data: sampleStats, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/streams') return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya' });
		expect(screen.queryByRole('button', { name: 'Turn off tracking' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Resume tracking' })).toBeNull();
		expect(screen.queryByTestId('user-detail-tracking-section')).toBeNull();
		expect(screen.queryByTestId('user-detail-tracking-ignored-banner')).toBeNull();

		cleanup();

		// Anonymous client profile (`client:*`) also hides tracking controls
		const anonDetail: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'u-anon-1',
				accountId: null,
				externalUserId: 'client:vlc',
				trackingIgnored: false,
				linkedProfiles: []
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') return { data: anonDetail, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users/{id}/stats') return { data: sampleStats, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/streams') return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya' });
		expect(screen.queryByRole('button', { name: 'Turn off tracking' })).toBeNull();
		expect(screen.queryByTestId('user-detail-tracking-section')).toBeNull();
	});

	it('keeps account sheets mounted across close for focus restoration and wires accounts/mediaUsers into CreateAccountSheet', async () => {
		authStore.localEnabled = true;
		const existingAccount = {
			id: 'acc-existing',
			username: 'existing',
			displayName: 'Existing Viewer',
			email: 'existing@miru.local',
			role: 'USER' as const,
			authProvider: 'LOCAL' as const,
			disabled: false,
			createdAtMs: 1_700_000_000_000,
			linkedMediaUserIds: ['u-other']
		};
		const otherMediaUser = {
			...sampleDetail.user,
			id: 'u-other',
			username: 'other_user',
			displayName: 'Other User'
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [existingAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return {
					data: { users: [sampleDetail.user, otherMediaUser] },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya' });

		// 1. Open LinkMediaUserSheet from Connect Account, close it, and verify focus returns to trigger
		const connectBtn = await screen.findByRole('button', { name: 'Connect Account' });
		connectBtn.focus();
		await fireEvent.click(connectBtn);
		const linkDialog = await screen.findByRole('dialog', { name: /Connect Account · Vehkiya/ });
		await fireEvent.keyDown(linkDialog, { key: 'Escape' });
		await waitFor(() => {
			expect(screen.queryByRole('dialog', { name: /Connect Account · Vehkiya/ })).toBeNull();
			expect(document.activeElement).toBe(connectBtn);
		});

		// 2. Reopen LinkMediaUserSheet and transition into CreateAccountSheet (lazy-loaded), close & reopen cleanly
		await fireEvent.click(connectBtn);
		const linkDialog2 = await screen.findByRole('dialog', { name: /Connect Account · Vehkiya/ });
		const createAccountBtn = within(linkDialog2).getByRole('button', { name: /Create Local Account/i });
		await fireEvent.click(createAccountBtn);
		const createDialog = await screen.findByRole('dialog', { name: 'Create Local Account' });
		expect(createDialog.textContent).toContain('Vehkiya');
		await fireEvent.click(within(createDialog).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => {
			expect(screen.queryByRole('dialog', { name: 'Create Local Account' })).toBeNull();
		});

		// 3. Open CreateUnclaimedProfileSheet via LinkMediaUserSheet, verify mediaUsers/accounts awareness, close cleanly
		await fireEvent.click(connectBtn);
		const linkDialog3 = await screen.findByRole('dialog', { name: /Connect Account · Vehkiya/ });
		const createUnclaimedBtn = within(linkDialog3).getByRole('button', {
			name: /Create Viewer Profile/i
		});
		await fireEvent.click(createUnclaimedBtn);
		const unclaimedDialog = await screen.findByRole('dialog', { name: /Create Viewer Profile/i });
		await fireEvent.click(within(unclaimedDialog).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => {
			expect(screen.queryByRole('dialog', { name: /Create Viewer Profile/i })).toBeNull();
		});
	});

	it('resets coldRangeOverride and wrappedYearOverride when navigating between /users/[id] routes', async () => {
		preferencesStore.clearLoadedAccount();
		expect(preferencesStore.loaded).toBe(false);

		const defaultYear = getDefaultWrappedYear();
		const priorYear = defaultYear - 1;
		const statsCalls: Array<{ id: string; range: string }> = [];
		const wrappedCalls: Array<{ id: string; year: number }> = [];

		const detailU1: UserDetailResponse = {
			...sampleDetail,
			recentPlays: [
				{
					id: 'play-1',
					serverId: 'srv-1',
					ratingKey: 'rk-old',
					mediaType: 'movie',
					title: 'Old Classic',
					durationMs: 7_200_000,
					viewOffsetMs: 7_200_000,
					watchedDurationSec: 7_200,
					pausedDurationSec: 0,
					completionPercent: 100,
					isWatched: true,
					streamDecision: 'direct_play',
					hwTranscode: false,
					startedAtMs: Date.UTC(priorYear, 5, 1),
					stoppedAtMs: Date.UTC(priorYear, 5, 1, 2)
				}
			]
		};
		const detailU2: UserDetailResponse = {
			...sampleDetail,
			user: {
				...sampleDetail.user,
				id: 'u-2',
				username: 'second_user',
				displayName: 'Second User'
			}
		};

		vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			opts?: { params?: { path?: { id?: string; year?: number }; query?: { range?: string; userId?: string } } }
		) => {
			if (url === '/api/v1/users/{id}') {
				const id = opts?.params?.path?.id;
				return {
					data: id === 'u-2' ? detailU2 : detailU1,
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				const id = opts?.params?.path?.id ?? 'u-1';
				const range = opts?.params?.query?.range ?? '30d';
				statsCalls.push({ id, range });
				return {
					data: { ...sampleStats, userId: id, range },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/wrapped/{year}') {
				const year = opts?.params?.path?.year ?? defaultYear;
				const id = opts?.params?.query?.userId ?? 'u-1';
				wrappedCalls.push({ id, year });
				return {
					data: { ...sampleWrapped, userId: id, year },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [detailU1.user, detailU2.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		const originalId = page.params.id;
		try {
			render(UserProfilePage);
			await screen.findByRole('heading', { name: 'Vehkiya' });

			// Select 90d while preferences are cold (sets coldRangeOverride = '90d')
			await fireEvent.click(screen.getByRole('radio', { name: '90d' }));
			await screen.findByRole('heading', { name: 'Most Rewatched (90d)' });

			// Select prior wrapped year via SegmentedControl (sets wrappedYearOverride = priorYear)
			const priorYearRadio = screen.getByRole('radio', { name: String(priorYear) });
			await fireEvent.click(priorYearRadio);
			await waitFor(() => {
				expect(wrappedCalls.some((c) => c.id === 'u-1' && c.year === priorYear)).toBe(true);
			});

			// Navigate to /users/u-2 -> both coldRangeOverride and wrappedYearOverride must reset
			page.params.id = 'u-2';
			await tick();
			await screen.findByRole('heading', { name: 'Second User' });

			await waitFor(() => {
				expect(statsCalls.some((c) => c.id === 'u-2' && c.range === '30d')).toBe(true);
				expect(wrappedCalls.some((c) => c.id === 'u-2' && c.year === defaultYear)).toBe(true);
			});
			expect(statsCalls.some((c) => c.id === 'u-2' && c.range === '90d')).toBe(false);
			expect(wrappedCalls.some((c) => c.id === 'u-2' && c.year === priorYear)).toBe(false);

			// Confirm coldRangeOverride is truly null by hydrating preferences -> u-2 adopts 7d default
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, defaultStatsRange: '7d' };
			preferencesStore.loadedAccountId = 'acc-1';
			await waitFor(() => {
				expect(screen.getByRole('radio', { name: '7d' }).getAttribute('aria-checked')).toBe('true');
			});
		} finally {
			page.params.id = originalId;
		}
	});

	it('passes selectedServerId (null when unfiltered) to DailyActivityPanel so daily-media matches statsQuery', async () => {
		const statsWithDay: UserStatsResponse = {
			...sampleStats,
			playsPerDay: [
				{
					date: '2026-12-20',
					playCount: 3,
					watchDurationSec: 5_400,
					media: [],
					users: []
				}
			]
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: statsWithDay, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/users/{userId}/daily-media') {
				return {
					data: { date: '2026-12-20', metric: 'plays', media: [] },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		const dayBar = await screen.findByRole('button', { name: /2026-12-20: 3 plays/ });
		await fireEvent.click(dayBar);

		await waitFor(() => {
			const dailyMediaCalls = (getSpy.mock.calls as unknown as Array<[string, { params: { path: Record<string, string>; query: Record<string, unknown> } }]>).filter(
				([url]) => url === '/api/v1/stats/users/{userId}/daily-media'
			);
			expect(dailyMediaCalls.length).toBeGreaterThanOrEqual(1);
			expect(dailyMediaCalls[0][1].params.path).toEqual({ userId: 'u-1' });
			expect(dailyMediaCalls[0][1].params.query).not.toHaveProperty('serverId');
		});
	});

	it('invalidates user:daily-media: cache when retrying from detailError', async () => {
		const dailyMediaKey = queryKeys.userDailyMedia('u-1', '2026-12-20', 'plays', null, 'UTC');
		writeRouteCache(dailyMediaKey, { date: '2026-12-20', metric: 'plays', media: [] });

		let failDetail = true;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users/{id}') {
				if (failDetail) {
					return {
						data: undefined,
						error: { title: 'Unavailable', status: 503, detail: 'Backend busy' },
						response: new Response(null, { status: 503 })
					};
				}
				return { data: sampleDetail, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [sampleDetail.user] }, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UserProfilePage);
		await screen.findByText('Backend busy');
		const statsCallsBefore = (getSpy.mock.calls as unknown as Array<[string]>).filter(
			([url]) => url === '/api/v1/users/{id}/stats'
		).length;

		failDetail = false;
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));

		await screen.findByRole('heading', { name: 'Vehkiya' });
		expect(readRouteCache(dailyMediaKey)).toBeNull();
		const statsCallsAfter = (getSpy.mock.calls as unknown as Array<[string]>).filter(
			([url]) => url === '/api/v1/users/{id}/stats'
		).length;
		expect(statsCallsAfter).toBeGreaterThan(statsCallsBefore);
	});
});

describe('User profile View requests link', () => {
	let requestsSummaryHasSources = true;

	beforeEach(() => {
		requestsSummaryHasSources = true;
		capabilitiesStore.reset();
		serversStore.reset();
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/requests/summary') {
				return {
					data: {
						needsApprovalCount: 0,
						failedCount: 0,
						activeCount: 0,
						totalCount: 0,
						hasSources: requestsSummaryHasSources
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}') {
				return {
					data: {
						...sampleDetail,
						user: {
							...sampleDetail.user,
							accountId: 'acc-vehkiya',
							displayName: 'Vehkiya K'
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users/{id}/stats') {
				return { data: sampleStats, response: new Response(null, { status: 200 }) };
			}
			return { data: sampleWrapped, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		capabilitiesStore.reset();
		serversStore.reset();
		authStore.principal = null;
	});

	it('hides View requests when no request sources are enabled', async () => {
		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya K' });
		expect(screen.queryByRole('link', { name: 'View requests' })).toBeNull();
	});

	it('hides View requests when env flag is enabled but all integration sources are paused', async () => {
		requestsSummaryHasSources = false;
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true
		};
		render(UserProfilePage);
		await screen.findByRole('heading', { name: 'Vehkiya K' });
		await waitFor(() => {
			expect(screen.queryByRole('link', { name: 'View requests' })).toBeNull();
		});
	});

	it('shows View requests link for admins when Seerr integration is enabled and prefers accountId', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true
		};
		render(UserProfilePage);
		const link = await screen.findByRole('link', { name: 'View requests' });
		expect(link.getAttribute('href')).toBe(
			'/requests?view=all&requesterId=acc-vehkiya&requesterName=Vehkiya%20K'
		);
	});

	it('shows View requests link for admins when a media request server is configured', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: true
		};
		serversStore.servers = [
			{
				id: 'srv-silo',
				name: 'Home Silo',
				serverType: 'silo',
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
					supportsPlaybackProgress: true,
					supportsUserIdentity: true,
					historyExportMode: 'NONE',
					supportsMediaRequests: true,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'show']
				}
			}
		];
		serversStore.loaded = true;
		render(UserProfilePage);
		const link = await screen.findByRole('link', { name: 'View requests' });
		expect(link.getAttribute('href')).toBe(
			'/requests?view=all&requesterId=acc-vehkiya&requesterName=Vehkiya%20K'
		);
	});

	it('hides View requests link for non-admin users even when request sources are enabled', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true
		};
		render(UserProfilePage);
		await screen.findByText('Administrator role is required to view user profiles.');
		expect(screen.queryByRole('link', { name: 'View requests' })).toBeNull();
	});
});
