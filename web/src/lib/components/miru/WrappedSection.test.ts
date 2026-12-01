import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { WrappedStatsResponse } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import WrappedSection from './WrappedSection.svelte';

function makeWrapped(overrides: Partial<WrappedStatsResponse> = {}): WrappedStatsResponse {
	return {
		year: 2026,
		totalPlays: 18,
		totalWatchDurationSec: 64_800,
		completedPlays: 16,
		averageCompletionPercent: 93,
		longestBingeStreakDays: 4,
		activeDaysCount: 10,
		uniqueMoviesCount: 4,
		uniqueShowsCount: 2,
		peakMonth: 'Nov',
		peakDayOfWeek: 'Saturday',
		topMovies: [],
		topShows: [],
		mostRewatched: [],
		topPlatforms: [],
		topClients: [],
		decisionBreakdown: {
			directPlay: 18,
			directStream: 0,
			transcode: 0,
			hwTranscode: 0,
			total: 18,
			directPlayPercent: 100,
			directStreamPercent: 0,
			transcodePercent: 0,
			hwTranscodePercent: 0
		},
		playsByMonth: [{ month: 11, monthName: 'Nov', playCount: 18, watchDurationSec: 64_800 }],
		...overrides
	};
}

describe('WrappedSection', () => {
	afterEach(() => {
		cleanup();
	});

	it('reframes Longest Films fallback honestly in the compact tile and summary sheet when no movies were rewatched', async () => {
		const wrapped = makeWrapped({
			topMoviesRankingMode: 'longest',
			uniqueMoviesCount: 3,
			uniqueShowsCount: 0,
			topMovies: [
				{ ratingKey: 'm-1', title: 'Seven Samurai', playCount: 2, completedPlayCount: 1, watchDurationSec: 12_420 },
				{ ratingKey: 'm-2', title: 'Arrival', playCount: 1, completedPlayCount: 1, watchDurationSec: 6_960 }
			],
			topShows: [],
			mostRewatched: []
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		expect(screen.getByText('Movies Watched')).toBeTruthy();
		expect(screen.getByText('3 movies finished')).toBeTruthy();
		expect(screen.getByText('Longest film: Seven Samurai')).toBeTruthy();
		expect(screen.queryByText('Top Movie & Show')).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));

		expect(screen.getByRole('heading', { name: 'Longest Films (2026)' })).toBeTruthy();
		expect(screen.getByText('No movies rewatched this year')).toBeTruthy();
		expect(screen.getByText('3h 27m · 1 watch')).toBeTruthy();
		// No fabricated #1 prefix on Longest Films rows
		expect(screen.queryByText(/^1\.\s*Seven Samurai/)).toBeNull();
	});

	it('renders canonical viewers, duplicate-title years, and true rewatch badges inside the summary sheet', async () => {
		const wrapped = makeWrapped({
			topMoviesRankingMode: 'viewers',
			topMovies: [
				{ ratingKey: 'm-2021', title: 'Dune', year: 2021, playCount: 6, completedPlayCount: 5, uniqueViewers: 4, watchDurationSec: 36_000 },
				{ ratingKey: 'm-1984', title: 'Dune', year: 1984, playCount: 3, completedPlayCount: 2, uniqueViewers: 2, watchDurationSec: 16_200 }
			],
			topShows: [
				{ ratingKey: 's-1', title: 'Severance', playCount: 24, completedPlayCount: 20, uniqueViewers: 5, watchDurationSec: 72_000 }
			],
			mostRewatched: [
				{
					ratingKey: 'm-2021',
					mediaType: 'movie',
					title: 'Dune',
					playCount: 9,
					completedPlayCount: 6,
					rewatchCount: 3,
					uniqueRewatchers: 3,
					watchDurationSec: 43_200
				}
			]
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Server',
			analyticsMetric: 'plays'
		});

		expect(screen.getByText('Top Movie & Show')).toBeTruthy();
		expect(screen.getByText('Dune (2021)')).toBeTruthy();
		expect(screen.getByText('Show: Severance')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));

		expect(screen.getByRole('heading', { name: 'Top Movies (2026)' })).toBeTruthy();
		expect(screen.getByText('By viewers')).toBeTruthy();
		expect(screen.getByText('Dune (1984)')).toBeTruthy();
		expect(screen.getByText('4 viewers · 5 watches · 10h 0m')).toBeTruthy();

		expect(screen.getByText('Balanced by viewers & activity')).toBeTruthy();
		expect(screen.getByText('5 viewers · 20 plays · 20h 0m')).toBeTruthy();

		expect(screen.getByText('6x')).toBeTruthy();
		expect(screen.queryByText('9x')).toBeNull();
		expect(screen.getByText('3 viewers rewatched · 3 rewatches · 12h 0m')).toBeTruthy();
	});

	it('renders compact Standout Pick and highlights preview in the card and summary sheet, and opens MediaDetailsModal on click', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const wrapped = makeWrapped({
			topMoviesRankingMode: 'longest',
			highlights: {
				standoutPick: {
					ratingKey: 'm-standout',
					title: 'Past Lives',
					year: 2023,
					mediaAvailable: true,
					reasonCode: 'scene_replay',
					watchDurationSec: 6_360,
					pauseDurationSec: 0,
					sessionCount: 1,
					completionPercent: 100
				},
				instantWatch: {
					ratingKey: 'm-iw',
					title: 'Dune: Part Two',
					year: 2024,
					mediaAvailable: true,
					arrivalDeltaSec: 7_200,
					addedAtMs: 1_710_000_000_000,
					startedAtMs: 1_710_007_200_000
				},
				favoriteDecade: {
					decade: 1990,
					label: '1990s',
					movieCount: 8,
					totalDatedMovies: 15,
					oldestYear: 1982,
					newestYear: 2025
				}
			}
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays',
			serverId: 'srv-1'
		});

		expect(screen.getByText('Standout Pick')).toBeTruthy();
		expect(screen.getByText('Watched + replayed favorite scenes')).toBeTruthy();
		expect(screen.getByText('Past Lives (2023)')).toBeTruthy();
		expect(screen.getByText('Most Anticipated')).toBeTruthy();
		expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		expect(screen.getByText('Favorite Era')).toBeTruthy();
		expect(screen.getByText('1990s')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Past Lives/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'm-standout',
			expect.objectContaining({ serverId: 'srv-1', title: 'Past Lives' })
		);

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.getByRole('heading', { name: 'Highlights (2026)' })).toBeTruthy();
	});
});
