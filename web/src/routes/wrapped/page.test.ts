import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { WrappedStatsResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { resolveBrowserTimeZone } from '$lib/wrappedHighlights';
import { getDefaultWrappedYear } from '$lib/wrappedSeason';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import WrappedPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/wrapped') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

const currentYear = getDefaultWrappedYear();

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
		clearRouteCache();
		pageState.url = new URL('http://localhost/wrapped');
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
		serversStore.reset();
	});

	afterEach(() => {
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
		expect(screen.getByRole('heading', { name: `Monthly Activity (${currentYear})` })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: /Top Platforms/ })).toBeNull();
		expect(screen.getByRole('heading', { name: `Top Movies (${currentYear})` })).toBeTruthy();
		expect(screen.getByRole('heading', { name: `Top Shows (${currentYear})` })).toBeTruthy();
		expect(screen.getByRole('heading', { name: `Most Rewatched (${currentYear})` })).toBeTruthy();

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

	it('supports admin ?userId= and ?year= deep-links with subject badge, subtitle, and back controls', async () => {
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
		expect(screen.getByText('Bob Viewer')).toBeTruthy();
		expect(screen.getByText(`Bob Viewer’s ${targetYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(screen.getByRole('link', { name: /User profile/ }).getAttribute('href')).toBe('/users/u-bob');
		expect(screen.getByRole('link', { name: 'Back to My Review' }).getAttribute('href')).toBe('/wrapped');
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

	it('shows the unlinked empty state without calling the API for an unlinked viewer', async () => {
		authStore.principal = {
			...authStore.principal!,
			linkedMediaUserIds: []
		};
		const getSpy = vi.spyOn(api, 'GET');

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText(/No media user linked to your account/i)).toBeTruthy());
		expect(screen.getByText(/before your Year in Review can appear here/i)).toBeTruthy();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('shows an empty state when the selected year has no plays', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 0),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() => expect(screen.getByText(`No plays recorded in ${currentYear}`)).toBeTruthy());
		expect(screen.queryByRole('heading', { name: `Monthly Activity (${currentYear})` })).toBeNull();
	});

	it('shows "By watches" with Top movie subtitle when movies were rewatched, and reframes as Longest Films without #01 emphasis when topMoviesRankingMode is longest', async () => {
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
		expect(screen.getByRole('heading', { name: `Top Movies (${currentYear})` })).toBeTruthy();
		expect(screen.getByText('Top movie: Spirited Away')).toBeTruthy();
		expect(screen.getAllByText('3 watches · 6h 0m').length).toBeGreaterThanOrEqual(2);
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
			expect(screen.getByRole('heading', { name: `Longest Films (${currentYear})` })).toBeTruthy()
		);
		expect(screen.getByText('No movies rewatched this year')).toBeTruthy();
		expect(screen.getByText('Top show: Severance')).toBeTruthy();
		expect(screen.queryByText('Top movie: Three Hour Epic')).toBeNull();
		const epicBtn = screen.getByRole('button', { name: /Three Hour Epic/ });
		expect(within(epicBtn).queryByText('01')).toBeNull();
		expect(within(epicBtn).getByText('3h 0m · 1 watch')).toBeTruthy();
		expect(screen.getByText('Indie Film')).toBeTruthy();

		// When no shows exist either, KPI subtitle falls back to Longest film instead of Top movie
		cleanup();
		clearRouteCache();

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 4, {
				topMoviesRankingMode: 'longest',
				uniqueMoviesCount: 2,
				uniqueShowsCount: 0,
				topMovies: [
					{ ratingKey: 'm-epic', title: 'Three Hour Epic', playCount: 1, completedPlayCount: 1, watchDurationSec: 10_800 }
				],
				topShows: [],
				mostRewatched: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByText('Longest film: Three Hour Epic')).toBeTruthy());
		expect(screen.queryByText('Top movie: Three Hour Epic')).toBeNull();
	});

	it('renders canonical viewers, duplicate-title years, Hybrid 3b Top Shows context, and true rewatch counts on Server-wide Wrapped', async () => {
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
		expect(screen.getByText('Top movie: Dune (2021)')).toBeTruthy();
		expect(screen.getByText('Dune (2021)')).toBeTruthy();
		expect(screen.getByText('Dune (1984)')).toBeTruthy();
		expect(screen.getByText('5 viewers · 6 watches · 15h 0m')).toBeTruthy();
		expect(screen.getByText('2 viewers · 2 watches · 4h 30m')).toBeTruthy();

		expect(screen.getByText('Balanced by viewers & activity')).toBeTruthy();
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

	it('defaults to the latest completed year and omits the incomplete current year outside Dec 1–Jan 7 unless explicitly deep-linked', async () => {
		vi.useFakeTimers();
		try {
			vi.setSystemTime(new Date(2026, 3, 15, 12, 0, 0)); // Apr 15, 2026 (off-season)
			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
				const year = opts?.params?.path?.year ?? 2025;
				return {
					data: makeWrapped(year, 10),
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(WrappedPage);

			await waitFor(() => {
				expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year: 2025 },
						query: expect.objectContaining({ metric: 'plays' })
					},
					signal: expect.any(AbortSignal)
				});
			});
			expect(screen.getByRole('radio', { name: '2025' })).toBeTruthy();
			expect(screen.getByRole('radio', { name: '2024' })).toBeTruthy();
			expect(screen.getByRole('radio', { name: '2023' })).toBeTruthy();
			expect(screen.queryByRole('radio', { name: '2026' })).toBeNull();

			// Explicit ?year=2026 deep-link includes 2026 in the picker
			cleanup();
			clearRouteCache();
			pageState.url = new URL('http://localhost/wrapped?year=2026');
			render(WrappedPage);

			await waitFor(() => {
				expect(getSpy).toHaveBeenLastCalledWith('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year: 2026 },
						query: expect.objectContaining({ metric: 'plays' })
					},
					signal: expect.any(AbortSignal)
				});
			});
			expect(screen.getByRole('radio', { name: '2026' })).toBeTruthy();
			expect(screen.getByRole('radio', { name: '2025' })).toBeTruthy();
		} finally {
			vi.useRealTimers();
		}
	});

	it('updates default selected year reactively when profile timezone loads across the Dec 1 season boundary', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			// 2026-11-30T23:30:00Z is Nov 30 in UTC (default 2025) and Dec 1 in Asia/Tokyo (default 2026)
			vi.setSystemTime(new Date('2026-11-30T23:30:00.000Z'));
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };

			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { path?: { year?: number } } }) => {
				const year = opts?.params?.path?.year ?? 2025;
				return {
					data: makeWrapped(year, 10),
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(WrappedPage);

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

			// Async preferences load sets Asia/Tokyo: defaultWrappedYear flips to 2026 and fetches 2026 automatically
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
			vi.useRealTimers();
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
		await waitFor(() => expect(screen.getByRole('heading', { name: `Most Played Music (${currentYear})` })).toBeTruthy());
		expect(screen.getByRole('heading', { name: `Most Rewatched (${currentYear})` })).toBeTruthy();
		expect(screen.getByText(`${currentYear} Play Time`)).toBeTruthy();
		expect(screen.getByText('2 tracks · 7 plays · 21m listening')).toBeTruthy();
		expect(screen.getByText('Modal Soul · 2 listeners · 7 plays · 21m')).toBeTruthy();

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
		await waitFor(() => expect(screen.getByRole('heading', { name: `Most Played Music (${currentYear})` })).toBeTruthy());
		expect(screen.getByText(`${currentYear} Listening Time`)).toBeTruthy();
		expect(screen.getByText('Streak & Completion')).toBeTruthy();
		expect(screen.getByText('Unique Tracks')).toBeTruthy();
		expect(screen.queryByRole('heading', { name: `Most Rewatched (${currentYear})` })).toBeNull();
	});
});
