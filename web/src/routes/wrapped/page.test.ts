import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { WrappedStatsResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import WrappedPage from './+page.svelte';

const currentYear = new Date().getUTCFullYear();

function makeWrapped(year: number, totalPlays = 18): WrappedStatsResponse {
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
		]
	};
}

describe('Viewer Year in Review (/wrapped)', () => {
	beforeEach(() => {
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

	it('uses server-wide subtitle when an unlinked admin views Wrapped', async () => {
		authStore.principal = {
			...authStore.principal!,
			role: 'ADMIN',
			linkedMediaUserIds: []
		};
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeWrapped(currentYear, 10),
			response: new Response(null, { status: 200 })
		} as never);

		render(WrappedPage);

		await waitFor(() =>
			expect(screen.getByText(`Server-wide ${currentYear} playback highlights, monthly cadence, and top titles`)).toBeTruthy()
		);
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
});
