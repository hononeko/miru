import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { WrappedStatsResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import WrappedPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/wrapped') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

const currentYear = new Date().getUTCFullYear();

function makeWrapped(
	year: number,
	totalPlays = 18,
	overrides: Partial<WrappedStatsResponse> = {}
): WrappedStatsResponse {
	return {
		year,
		totalPlays,
		totalWatchDurationSec: totalPlays * 3_600,
		completedPlays: Math.max(0, totalPlays - 2),
		averageCompletionPercent: totalPlays > 0 ? 92.5 : 0,
		longestBingeStreakDays: totalPlays > 0 ? 5 : 0,
		activeDaysCount: totalPlays > 0 ? 12 : 0,
		uniqueMoviesCount: totalPlays > 0 ? 6 : 0,
		uniqueShowsCount: totalPlays > 0 ? 4 : 0,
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
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays' }
			}
		});
		expect(screen.queryByRole('radiogroup', { name: 'Year in Review scope' })).toBeNull();
		expect(screen.getByText('Apple TV')).toBeTruthy();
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
					query: { metric: 'plays' }
				}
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
		expect(screen.getByText(`Your ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays', userId: 'acc-admin' }
			}
		});

		// Switch to Server-wide: omits userId and updates subtitle + movie list
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'Server-wide' }));
		await waitFor(() => expect(screen.getAllByText('Server Blockbuster').length).toBeGreaterThanOrEqual(1));
		expect(screen.getByText(`Server-wide ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays' }
			}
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
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays' }
			}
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
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: targetYear },
				query: { metric: 'plays', userId: 'u-bob' }
			}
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
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/wrapped/{year}', {
			params: {
				path: { year: currentYear },
				query: { metric: 'plays' }
			}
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

	it('shows "By plays" caption and Top movie subtitle when movies were rewatched, and "Watched once" with Top show subtitle when every movie has 1 play', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 12, {
				topMovies: [{ ratingKey: 'm-1', title: 'Spirited Away', playCount: 3, watchDurationSec: 21_600 }],
				topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 9, watchDurationSec: 32_400 }]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByText('By plays')).toBeTruthy());
		expect(screen.getByText('Top movie: Spirited Away')).toBeTruthy();

		cleanup();
		clearRouteCache();

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 12, {
				uniqueMoviesCount: 4,
				topMovies: [
					{ ratingKey: 'm-epic', title: 'Three Hour Epic', playCount: 1, watchDurationSec: 10_800 },
					{ ratingKey: 'm-indie', title: 'Indie Film', playCount: 1, watchDurationSec: 5_400 }
				],
				topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 8, watchDurationSec: 28_800 }],
				mostRewatched: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);
		await waitFor(() => expect(screen.getByText('Watched once')).toBeTruthy());
		expect(screen.getByText('Top show: Severance')).toBeTruthy();
		expect(screen.queryByText('Top movie: Three Hour Epic')).toBeNull();
		// Top Movies list itself remains visible
		expect(screen.getByText('Three Hour Epic')).toBeTruthy();
		expect(screen.getByText('Indie Film')).toBeTruthy();
	});
});
