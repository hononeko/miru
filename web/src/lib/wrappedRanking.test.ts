import { describe, expect, it } from 'vitest';
import type { WrappedStatsResponse } from '$api/types';
import {
	buildDuplicateTitleSet,
	formatMediaTitleWithYear,
	formatPeakActivitySubtitle,
	formatRewatchedMeta,
	formatRewatchViewersLabel,
	formatTopMovieMeta,
	formatTopShowMeta,
	resolveTopMoviesRankingMode,
	rewatchBadgeCount,
	showsHaveViewerReach,
	topMoviesCardHeading,
	topMoviesModeCaption
} from './wrappedRanking';

function baseWrapped(overrides: Partial<WrappedStatsResponse> = {}): WrappedStatsResponse {
	return {
		year: 2026,
		timeZone: 'UTC',
		totalPlays: 10,
		totalWatchDurationSec: 36_000,
		completedPlays: 9,
		averageCompletionPercent: 95,
		longestBingeStreakDays: 3,
		activeDaysCount: 6,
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
		playsByMonth: [],
		...overrides
	};
}

describe('wrappedRanking helpers', () => {
	it('resolves explicit topMoviesRankingMode and infers sensible fallbacks when omitted', () => {
		expect(resolveTopMoviesRankingMode(baseWrapped({ topMoviesRankingMode: 'longest' }))).toBe('longest');
		expect(resolveTopMoviesRankingMode(baseWrapped({ topMoviesRankingMode: 'viewers' }))).toBe('viewers');
		expect(resolveTopMoviesRankingMode(baseWrapped({ topMoviesRankingMode: 'watches' }))).toBe('watches');

		// Inferred from movie DTOs when mode is absent
		expect(
			resolveTopMoviesRankingMode(
				baseWrapped({
					topMovies: [{ ratingKey: 'm-1', title: 'Dune', playCount: 3, watchDurationSec: 18_000, uniqueViewers: 3 }]
				})
			)
		).toBe('viewers');
		expect(
			resolveTopMoviesRankingMode(
				baseWrapped({
					topMovies: [{ ratingKey: 'm-1', title: 'Spirited Away', playCount: 4, completedPlayCount: 3, watchDurationSec: 21_600 }]
				})
			)
		).toBe('watches');
		expect(
			resolveTopMoviesRankingMode(
				baseWrapped({
					topMovies: [{ ratingKey: 'm-1', title: 'Seven Samurai', playCount: 2, completedPlayCount: 1, watchDurationSec: 12_420 }]
				})
			)
		).toBe('longest');
	});

	it('disambiguates duplicate titles with (year) only when multiple items share a title', () => {
		const items = [
			{ title: 'Dune', year: 2021 },
			{ title: 'dune', year: 1984 },
			{ title: 'Arrival', year: 2016 },
			{ title: 'No Year', year: null }
		];
		const duplicates = buildDuplicateTitleSet(items);
		expect(formatMediaTitleWithYear(items[0], duplicates)).toBe('Dune (2021)');
		expect(formatMediaTitleWithYear(items[1], duplicates)).toBe('dune (1984)');
		expect(formatMediaTitleWithYear(items[2], duplicates)).toBe('Arrival');
		expect(formatMediaTitleWithYear(items[3], duplicates)).toBe('No Year');
	});

	it('formats movie headings, captions, and row metadata per ranking mode', () => {
		expect(topMoviesCardHeading(2026, 'longest')).toBe('Longest Films (2026)');
		expect(topMoviesCardHeading(2026, 'viewers')).toBe('Top Movies (2026)');
		expect(topMoviesCardHeading(2026, 'watches')).toBe('Top Movies (2026)');

		expect(topMoviesModeCaption('longest')).toBe('No movies rewatched this year');
		expect(topMoviesModeCaption('viewers')).toBe('By viewers');
		expect(topMoviesModeCaption('watches')).toBe('By watches');

		expect(
			formatTopMovieMeta(
				{ ratingKey: 'm-1', title: 'Seven Samurai', playCount: 2, completedPlayCount: 1, watchDurationSec: 12_420 },
				'longest'
			)
		).toBe('3h 27m · 1 watch');

		expect(
			formatTopMovieMeta(
				{ ratingKey: 'm-2', title: 'Dune', playCount: 6, completedPlayCount: 5, uniqueViewers: 4, watchDurationSec: 36_000 },
				'viewers'
			)
		).toBe('4 viewers · 5 watches · 10h 0m');

		expect(
			formatTopMovieMeta(
				{ ratingKey: 'm-3', title: 'Spirited Away', playCount: 5, completedPlayCount: 3, watchDurationSec: 21_600 },
				'watches'
			)
		).toBe('3 watches · 6h 0m');
	});

	it('formats Hybrid 3b server-wide and personal Top Shows metadata', () => {
		const serverShow = {
			ratingKey: 's-1',
			title: 'Severance',
			playCount: 24,
			completedPlayCount: 20,
			uniqueViewers: 5,
			watchDurationSec: 72_000
		};
		const personalShow = {
			ratingKey: 's-2',
			title: 'Andor',
			playCount: 12,
			completedPlayCount: 11,
			watchDurationSec: 39_600
		};
		expect(showsHaveViewerReach([serverShow])).toBe(true);
		expect(showsHaveViewerReach([personalShow])).toBe(false);
		expect(formatTopShowMeta(serverShow)).toBe('5 viewers · 20 plays · 20h 0m');
		expect(formatTopShowMeta(personalShow)).toBe('11 plays · 11h 0m');
	});

	it('formats Most Rewatched badges and metadata for personal and server-wide scopes', () => {
		const personalItem = {
			ratingKey: 'm-1',
			mediaType: 'movie',
			title: 'Spirited Away',
			playCount: 6,
			completedPlayCount: 4,
			rewatchCount: 3,
			uniqueRewatchers: null,
			watchDurationSec: 28_800
		};
		const serverMultiItem = {
			...personalItem,
			completedPlayCount: 7,
			rewatchCount: 4,
			uniqueRewatchers: 3
		};
		const serverSingleItem = {
			...personalItem,
			completedPlayCount: 3,
			rewatchCount: 2,
			uniqueRewatchers: 1
		};
		const legacyItem = {
			ratingKey: 'm-2',
			mediaType: 'movie',
			title: 'Akira',
			playCount: 3,
			watchDurationSec: 21_600
		};

		expect(rewatchBadgeCount(personalItem)).toBe(4);
		expect(formatRewatchViewersLabel(null)).toBeNull();
		expect(formatRewatchViewersLabel(1)).toBe('1 viewer');
		expect(formatRewatchViewersLabel(3)).toBe('3 viewers rewatched');

		expect(formatRewatchedMeta(personalItem)).toBe('4 watches · 8h 0m');
		expect(formatRewatchedMeta(serverMultiItem)).toBe('3 viewers rewatched · 4 rewatches · 8h 0m');
		expect(formatRewatchedMeta(serverSingleItem)).toBe('1 viewer · 2 rewatches · 8h 0m');
		expect(formatRewatchedMeta(legacyItem)).toBe('3 plays · 6h 0m');
	});

	it('formats Peak Activity subtitle honestly without crowning a 1-watch movie', () => {
		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					topMoviesRankingMode: 'longest',
					topMovies: [{ ratingKey: 'm-1', title: 'Three Hour Epic', playCount: 1, completedPlayCount: 1, watchDurationSec: 10_800 }],
					topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 9, completedPlayCount: 9, watchDurationSec: 32_400 }]
				})
			)
		).toBe('Top show: Severance');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					topMoviesRankingMode: 'longest',
					topMovies: [{ ratingKey: 'm-1', title: 'Three Hour Epic', playCount: 1, completedPlayCount: 1, watchDurationSec: 10_800 }],
					topShows: []
				})
			)
		).toBe('Longest film: Three Hour Epic');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					topMoviesRankingMode: 'viewers',
					topMovies: [
						{ ratingKey: 'm-1', title: 'Dune', year: 2021, playCount: 4, completedPlayCount: 4, uniqueViewers: 4, watchDurationSec: 36_000 },
						{ ratingKey: 'm-2', title: 'Dune', year: 1984, playCount: 2, completedPlayCount: 2, uniqueViewers: 2, watchDurationSec: 16_000 }
					]
				})
			)
		).toBe('Top movie: Dune (2021)');
	});
});
