import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { replaceState } from '$app/navigation';
import { api } from '$api/client';
import type { WrappedStatsResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { resolveBrowserTimeZone } from '$lib/wrappedHighlights';
import { getDefaultWrappedYear } from '$lib/wrappedSeason';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import WrappedPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/wrapped'), state: {} }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	replaceState: vi.fn()
}));

const IN_SEASON_DATE = new Date(2026, 11, 15, 12, 0, 0);
const currentYear = getDefaultWrappedYear(IN_SEASON_DATE);

function makeWrapped(
	year: number,
	totalPlays = 18,
	overrides: Partial<WrappedStatsResponse> = {}
): WrappedStatsResponse {
	return {
		year,
		timeZone: 'UTC',
		totalPlays,
		totalWatchDurationSec: totalPlays * 3_600,
		completedPlays: Math.max(0, totalPlays - 2),
		averageCompletionPercent: totalPlays > 0 ? 92.5 : 0,
		longestBingeStreakDays: totalPlays > 0 ? 5 : 0,
		activeDaysCount: totalPlays > 0 ? 12 : 0,
		uniqueMoviesCount: totalPlays > 0 ? 6 : 0,
		uniqueShowsCount: totalPlays > 0 ? 4 : 0,
		uniqueTracksCount: 0,
		totalMusicPlays: 0,
		totalListenDurationSec: 0,
		peakMonth: totalPlays > 0 ? 'Nov' : null,
		peakDayOfWeek: totalPlays > 0 ? 'Saturday' : null,
		topMovies:
			totalPlays > 0
				? [{ ratingKey: 'm-1', title: 'Spirited Away', playCount: 4, watchDurationSec: 28_800 }]
				: [],
		topShows:
			totalPlays > 0
				? [{ ratingKey: 's-1', title: 'Severance', playCount: 9, watchDurationSec: 32_400 }]
				: [],
		mostRewatched:
			totalPlays > 0
				? [{ ratingKey: 'm-1', title: 'Spirited Away', mediaType: 'movie', playCount: 4, watchDurationSec: 28_800 }]
				: [],
		topPlatforms:
			totalPlays > 0 ? [{ platform: 'Apple TV', playCount: totalPlays, watchDurationSec: totalPlays * 3_600, percent: 100 }] : [],
		topClients: [],
		decisionBreakdown: {
			directPlay: totalPlays,
			directStream: 0,
			transcode: 0,
			hwTranscode: 0,
			total: totalPlays,
			directPlayPercent: totalPlays > 0 ? 100 : 0,
			directStreamPercent: 0,
			transcodePercent: 0,
			hwTranscodePercent: 0
		},
		playsByMonth: [
			{ month: 11, monthName: 'Nov', playCount: totalPlays, watchDurationSec: totalPlays * 3_600 }
		],
		...overrides
	};
}

describe('Year in Review (/wrapped)', () => {
	beforeEach(() => {
		vi.useFakeTimers({ toFake: ['Date'] });
		vi.setSystemTime(IN_SEASON_DATE);
		clearRouteCache();
		pageState.url = new URL('http://localhost/wrapped');
		vi.mocked(replaceState).mockClear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-alice',
			username: 'alice',
			displayName: 'Alice',
			email: 'alice@example.com',
			role: 'USER',
			linkedMediaUserIds: ['mu-alice'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		preferencesStore.prefs = { ...preferencesStore.prefs, analyticsMetric: 'plays' };
		capabilitiesStore.reset();
		serversStore.reset();
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		pageState.url = new URL('http://localhost/wrapped');
		authStore.principal = null;
		serversStore.reset();
	});

	it('loads a linked viewer’s own current year without passing userId, renders inline highlights, opens MediaDetailsModal, and switches years', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
			const year = opts?.params?.path?.year ?? currentYear;
			return {
				data: makeWrapped(year, year === currentYear ? 18 : 7),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		const expectedTz = resolveBrowserTimeZone();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});
		expect(screen.queryByRole('radiogroup', { name: 'Year in Review scope' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Monthly Plays' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: /Top Platforms/ })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Top Movies' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Top Shows' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Most Rewatched' })).toBeTruthy();

		// Clicking an inline show opens MediaDetailsModal with preferSeries
		await fireEvent.click(screen.getByRole('button', { name: /Severance/ }));
		expect(openSpy).toHaveBeenCalledWith(
			's-1',
			expect.objectContaining({ preferSeries: true })
		);

		await fireEvent.click(screen.getByRole('radio', { name: String(currentYear - 1) }));
		await waitFor(() =>
			expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
				params: {
					path: { year: currentYear - 1 },
					query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
				},
				signal: expect.any(AbortSignal)
			})
		);
	});

	it('lets a linked admin toggle between My Review and Server-wide with separate cache keys', async () => {
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'sergiu',
			displayName: 'Sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number }; query?: { userId?: string } } }) => {
			const year = opts?.params?.path?.year ?? currentYear;
			const isPersonal = Boolean(opts?.params?.query?.userId);
			return {
				data: makeWrapped(year, isPersonal ? 12 : 95, {
					topMovies: [
						{
							ratingKey: isPersonal ? 'm-personal' : 'm-server',
							title: isPersonal ? 'Personal Favorite' : 'Server Blockbuster',
							playCount: isPersonal ? 3 : 20,
							watchDurationSec: 18_000
						}
					]
				}),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(WrappedPage);

		const scopeGroup = screen.getByRole('radiogroup', { name: 'Year in Review scope' });
		expect(within(scopeGroup).getByRole('radio', { name: 'My Review' }).getAttribute('aria-checked')).toBe('true');
		expect(within(scopeGroup).getByRole('radio', { name: 'Server-wide' }).getAttribute('aria-checked')).toBe('false');

		await waitFor(() => expect(screen.getAllByText('Personal Favorite').length).toBeGreaterThanOrEqual(1));
		const expectedTz = resolveBrowserTimeZone();
		expect(screen.getByText(`Your ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', userId: 'acc-admin', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});

		// Switch to Server-wide: omits userId while keeping tz for the year boundary, and updates subtitle + movie list
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'Server-wide' }));
		await waitFor(() => expect(screen.getAllByText('Server Blockbuster').length).toBeGreaterThanOrEqual(1));
		expect(screen.getByText(`Server-wide ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});

		// Switching back to My Review immediately restores cached personal payload without mixing scopes
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'My Review' }));
		await waitFor(() => expect(screen.getAllByText('Personal Favorite').length).toBeGreaterThanOrEqual(1));
	});

	it('uses server-wide subtitle without a redundant toggle when an unlinked admin views Wrapped', async () => {
		authStore.principal = {
			...authStore.principal!,
			role: 'ADMIN',
			linkedMediaUserIds: []
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 10),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		expect(screen.queryByRole('radiogroup', { name: 'Year in Review scope' })).toBeNull();
		await waitFor(() =>
			expect(screen.getByText(`Server-wide ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy()
		);
		const expectedTz = resolveBrowserTimeZone();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});
	});

	it('supports admin ?userId= and ?year= deep-links with subtitle, single Back control, and My Review action without redundant name tag (F22)', async () => {
		const targetYear = currentYear - 1;
		pageState.url = new URL(`http://localhost/wrapped?userId=u-bob&year=${targetYear}`);
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(targetYear, 14, {
				userId: 'u-bob',
				username: 'bob',
				displayName: 'Bob Viewer',
				topMovies: [{ ratingKey: 'm-bob', title: 'Akira', playCount: 5, watchDurationSec: 25_000 }]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Akira').length).toBeGreaterThanOrEqual(1));
		const expectedTz = resolveBrowserTimeZone();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: targetYear },
				query: { metric: 'plays', userId: 'u-bob', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});
		expect(screen.queryByRole('radiogroup', { name: 'Year in Review scope' })).toBeNull();
		// Subtitle names the viewer; no redundant standalone viewer-name Tag badge
		expect(screen.queryByText('Bob Viewer')).toBeNull();
		expect(screen.getByText(`Bob Viewer’s ${targetYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(screen.getByRole('link', { name: /User profile/ }).getAttribute('href')).toBe('/users/u-bob');
		expect(screen.getByRole('link', { name: 'My Review' }).getAttribute('href')).toBe('/wrapped');
		expect(screen.queryByRole('link', { name: 'Back to My Review' })).toBeNull();
		expect(screen.getByRole('radio', { name: String(targetYear) }).getAttribute('aria-checked')).toBe('true');
	});

	it('ignores ?userId= query parameter for non-admin viewers', async () => {
		pageState.url = new URL('http://localhost/wrapped?userId=u-bob');
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 8),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		const expectedTz = resolveBrowserTimeZone();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});
		expect(screen.queryByRole('link', { name: /User profile/ })).toBeNull();
	});

	it('shows the unlinked empty state without calling stats APIs for an unlinked viewer', async () => {
		authStore.principal = {
			...authStore.principal!,
			linkedMediaUserIds: []
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { selfLinkLocked: false, servers: [] },
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText(/No media user linked to your account/i)).toBeTruthy());
		expect(await screen.findByText(/so your Year in Review can appear here/i)).toBeTruthy();
		expect((getSpy.mock.calls as unknown[][]).map((call) => call[0])).toEqual([
			'/api/v1/auth/me/media-links/options'
		]);
	});

	it('shows an empty state when the selected year has no plays', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 0),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText(`No plays recorded in ${currentYear}`)).toBeTruthy());
		expect(screen.queryByRole('heading', { name: 'Monthly Plays' })).toBeNull();
	});

	it('shows "By watches" on Top Movies, deduplicates Most Rewatched count against Nx badge, and uses "By runtime" with 01–05 ranks on Longest Films (F16, F25)', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 12, {
				topMoviesRankingMode: 'watches',
				topMovies: [{ ratingKey: 'm-1', title: 'Spirited Away', playCount: 5, completedPlayCount: 3, watchDurationSec: 21_600 }],
				topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 9, completedPlayCount: 8, watchDurationSec: 32_400 }],
				mostRewatched: [
					{
						ratingKey: 'm-1',
						mediaType: 'movie',
						title: 'Spirited Away',
						playCount: 5,
						completedPlayCount: 3,
						rewatchCount: 2,
						uniqueRewatchers: null,
						watchDurationSec: 21_600
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByText('By watches')).toBeTruthy());
		expect(screen.getByRole('heading', { name: 'Top Movies' })).toBeTruthy();
		expect(screen.queryByText(/Top movie:/)).toBeNull();
		// Top Movies row shows watches + duration, while Most Rewatched omits duplicated count next to 3x badge
		expect(screen.getAllByText('3 watches · 6h 0m').length).toBe(1);
		expect(screen.getByText('6h 0m')).toBeTruthy();
		expect(screen.getByText('3x')).toBeTruthy();
		expect(screen.queryByText('5x')).toBeNull();

		cleanup();
		clearRouteCache();

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 12, {
				topMoviesRankingMode: 'longest',
				uniqueMoviesCount: 4,
				topMovies: [
					{ ratingKey: 'm-epic', title: 'Three Hour Epic', playCount: 1, completedPlayCount: 1, watchDurationSec: 10_800 },
					{ ratingKey: 'm-indie', title: 'Indie Film', playCount: 1, completedPlayCount: 1, watchDurationSec: 5_400 }
				],
				topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 8, completedPlayCount: 8, watchDurationSec: 28_800 }],
				mostRewatched: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Longest Films' })).toBeTruthy()
		);
		expect(screen.getByText('By runtime')).toBeTruthy();
		expect(screen.queryByText('No movies rewatched this year')).toBeNull();
		const epicBtn = screen.getByRole('button', { name: /Three Hour Epic/ });
		expect(within(epicBtn).getByText('01')).toBeTruthy();
		expect(within(epicBtn).getByText('3h 0m · 1 watch')).toBeTruthy();
		const indieBtn = screen.getByRole('button', { name: /Indie Film/ });
		expect(within(indieBtn).getByText('02')).toBeTruthy();
	});

	it('renders canonical viewers, duplicate-title years, simplified Server-wide Top Shows caption, and true rewatch counts on Server-wide Wrapped (F25)', async () => {
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: []
		};
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 95, {
				topMoviesRankingMode: 'viewers',
				topMovies: [
					{
						ratingKey: 'm-dune-2021',
						title: 'Dune',
						year: 2021,
						playCount: 8,
						completedPlayCount: 6,
						uniqueViewers: 5,
						watchDurationSec: 54_000
					},
					{
						ratingKey: 'm-dune-1984',
						title: 'Dune',
						year: 1984,
						playCount: 3,
						completedPlayCount: 2,
						uniqueViewers: 2,
						watchDurationSec: 16_200
					}
				],
				topShows: [
					{
						ratingKey: 's-1',
						title: 'Severance',
						playCount: 30,
						completedPlayCount: 24,
						uniqueViewers: 6,
						watchDurationSec: 86_400
					}
				],
				mostRewatched: [
					{
						ratingKey: 'm-dune-2021',
						mediaType: 'movie',
						title: 'Dune',
						playCount: 10,
						completedPlayCount: 6,
						rewatchCount: 4,
						uniqueRewatchers: 2,
						watchDurationSec: 54_000
					},
					{
						ratingKey: 'm-akira',
						mediaType: 'movie',
						title: 'Akira',
						playCount: 5,
						completedPlayCount: 3,
						rewatchCount: 2,
						uniqueRewatchers: 1,
						watchDurationSec: 21_600
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText('By viewers')).toBeTruthy());
		expect(screen.getByText('Dune (2021)')).toBeTruthy();
		expect(screen.getByText('Dune (1984)')).toBeTruthy();
		expect(screen.getByText('5 viewers · 6 watches · 15h 0m')).toBeTruthy();
		expect(screen.getByText('2 viewers · 2 watches · 4h 30m')).toBeTruthy();

		expect(screen.getByText('By viewers & plays')).toBeTruthy();
		expect(screen.queryByText('Balanced by viewers & activity')).toBeNull();
		expect(screen.getByText('6 viewers · 24 plays · 24h 0m')).toBeTruthy();

		expect(screen.getByText('6x')).toBeTruthy();
		expect(screen.queryByText('10x')).toBeNull();
		expect(screen.getByText('2 viewers rewatched · 4 rewatches · 15h 0m')).toBeTruthy();
		expect(screen.getByText('3x')).toBeTruthy();
		expect(screen.getByText('1 viewer · 2 rewatches · 6h 0m')).toBeTruthy();
	});

	it('gracefully omits ?tz= on Personal Wrapped when Intl timezone is unavailable', async () => {
		vi.spyOn(Intl, 'DateTimeFormat').mockReturnValue({
			resolvedOptions: () => ({ timeZone: '' })
		} as unknown as Intl.DateTimeFormat);
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 8),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		const expectedTz = resolveBrowserTimeZone();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', ...(expectedTz ? { tz: expectedTz } : {}) }
			},
			signal: expect.any(AbortSignal)
		});
	});

	it('omits ServerFilterBar on /wrapped even when multiple media servers are configured', async () => {
		serversStore.servers = [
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
		];
		serversStore.loaded = true;

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 14),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('button', { name: /All Servers/ })).toBeNull();
		expect(screen.queryByRole('button', { name: /Home Plex/ })).toBeNull();
		expect(screen.queryByRole('button', { name: /Studio Jellyfin/ })).toBeNull();
		const call = (getSpy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>).find(
			([url]) => url === '/api/v1/stats/wrapped/{year}'
		);
		expect(call?.[1]?.params?.query?.serverId).toBeUndefined();
	});

	it('renders unified Highlights & Patterns deck with seasonal themes, Standout Pick, and clickable MediaDetailsModal triggers', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		serversStore.servers = [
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
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 18, {
				topMoviesRankingMode: 'longest',
				highlights: {
					standoutPick: {
						ratingKey: 'm-standout',
						title: 'Past Lives',
						year: 2023,
						thumbUrl: null,
						mediaAvailable: true,
						reasonCode: 'instant_watch',
						watchDurationSec: 6_360,
						arrivalDeltaHours: 3.0,
						pauseDurationSec: 30,
						sessionCount: 1,
						completionPercent: 98
					}
				},
				patterns: [
					{
						id: 'seasonal:holiday_cozy_week',
						kind: 'holiday_cozy_week',
						family: 'seasonal',
						theme: 'festive',
						surpriseScore: 0.94,
						headline: 'Holiday Cozy Week',
						subtitle: 'You logged 18 hours between Dec 23 and Jan 1',
						metricLabel: '18 hrs',
						mediaRef: null
					},
					{
						id: 'seasonal:halloween_binge',
						kind: 'halloween_week_binge',
						family: 'seasonal',
						theme: 'halloween',
						surpriseScore: 0.89,
						headline: 'Halloween Week Binge',
						subtitle: 'Watched 4 horror classics in late October',
						metricLabel: '4 films',
						mediaRef: {
							serverId: 'srv-plex',
							ratingKey: 'm-halloween',
							mediaType: 'movie',
							title: 'The Thing',
							year: 1982,
							mediaAvailable: true
						}
					},
					{
						id: 'multi_year:slow_burn:s-1',
						kind: 'slow_burn',
						family: 'multi_year',
						theme: null,
						surpriseScore: 0.84,
						headline: 'Slow Burn: Severance',
						subtitle: 'Progressed to S02E10 across 3 calendar years',
						metricLabel: '3 years · S02E10',
						mediaRef: {
							serverId: 'srv-jf',
							ratingKey: 's-1',
							mediaType: 'show',
							title: 'Severance',
							year: 2022,
							mediaAvailable: true
						}
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const section = await screen.findByRole('region', { name: 'Highlights & Patterns' });
		expect(within(section).getByRole('heading', { name: 'Highlights & Patterns' })).toBeTruthy();
		expect(within(section).getByText('Standout Pick')).toBeTruthy();
		expect(within(section).getByText('Watched 3h after arrival · single sitting')).toBeTruthy();
		expect(within(section).getByText('Past Lives (2023)')).toBeTruthy();

		expect(within(section).getByText('Holiday Cozy Week')).toBeTruthy();
		expect(within(section).getByText('18 hrs')).toBeTruthy();
		expect(within(section).getByText('Halloween Week Binge')).toBeTruthy();
		expect(within(section).getByText('Slow Burn: Severance')).toBeTruthy();

		// Seasonal theme attributes are applied cleanly
		expect(section.querySelector('[data-pattern-theme="festive"]')).toBeTruthy();
		expect(section.querySelector('[data-pattern-theme="halloween"]')).toBeTruthy();
		expect(section.querySelector('[data-pattern-theme="neutral"]')).toBeTruthy();

		// Clicking Standout Pick opens MediaDetailsModal
		await fireEvent.click(within(section).getByRole('button', { name: /Past Lives/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'm-standout',
			expect.objectContaining({ title: 'Past Lives', mediaAvailable: true })
		);

		// Clicking a movie pattern card forwards serverId & serverName to MediaDetailsModal
		await fireEvent.click(within(section).getByRole('button', { name: /Halloween Week Binge/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'm-halloween',
			expect.objectContaining({
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				title: 'The Thing',
				mediaAvailable: true
			})
		);

		// Clicking a show pattern card forwards preferSeries: true and serverId
		await fireEvent.click(within(section).getByRole('button', { name: /Slow Burn: Severance/ }));
		expect(openSpy).toHaveBeenCalledWith(
			's-1',
			expect.objectContaining({
				preferSeries: true,
				serverId: 'srv-jf',
				serverName: 'Studio Jellyfin',
				title: 'Severance',
				mediaAvailable: true
			})
		);
	});

	it('falls back to legacy highlights when patterns is absent, omits deck when patterns is empty, and hides personal patterns on Server-wide Wrapped', async () => {
		preferencesStore.prefs = { ...preferencesStore.prefs, timeFormat: '12h' };
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 10, {
				topMoviesRankingMode: 'longest',
				highlights: {
					standoutPick: null,
					favoriteDecade: {
						decade: 2010,
						label: '2010s',
						movieCount: 6,
						totalDatedMovies: 10,
						oldestYear: 1999,
						newestYear: 2024
					}
				}
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const section = await screen.findByRole('region', { name: 'Highlights & Patterns' });
		expect(within(section).queryByText('Standout Pick')).toBeNull();
		expect(within(section).getByText('2010s')).toBeTruthy();
		expect(within(section).getByText('Favorite Era')).toBeTruthy();

		// Explicit empty patterns + null standoutPick omits the entire deck cleanly
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 10, {
				highlights: null,
				patterns: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('region', { name: 'Highlights & Patterns' })).toBeNull();

		// Server-wide Wrapped never renders Personal Highlights or Patterns even if present
		cleanup();
		clearRouteCache();
		authStore.principal = {
			...authStore.principal!,
			role: 'ADMIN',
			linkedMediaUserIds: []
		};
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 40, {
				highlights: {
					standoutPick: {
						ratingKey: 'm-standout',
						title: 'Past Lives',
						year: 2023,
						reasonCode: 'scene_replay',
						watchDurationSec: 6_360,
						pauseDurationSec: 0,
						sessionCount: 1,
						completionPercent: 100
					}
				},
				patterns: [
					{
						id: 'seasonal:holiday_cozy_week',
						kind: 'holiday_cozy_week',
						family: 'seasonal',
						theme: 'festive',
						surpriseScore: 0.9,
						headline: 'Holiday Cozy Week',
						subtitle: 'You logged 18 hours between Dec 23 and Jan 1',
						metricLabel: '18 hrs',
						mediaRef: null
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('region', { name: 'Highlights & Patterns' })).toBeNull();
		expect(screen.queryByText('Standout Pick')).toBeNull();
		expect(screen.queryByText('Holiday Cozy Week')).toBeNull();
	});

	it('uses explicit Profile timezone preference over browser timezone for Personal Wrapped requests', async () => {
		vi.spyOn(Intl, 'DateTimeFormat').mockReturnValue({
			resolvedOptions: () => ({ timeZone: 'Europe/London' })
		} as unknown as Intl.DateTimeFormat);

		preferencesStore.prefs = {
			...preferencesStore.prefs,
			timeZone: 'Asia/Tokyo'
		};

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 12),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
				params: {
					path: { year: currentYear },
					query: {
						metric: 'plays',
						tz: 'Asia/Tokyo'
					}
				},
				signal: expect.any(AbortSignal)
			});
		});

		// Clearing the preference falls back to browser timezone and refetches under a new cache key
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			timeZone: null
		};

		await waitFor(() => {
			expect(getSpy).toHaveBeenLastCalledWith('/api/v1/stats/wrapped/{year}', {
				params: {
					path: { year: currentYear },
					query: {
						metric: 'plays',
						tz: 'Europe/London'
					}
				},
				signal: expect.any(AbortSignal)
			});
		});
	});

	it('shows the seasonal empty state without fetching wrapped stats outside Dec 1–Jan 7', async () => {
		vi.setSystemTime(new Date(2026, 3, 15, 12, 0, 0)); // Apr 15, 2026 (off-season)
		const getSpy = vi.spyOn(api, 'GET');

		render(WrappedPage);

		expect(screen.getByText('Year in Review returns December 1')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Back to Live Activity' }).getAttribute('href')).toBe('/');
		expect(screen.queryByRole('radiogroup', { name: 'Year in Review year' })).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('unlocks Year in Review reactively when profile timezone loads across the Dec 1 season boundary', async () => {
		try {
			// 2026-11-30T23:30:00Z is Nov 30 in UTC (off-season) and Dec 1 in Asia/Tokyo (in-season 2026)
			vi.setSystemTime(new Date('2026-11-30T23:30:00.000Z'));
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };

			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
				const year = opts?.params?.path?.year ?? 2026;
				return {
					data: makeWrapped(year, 10),
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(WrappedPage);

			expect(screen.getByText('Year in Review returns December 1')).toBeTruthy();
			expect(getSpy).not.toHaveBeenCalled();

			// Async preferences load sets Asia/Tokyo: wrappedSeason flips to true and fetches 2026 automatically
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
			await waitFor(() => {
				expect(getSpy).toHaveBeenLastCalledWith('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year: 2026 },
						query: expect.objectContaining({ tz: 'Asia/Tokyo' })
					},
					signal: expect.any(AbortSignal)
				});
			});
			expect(screen.getByRole('radio', { name: '2026' }).getAttribute('aria-checked')).toBe('true');
		} finally {
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		}
	});

	it('skips redundant backend fetches on repeat visits to completed past years while revalidating the current year', async () => {
		const pastYear = currentYear - 1;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
			const year = opts?.params?.path?.year ?? currentYear;
			return {
				data: makeWrapped(year, 12),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		// Completed past year: second visit within session reuses cache without extra GET
		pageState.url = new URL(`http://localhost/wrapped?year=${pastYear}`);
		render(WrappedPage);
		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(getSpy).toHaveBeenCalledTimes(1);

		cleanup();
		render(WrappedPage);
		expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1);
		expect(getSpy).toHaveBeenCalledTimes(1);

		// Current in-progress year: second visit still revalidates in background (staleTimeMs = 0)
		cleanup();
		pageState.url = new URL(`http://localhost/wrapped?year=${currentYear}`);
		render(WrappedPage);
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(2));

		cleanup();
		render(WrappedPage);
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(3));
	});

	it('renders a separate Most Played Music card when tracks exist, hides it when empty, and adapts KPI labels for music-only years', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		// 1. Mixed year (video + music): shows both Most Rewatched and Most Played Music, uses Playback Time
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 25, {
				uniqueTracksCount: 2,
				totalMusicPlays: 7,
				totalListenDurationSec: 1_260,
				topTracks: [
					{
						serverId: 'srv-plex',
						ratingKey: 'trk-feather',
						title: 'Feather',
						album: 'Modal Soul',
						artist: 'Nujabes',
						playCount: 7,
						listenDurationSec: 1_260,
						uniqueListeners: 2,
						mediaAvailable: true
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Most Played Music' })).toBeTruthy());
		expect(screen.getByRole('heading', { name: 'Most Rewatched' })).toBeTruthy();
		expect(screen.getByText(`${currentYear} Play Time`)).toBeTruthy();
		expect(screen.getByText('2 tracks · 7 plays · 21m listening')).toBeTruthy();
		// Album renders in font-sans, numeric stats omit duplicated play count (shown in 7x badge) and stay font-mono
		const albumEl = screen.getByText('Modal Soul');
		expect(albumEl.className).toContain('font-sans');
		expect(albumEl.className).not.toContain('font-mono');
		const statsEl = screen.getByText('2 listeners · 21m');
		expect(statsEl.className).toContain('font-mono');
		expect(screen.getByText('7x')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Nujabes · Feather/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'trk-feather',
			expect.objectContaining({
				serverId: 'srv-plex',
				title: 'Nujabes · Feather',
				historyQuery: 'Feather',
				mediaAvailable: true
			})
		);

		// 2. Music-only year: uses Listening Time, Streak & Completion, and Unique Tracks, and hides Most Rewatched
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 7, {
				uniqueMoviesCount: 0,
				uniqueShowsCount: 0,
				topMovies: [],
				topShows: [],
				mostRewatched: [],
				uniqueTracksCount: 2,
				totalMusicPlays: 7,
				totalListenDurationSec: 1_260,
				topTracks: [
					{
						serverId: 'srv-plex',
						ratingKey: 'trk-feather',
						title: 'Feather',
						artist: 'Nujabes',
						playCount: 7,
						listenDurationSec: 1_260
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Most Played Music' })).toBeTruthy());
		expect(screen.getByText(`${currentYear} Listening Time`)).toBeTruthy();
		expect(screen.getByText('Streak & Completion')).toBeTruthy();
		expect(screen.getByText('Unique Tracks')).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Most Rewatched' })).toBeNull();
	});

	it('renders a structured error panel with Try again recovery on initial failure and preserves prior data when a year-switch fails (F1)', async () => {
		const getSpy = vi.spyOn(api, 'GET');
		getSpy.mockRejectedValueOnce(new Error('Upstream timeout'));

		render(WrappedPage);

		const alert = await screen.findByRole('alert');
		expect(within(alert).getByText(`Couldn’t load ${currentYear} Year in Review`)).toBeTruthy();
		const retryBtn = within(alert).getByRole('button', { name: 'Try again' });

		// Retry succeeds and loads current year
		getSpy.mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18),
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(retryBtn);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('alert')).toBeNull();

		// Switching to previous year fails -> preserves loaded current year data and shows inline recovery banner
		getSpy.mockRejectedValueOnce(new Error('Gateway failure'));
		await fireEvent.click(screen.getByRole('radio', { name: String(currentYear - 1) }));

		const inlineAlert = await screen.findByRole('alert');
		expect(inlineAlert.textContent).toContain(`Couldn’t load ${currentYear - 1} Year in Review`);
		expect(inlineAlert.textContent).toContain(`Showing ${currentYear} below`);
		expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1);

		// Clicking Try again recovers the requested year
		getSpy.mockResolvedValueOnce({
			data: makeWrapped(currentYear - 1, 9, {
				topMovies: [{ ratingKey: 'm-prev', title: 'Perfect Blue', playCount: 3, watchDurationSec: 16_200 }]
			}),
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(within(inlineAlert).getByRole('button', { name: 'Try again' }));

		await waitFor(() => expect(screen.getAllByText('Perfect Blue').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('alert')).toBeNull();
	});

	it('keeps Unique Titles KPI strictly video-only in mixed music+video years while reporting unique tracks in Most Played Music (F2)', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 25, {
				uniqueMoviesCount: 6,
				uniqueShowsCount: 4,
				uniqueTracksCount: 15,
				totalMusicPlays: 12,
				totalListenDurationSec: 2_400,
				topTracks: [
					{
						ratingKey: 'trk-1',
						title: 'Feather',
						artist: 'Nujabes',
						playCount: 12,
						listenDurationSec: 2_400
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const summary = await screen.findByRole('region', { name: 'Year summary' });
		expect(within(summary).getByText('Unique Titles')).toBeTruthy();
		expect(within(summary).getByText('10')).toBeTruthy();
		expect(within(summary).getByText('6 movies · 4 shows')).toBeTruthy();
		expect(within(summary).queryByText(/tracks/)).toBeNull();

		const musicSection = screen.getByRole('region', { name: 'Most Played Music' });
		expect(within(musicSection).getByText('15 tracks · 12 plays · 40m listening')).toBeTruthy();
	});

	it('explicitly labels the monthly chart metric with clear units and switches inline between Plays and Watch Time without refetching (F3)', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18, {
				playsByMonth: [
					{ month: 10, monthName: 'Oct', playCount: 10, watchDurationSec: 72_000 },
					{ month: 11, monthName: 'Nov', playCount: 18, watchDurationSec: 36_000 }
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByRole('heading', { name: 'Monthly Plays' })).toBeTruthy());
		expect(screen.getByText('Peak: Nov · 18 plays')).toBeTruthy();
		const yAxis = screen.getByTestId('bar-chart-y-axis');
		expect(yAxis.textContent).toContain('18 plays');

		const metricGroup = screen.getByRole('radiogroup', { name: 'Monthly activity metric' });
		expect(within(metricGroup).getByRole('radio', { name: 'Plays' }).getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(within(metricGroup).getByRole('radio', { name: 'Watch Time' }));

		expect(screen.getByRole('heading', { name: 'Monthly Watch Time' })).toBeTruthy();
		expect(screen.getByText('Peak: Oct · 20h 0m')).toBeTruthy();
		expect(screen.getByTestId('bar-chart-y-axis').textContent).toContain('20h');
		expect(getSpy).toHaveBeenCalledTimes(1);

		// Respects duration preference as initial chart metric
		cleanup();
		clearRouteCache();
		preferencesStore.prefs = { ...preferencesStore.prefs, analyticsMetric: 'duration' };
		getSpy.mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Monthly Watch Time' })).toBeTruthy());
		expect(
			within(screen.getByRole('radiogroup', { name: 'Monthly activity metric' }))
				.getByRole('radio', { name: 'Watch Time' })
				.getAttribute('aria-checked')
		).toBe('true');
	});

	it('syncs selectedYear and adminScope into URL query params via replaceState and keeps deep-linked older years pinned (F4)', async () => {
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'sergiu',
			displayName: 'Sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		pageState.url = new URL('http://localhost/wrapped?year=2022&scope=server');

		vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
			const year = opts?.params?.path?.year ?? currentYear;
			return {
				data: makeWrapped(year, 12),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(WrappedPage);

		const scopeGroup = screen.getByRole('radiogroup', { name: 'Year in Review scope' });
		const yearGroup = screen.getByRole('radiogroup', { name: 'Year in Review year' });

		// Initial hydration from URL query params
		expect(within(scopeGroup).getByRole('radio', { name: 'Server-wide' }).getAttribute('aria-checked')).toBe('true');
		expect(within(yearGroup).getByRole('radio', { name: '2022' }).getAttribute('aria-checked')).toBe('true');

		// Clicking 2025 syncs URL via replaceState AND keeps 2022 pinned in year picker options
		await fireEvent.click(within(yearGroup).getByRole('radio', { name: String(currentYear - 1) }));
		expect(replaceState).toHaveBeenLastCalledWith(`/wrapped?year=${currentYear - 1}&scope=server`, {});
		expect(within(yearGroup).getByRole('radio', { name: '2022' })).toBeTruthy();

		// Switching scope back to My Review drops ?scope=server
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'My Review' }));
		expect(replaceState).toHaveBeenLastCalledWith(`/wrapped?year=${currentYear - 1}`, {});
	});

	it('renders valid phrasing markup with concise punctuated aria-labels, poster-led Standout Pick, and 44px mobile SegmentedControl targets (F5, F6, F7)', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18, {
				highlights: {
					standoutPick: {
						ratingKey: 'm-standout',
						title: 'Past Lives',
						year: 2023,
						thumbUrl: '/api/v1/media/m-standout/thumb',
						mediaAvailable: true,
						reasonCode: 'instant_watch',
						watchDurationSec: 6_360,
						arrivalDeltaHours: 2.0,
						pauseDurationSec: 0,
						sessionCount: 1,
						completionPercent: 98
					}
				},
				topTracks: [
					{
						ratingKey: 'trk-1',
						title: 'Feather',
						artist: 'Nujabes',
						playCount: 5,
						listenDurationSec: 1_000
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		const { container } = render(WrappedPage);

		const standoutBtn = await screen.findByTestId('standout-pick-card');
		const posterImg = standoutBtn.querySelector('img');
		expect(posterImg?.getAttribute('src')).toBe('/api/v1/media/m-standout/thumb?w=160');
		expect(posterImg?.getAttribute('width')).toBe('72');
		expect(posterImg?.getAttribute('height')).toBe('108');
		expect(posterImg?.getAttribute('loading')).toBe('eager');
		expect(within(standoutBtn).getByText('Watch Time')).toBeTruthy();
		expect(within(standoutBtn).getByText('Completion')).toBeTruthy();
		expect(within(standoutBtn).getByText('Single sitting')).toBeTruthy();
		expect(standoutBtn.hasAttribute('aria-label')).toBe(false);
		expect(standoutBtn.textContent).toContain('Past Lives (2023)');

		// Zero <p> inside any <button>, and zero <div> inside Standout Pick or ranking buttons
		for (const btn of Array.from(container.querySelectorAll('button'))) {
			expect(btn.querySelector('p')).toBeNull();
		}
		expect(standoutBtn.querySelector('div')).toBeNull();
		for (const label of [/Spirited Away/, /Severance/, /Nujabes · Feather/]) {
			for (const btn of screen.getAllByRole('button', { name: label })) {
				expect(btn.querySelector('div')).toBeNull();
			}
		}

		// Mobile touch target compliance (min-h-11) on Wrapped SegmentedControl buttons
		const yearRadio = within(screen.getByRole('radiogroup', { name: 'Year in Review year' })).getByRole('radio', {
			name: String(currentYear)
		});
		expect(yearRadio.className).toContain('min-h-11');
		const metricRadio = within(screen.getByRole('radiogroup', { name: 'Monthly activity metric' })).getByRole('radio', {
			name: 'Plays'
		});
		expect(metricRadio.className).toContain('min-h-11');
	});

	it('announces year switches via aria-busy, sr-only role=status, and a subtle header progress indicator (F8)', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(IN_SEASON_DATE);
		const deferred: { resolve: ((val: unknown) => void) | null } = { resolve: null };
		const getSpy = vi.spyOn(api, 'GET');
		getSpy.mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18),
			response: new Response(null, { status: 200 })
		} as never);
		getSpy.mockImplementationOnce(
			(() =>
				new Promise((resolve) => {
					deferred.resolve = resolve;
				})) as never
		);

		render(WrappedPage);

		await waitFor(() => expect(screen.getAllByText('Spirited Away').length).toBeGreaterThanOrEqual(1));
		expect(screen.getByTestId('wrapped-content').getAttribute('aria-busy')).toBe('false');
		expect(screen.queryByTestId('wrapped-refresh-indicator')).toBeNull();

		await fireEvent.click(screen.getByRole('radio', { name: String(currentYear - 1) }));
		await vi.advanceTimersByTimeAsync(200);

		expect(screen.getByTestId('wrapped-content').getAttribute('aria-busy')).toBe('true');
		expect(screen.getByTestId('wrapped-refresh-indicator').textContent).toContain('Updating…');
		expect(screen.getByRole('status').textContent).toContain(
			`Updating Year in Review for ${currentYear - 1}…`
		);

		deferred.resolve?.({
			data: makeWrapped(currentYear - 1, 7),
			response: new Response(null, { status: 200 })
		});
		await waitFor(() => expect(screen.getByTestId('wrapped-content').getAttribute('aria-busy')).toBe('false'));
		expect(screen.queryByTestId('wrapped-refresh-indicator')).toBeNull();
	});

	it('preserves the Dec 1–Jan 7 seasonal lockout off-season with contextual copy for admin ?userId= deep-links (F9)', async () => {
		vi.setSystemTime(new Date(2026, 3, 15, 12, 0, 0)); // Apr 15, 2026 (off-season)
		authStore.principal = {
			...authStore.principal!,
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		pageState.url = new URL('http://localhost/wrapped?userId=u-bob');
		const getSpy = vi.spyOn(api, 'GET');

		render(WrappedPage);

		expect(screen.getByText('Year in Review returns December 1')).toBeTruthy();
		expect(
			screen.getByText('Annual Year in Review recaps are available from December 1 through January 7.')
		).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Back to User profile' }).getAttribute('href')).toBe('/users/u-bob');
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('shows multi-server header aggregation badge, server provenance badges, and duplicate-title server disambiguation (F10)', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		serversStore.servers = [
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
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 20, {
				topMoviesRankingMode: 'watches',
				highlights: {
					standoutPick: {
						ratingKey: 'm-standout',
						title: 'Past Lives',
						year: 2023,
						serverId: 'srv-plex',
						thumbUrl: '/api/v1/media/m-standout/thumb',
						mediaAvailable: true,
						reasonCode: 'unbroken_watch',
						watchDurationSec: 6_360,
						pauseDurationSec: 0,
						sessionCount: 1,
						completionPercent: 100
					}
				},
				topMovies: [
					{
						ratingKey: 'm-dune-plex',
						title: 'Dune',
						year: 2021,
						serverId: 'srv-plex',
						playCount: 4,
						completedPlayCount: 4,
						watchDurationSec: 36_000
					},
					{
						ratingKey: 'm-dune-jf',
						title: 'Dune',
						year: 2021,
						serverId: 'srv-jf',
						playCount: 2,
						completedPlayCount: 2,
						watchDurationSec: 18_000
					}
				],
				topShows: [
					{
						ratingKey: 's-1',
						title: 'Severance',
						serverId: 'srv-jf',
						playCount: 8,
						completedPlayCount: 8,
						watchDurationSec: 28_800
					}
				],
				mostRewatched: [
					{
						ratingKey: 'm-dune-plex',
						mediaType: 'movie',
						title: 'Dune',
						serverId: 'srv-plex',
						playCount: 4,
						completedPlayCount: 4,
						watchDurationSec: 36_000
					}
				],
				topTracks: [
					{
						ratingKey: 'trk-1',
						title: 'Feather',
						artist: 'Nujabes',
						serverId: 'srv-jf',
						playCount: 5,
						listenDurationSec: 1_000
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		expect(await screen.findByText('Dune (2021 · Home Plex)')).toBeTruthy();
		expect(screen.getByText('Across 2 servers')).toBeTruthy();
		expect(screen.getByText('Dune (2021 · Studio Jellyfin)')).toBeTruthy();

		const standoutBtn = screen.getByTestId('standout-pick-card');
		expect(within(standoutBtn).getByText('PLEX · Home Plex')).toBeTruthy();

		const severanceBtn = screen.getByRole('button', { name: /Severance.*Studio Jellyfin/ });
		expect(within(severanceBtn).getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();

		const trackBtn = screen.getByRole('button', { name: /Nujabes · Feather.*Studio Jellyfin/ });
		expect(within(trackBtn).getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();
	});

	it('renders Streak & Completion KPI, cadence-focused Peak Activity subtitle, and unified KPI value sizing (F11)', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 433, {
				completedPlays: 390,
				averageCompletionPercent: 90,
				longestBingeStreakDays: 73,
				peakMonth: 'Oct',
				peakDayOfWeek: 'Sun',
				playsByMonth: [
					{ month: 10, monthName: 'Oct', playCount: 68, watchDurationSec: 120_000 },
					{ month: 11, monthName: 'Nov', playCount: 40, watchDurationSec: 72_000 }
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const summary = await screen.findByRole('region', { name: 'Year summary' });
		expect(within(summary).getByText('Streak & Completion')).toBeTruthy();
		expect(within(summary).queryByText('Binge & Completion')).toBeNull();
		expect(within(summary).getByText('73d · 90%')).toBeTruthy();
		expect(within(summary).getByText('Longest streak · 390 finished')).toBeTruthy();

		expect(within(summary).getByText('Peak Activity')).toBeTruthy();
		expect(within(summary).getByText('Oct · Sun')).toBeTruthy();
		expect(within(summary).getByText('68 plays in Oct · Sundays busiest')).toBeTruthy();
		expect(within(summary).queryByText(/Top movie/)).toBeNull();

		// Peak Activity KPI card applies unified text-xl sm:text-2xl override
		const peakCard = within(summary).getByText('Peak Activity').closest('div');
		expect(peakCard?.className).toContain('[&>div:first-of-type]:text-xl');
		expect(peakCard?.className).toContain('sm:[&>div:first-of-type]:text-2xl');
	});

	it('adds a pre-filtered History drill-down link in the Monthly Activity bar popover including userId when scoped (F12)', async () => {
		pageState.url = new URL(`http://localhost/wrapped?userId=u-bob&year=${currentYear}`);
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 68, {
				timeZone: 'UTC',
				playsByMonth: [
					{ month: 10, monthName: 'Oct', playCount: 68, watchDurationSec: 120_000 },
					{ month: 11, monthName: 'Nov', playCount: 0, watchDurationSec: 0 }
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByRole('heading', { name: 'Monthly Plays' })).toBeTruthy());

		// Clicking Oct bar opens popover with pre-filtered History drill-down link
		await fireEvent.click(screen.getByRole('button', { name: /Oct 2026: 68 plays/ }));
		const octLink = await screen.findByRole('link', { name: /View Oct in History/ });
		const href = octLink.getAttribute('href') ?? '';
		const parsed = new URL(href, 'http://localhost');
		expect(parsed.pathname).toBe('/history');
		expect(parsed.searchParams.get('from')).toBe(`${currentYear}-10-01T00:00:00.000Z`);
		expect(parsed.searchParams.get('to')).toBe(`${currentYear}-10-31T23:59:59.999Z`);
		expect(parsed.searchParams.get('userId')).toBe('u-bob');
	});

	it('renders a quiet Server-wide note explaining that Highlights & Patterns are personal without creating a Highlights region (F15)', async () => {
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'sergiu',
			displayName: 'Sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		pageState.url = new URL('http://localhost/wrapped?scope=server');
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 42),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const note = await screen.findByTestId('server-wide-highlights-note');
		expect(note.getAttribute('role')).toBe('note');
		expect(note.textContent).toContain('Highlights & Patterns are personal to individual viewers');
		expect(within(note).getByRole('link', { name: 'Users' }).getAttribute('href')).toBe('/users');
		expect(screen.queryByRole('region', { name: 'Highlights & Patterns' })).toBeNull();

		// Linked admin can switch straight back to My Review from the note
		await fireEvent.click(within(note).getByRole('button', { name: 'My Review' }));
		await waitFor(() => expect(screen.queryByTestId('server-wide-highlights-note')).toBeNull());
	});

	it('branches empty-year copy for completed past years and renders actionable Switch + Import CTAs (F20)', async () => {
		const pastYear = currentYear - 2;
		pageState.url = new URL(`http://localhost/wrapped?year=${pastYear}`);
		authStore.principal = {
			...authStore.principal!,
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: ['mu-admin']
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
			const year = opts?.params?.path?.year ?? pastYear;
			return {
				data: makeWrapped(year, year === pastYear ? 0 : 12),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText(`No plays recorded in ${pastYear}`)).toBeTruthy());
		expect(screen.getByText(`No playback was recorded in ${pastYear}.`)).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Import Tautulli history' }).getAttribute('href')).toBe('/admin#import');

		const switchBtn = screen.getByRole('button', { name: `Switch to ${currentYear}` });
		await fireEvent.click(switchBtn);
		await waitFor(() =>
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/wrapped/{year}',
				expect.objectContaining({
					params: expect.objectContaining({ path: { year: currentYear } })
				})
			)
		);
	});

	it('renders compact 28x42 posters on video ranking rows and 32x32 album art on music rows with icon fallbacks (F21)', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 20, {
				topMovies: [
					{
						ratingKey: 'm-1',
						title: 'Spirited Away',
						thumbUrl: '/api/v1/media/m-1/thumb',
						playCount: 4,
						watchDurationSec: 28_800
					}
				],
				topShows: [
					{
						ratingKey: 's-1',
						title: 'Severance',
						thumbUrl: null,
						playCount: 9,
						watchDurationSec: 32_400
					}
				],
				mostRewatched: [
					{
						ratingKey: 'm-1',
						mediaType: 'movie',
						title: 'Spirited Away',
						thumbUrl: '/api/v1/media/m-1/thumb',
						playCount: 4,
						watchDurationSec: 28_800
					}
				],
				uniqueTracksCount: 1,
				totalMusicPlays: 5,
				totalListenDurationSec: 900,
				topTracks: [
					{
						ratingKey: 't-1',
						title: 'Feather',
						artist: 'Nujabes',
						album: 'Modal Soul',
						thumbUrl: '/api/v1/media/t-1/thumb',
						playCount: 5,
						listenDurationSec: 900
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByRole('heading', { name: 'Top Movies' })).toBeTruthy());

		const movieButtons = screen.getAllByRole('button', { name: /Spirited Away/ });
		const movieImg = movieButtons[0]?.querySelector('img');
		expect(movieImg?.getAttribute('width')).toBe('28');
		expect(movieImg?.getAttribute('height')).toBe('42');

		const showBtn = screen.getByRole('button', { name: /Severance/ });
		expect(showBtn.querySelector('[data-compact-poster-fallback]')).toBeTruthy();

		const trackBtn = screen.getByRole('button', { name: /Nujabes · Feather/ });
		const trackImg = trackBtn.querySelector('img');
		expect(trackImg?.getAttribute('width')).toBe('32');
		expect(trackImg?.getAttribute('height')).toBe('32');
	});

	it('avoids an orphan 5th cell in Most Played Music by spanning #01 full width and supports up to 6 tracks with index-safe keys (F23)', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const makeTracks = (count: number) =>
			Array.from({ length: count }, (_, idx) => ({
				ratingKey: idx < 2 ? 'dup-key' : `trk-${idx}`,
				title: `Track ${idx + 1}`,
				artist: 'Nujabes',
				album: 'Modal Soul',
				playCount: 10 - idx,
				listenDurationSec: (10 - idx) * 180
			}));

		// 5 tracks -> #01 spans full width above 2x2 grid of #02-#05
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 40, {
				uniqueTracksCount: 5,
				totalMusicPlays: 40,
				totalListenDurationSec: 7_200,
				topTracks: makeTracks(5)
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const musicSection = await screen.findByRole('region', { name: 'Most Played Music' });
		const trackButtons5 = within(musicSection).getAllByRole('button');
		expect(trackButtons5).toHaveLength(5);
		expect(trackButtons5[0].className).toContain('md:col-span-2');
		expect(trackButtons5[1].className).not.toContain('md:col-span-2');

		// 6 tracks -> symmetrical 3x2 grid with no col-span-2
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 50, {
				uniqueTracksCount: 7,
				totalMusicPlays: 50,
				totalListenDurationSec: 9_000,
				topTracks: makeTracks(7)
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const musicSection6 = await screen.findByRole('region', { name: 'Most Played Music' });
		const trackButtons6 = within(musicSection6).getAllByRole('button');
		expect(trackButtons6).toHaveLength(6);
		expect(trackButtons6[0].className).not.toContain('md:col-span-2');
	});

	it('gates pattern skeletons on !isServerWideView and includes 3-column ranking skeletons during initial load (F24)', async () => {
		vi.spyOn(api, 'GET').mockImplementation((() => new Promise(() => {})) as never);

		// Personal view: renders pattern skeletons AND 3-column ranking skeletons
		render(WrappedPage);
		expect(screen.getByTestId('wrapped-skeleton-patterns')).toBeTruthy();
		expect(screen.getByTestId('wrapped-skeleton-rankings')).toBeTruthy();

		// Server-wide view: omits pattern skeletons while keeping 3-column ranking skeletons
		cleanup();
		clearRouteCache();
		authStore.principal = {
			...authStore.principal!,
			role: 'ADMIN',
			linkedMediaUserIds: []
		};
		render(WrappedPage);
		expect(screen.queryByTestId('wrapped-skeleton-patterns')).toBeNull();
		expect(screen.getByTestId('wrapped-skeleton-rankings')).toBeTruthy();
	});

	it('renders a closing footer with full-year History link and Copy recap summary button with accessible Copied feedback (F26)', async () => {
		const writeTextSpy = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: writeTextSpy },
			configurable: true
		});

		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 18, { timeZone: 'UTC' }),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		const footer = await screen.findByTestId('wrapped-footer');
		const historyLink = within(footer).getByRole('link', {
			name: new RegExp(`Explore all 18 plays from ${currentYear} in History`)
		});
		const parsed = new URL(historyLink.getAttribute('href') ?? '', 'http://localhost');
		expect(parsed.pathname).toBe('/history');
		expect(parsed.searchParams.get('from')).toBe(`${currentYear}-01-01T00:00:00.000Z`);
		expect(parsed.searchParams.get('to')).toBe(`${currentYear}-12-31T23:59:59.999Z`);

		const copyBtn = within(footer).getByRole('button', { name: 'Copy recap summary' });
		await fireEvent.click(copyBtn);

		await waitFor(() => expect(writeTextSpy).toHaveBeenCalledTimes(1));
		expect(writeTextSpy.mock.calls[0]?.[0]).toContain(`${currentYear} Year in Review (Miru)`);
		expect(await within(footer).findByRole('button', { name: 'Copied' })).toBeTruthy();
		expect(screen.getByRole('status').textContent).toContain('Recap summary copied to clipboard');
	});

	it('hides Most Played Music and music KPI wording when music feature is disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: false };
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeWrapped(currentYear, 25, {
				uniqueMoviesCount: 6,
				uniqueShowsCount: 4,
				uniqueTracksCount: 5,
				totalMusicPlays: 7,
				totalListenDurationSec: 1_260,
				topTracks: [
					{
						serverId: 'srv-plex',
						ratingKey: 'trk-feather',
						title: 'Feather',
						album: 'Modal Soul',
						artist: 'Nujabes',
						playCount: 7,
						listenDurationSec: 1_260,
						uniqueListeners: 2,
						mediaAvailable: true
					}
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Top Movies' })).toBeTruthy());
		expect(screen.queryByRole('heading', { name: 'Most Played Music' })).toBeNull();
		expect(screen.getByText(`${currentYear} Watch Time`)).toBeTruthy();
		expect(screen.queryByText(`${currentYear} Play Time`)).toBeNull();
	});
});
