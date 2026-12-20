import { describe, expect, it } from 'vitest';
import type { WrappedStatsResponse } from '$api/types';
import {
	buildDuplicateTitleSet,
	buildWrappedHistoryHref,
	formatMediaTitleWithYear,
	formatMusicRecapSummary,
	formatPeakActivitySubtitle,
	formatRewatchedMeta,
	formatRewatchViewersLabel,
	formatTopMovieMeta,
	formatTopShowMeta,
	formatTopTrackBadge,
	formatTopTrackMeta,
	formatTopTrackTitle,
	formatWrappedRecapSummary,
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
		uniqueTracksCount: 0,
		totalMusicPlays: 0,
		totalListenDurationSec: 0,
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

	it('includes server name in duplicate-title disambiguation when a multi-server resolver is provided', () => {
		const resolver = (id: string | null | undefined) =>
			id === 'srv-plex' ? 'Home Plex' : id === 'srv-jf' ? 'Studio Jellyfin' : null;
		const items = [
			{ title: 'Dune', year: 2021, serverId: 'srv-plex' },
			{ title: 'Dune', year: 2021, serverId: 'srv-jf' },
			{ title: 'Severance', year: null, serverId: 'srv-plex' },
			{ title: 'Severance', year: null, serverId: 'srv-jf' },
			{ title: 'Arrival', year: 2016, serverId: 'srv-plex' }
		];
		const duplicates = buildDuplicateTitleSet(items);
		expect(formatMediaTitleWithYear(items[0], duplicates, resolver)).toBe('Dune (2021 · Home Plex)');
		expect(formatMediaTitleWithYear(items[1], duplicates, resolver)).toBe('Dune (2021 · Studio Jellyfin)');
		expect(formatMediaTitleWithYear(items[2], duplicates, resolver)).toBe('Severance (Home Plex)');
		expect(formatMediaTitleWithYear(items[3], duplicates, resolver)).toBe('Severance (Studio Jellyfin)');
		expect(formatMediaTitleWithYear(items[4], duplicates, resolver)).toBe('Arrival');
	});

	it('formats movie headings, captions, and row metadata per ranking mode', () => {
		expect(topMoviesCardHeading(2026, 'longest')).toBe('Longest Films (2026)');
		expect(topMoviesCardHeading(2026, 'viewers')).toBe('Top Movies (2026)');
		expect(topMoviesCardHeading(2026, 'watches')).toBe('Top Movies (2026)');
		expect(topMoviesCardHeading(null, 'longest')).toBe('Longest Films');
		expect(topMoviesCardHeading(null, 'viewers')).toBe('Top Movies');
		expect(topMoviesCardHeading(null, 'watches')).toBe('Top Movies');

		expect(topMoviesModeCaption('longest')).toBe('No movies rewatched this year');
		expect(topMoviesModeCaption('longest', { concise: true })).toBe('By runtime');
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
		expect(formatRewatchedMeta(personalItem, { omitBadgeCount: true })).toBe('8h 0m');
		expect(formatRewatchedMeta(serverMultiItem)).toBe('3 viewers rewatched · 4 rewatches · 8h 0m');
		expect(formatRewatchedMeta(serverMultiItem, { omitBadgeCount: true })).toBe(
			'3 viewers rewatched · 4 rewatches · 8h 0m'
		);
		expect(formatRewatchedMeta(serverSingleItem)).toBe('1 viewer · 2 rewatches · 8h 0m');
		expect(formatRewatchedMeta(legacyItem)).toBe('3 plays · 6h 0m');
		expect(formatRewatchedMeta(legacyItem, { omitBadgeCount: true })).toBe('6h 0m');
	});

	it('formats Peak Activity subtitle around monthly and weekday cadence without unrelated top titles (F11, F16)', () => {
		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					peakMonth: 'Oct',
					peakDayOfWeek: 'Sun',
					playsByMonth: [
						{ month: 9, monthName: 'Sep', playCount: 24, watchDurationSec: 30_000 },
						{ month: 10, monthName: 'Oct', playCount: 68, watchDurationSec: 90_000 }
					],
					topMovies: [{ ratingKey: 'm-1', title: 'Dune', playCount: 5, watchDurationSec: 36_000 }]
				})
			)
		).toBe('68 plays in Oct · Sundays busiest');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					peakMonth: 'Nov',
					peakDayOfWeek: 'Saturday',
					playsByMonth: [{ month: 11, monthName: 'Nov', playCount: 1, watchDurationSec: 3_600 }]
				})
			)
		).toBe('1 play in Nov · Saturdays busiest');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					peakMonth: 'Dec',
					peakDayOfWeek: null,
					playsByMonth: []
				})
			)
		).toBe('Busiest in Dec');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					peakMonth: null,
					peakDayOfWeek: 'Fri',
					playsByMonth: []
				})
			)
		).toBe('Fridays busiest');

		expect(
			formatPeakActivitySubtitle(
				baseWrapped({
					peakMonth: null,
					peakDayOfWeek: null,
					playsByMonth: []
				})
			)
		).toBe('2026 peak cadence');
	});

	it('formats music track titles, listener/play metadata, deduplicated badge metadata, and recap summaries', () => {
		expect(
			formatTopTrackTitle({
				title: 'Feather',
				artist: 'Nujabes'
			})
		).toBe('Nujabes · Feather');
		expect(
			formatTopTrackTitle({
				title: 'Ambient Loop',
				artist: null
			})
		).toBe('Ambient Loop');

		expect(
			formatTopTrackMeta({
				ratingKey: 't-1',
				title: 'Feather',
				artist: 'Nujabes',
				album: 'Modal Soul',
				playCount: 7,
				listenDurationSec: 1_260,
				uniqueListeners: 2
			})
		).toBe('Modal Soul · 2 listeners · 7 plays · 21m');

		expect(
			formatTopTrackMeta(
				{
					ratingKey: 't-1',
					title: 'Feather',
					artist: 'Nujabes',
					album: 'Modal Soul',
					playCount: 7,
					listenDurationSec: 1_260,
					uniqueListeners: 2
				},
				'plays',
				{ omitAlbum: true, omitBadgeMetric: true }
			)
		).toBe('2 listeners · 21m');

		expect(
			formatTopTrackMeta(
				{
					ratingKey: 't-1',
					title: 'Feather',
					artist: 'Nujabes',
					album: 'Modal Soul',
					playCount: 7,
					listenDurationSec: 1_260,
					uniqueListeners: 2
				},
				'duration',
				{ omitAlbum: true, omitBadgeMetric: true }
			)
		).toBe('2 listeners · 7 plays');

		expect(
			formatTopTrackMeta(
				{
					ratingKey: 't-1',
					title: 'Feather',
					artist: 'Nujabes',
					album: 'Modal Soul',
					playCount: 7,
					listenDurationSec: 1_260,
					uniqueListeners: 2
				},
				'duration'
			)
		).toBe('Modal Soul · 2 listeners · 21m · 7 plays');

		expect(formatTopTrackBadge({ playCount: 7, listenDurationSec: 1_260 }, 'plays')).toBe('7x');
		expect(formatTopTrackBadge({ playCount: 7, listenDurationSec: 1_260 }, 'duration')).toBe('21m');

		expect(
			formatTopTrackMeta({
				ratingKey: 't-1',
				title: 'Feather',
				playCount: 1,
				listenDurationSec: 180,
				uniqueListeners: null
			})
		).toBe('1 play · 3m');

		expect(formatMusicRecapSummary(baseWrapped({ totalMusicPlays: 8, uniqueTracksCount: 2, totalListenDurationSec: 2_660 }))).toBe(
			'2 tracks · 8 plays · 44m 20s listening'
		);
		expect(formatMusicRecapSummary(baseWrapped({ totalMusicPlays: 0, uniqueTracksCount: 0, totalListenDurationSec: 0 }))).toBeNull();
	});

	it('builds timezone-aware History drill-down URLs for a month or full year with optional userId (F12, F26)', () => {
		const monthHref = buildWrappedHistoryHref({
			year: 2026,
			month: 2,
			timeZone: 'UTC',
			userId: 'u-bob'
		});
		const monthUrl = new URL(monthHref, 'http://localhost');
		expect(monthUrl.pathname).toBe('/history');
		expect(monthUrl.searchParams.get('from')).toBe('2026-02-01T00:00:00.000Z');
		expect(monthUrl.searchParams.get('to')).toBe('2026-02-28T23:59:59.999Z');
		expect(monthUrl.searchParams.get('userId')).toBe('u-bob');

		const leapMonthHref = buildWrappedHistoryHref({
			year: 2024,
			month: 2,
			timeZone: 'UTC'
		});
		const leapUrl = new URL(leapMonthHref, 'http://localhost');
		expect(leapUrl.searchParams.get('from')).toBe('2024-02-01T00:00:00.000Z');
		expect(leapUrl.searchParams.get('to')).toBe('2024-02-29T23:59:59.999Z');
		expect(leapUrl.searchParams.has('userId')).toBe(false);

		const yearHref = buildWrappedHistoryHref({
			year: 2026,
			timeZone: 'UTC'
		});
		const yearUrl = new URL(yearHref, 'http://localhost');
		expect(yearUrl.pathname).toBe('/history');
		expect(yearUrl.searchParams.get('from')).toBe('2026-01-01T00:00:00.000Z');
		expect(yearUrl.searchParams.get('to')).toBe('2026-12-31T23:59:59.999Z');
		expect(yearUrl.searchParams.has('userId')).toBe(false);
	});

	it('formats plain-text Year in Review recap summaries for clipboard copying (F26)', () => {
		const summary = formatWrappedRecapSummary(
			baseWrapped({
				year: 2026,
				totalPlays: 42,
				totalWatchDurationSec: 90_000,
				completedPlays: 38,
				averageCompletionPercent: 91,
				longestBingeStreakDays: 14,
				activeDaysCount: 28,
				peakMonth: 'Oct',
				peakDayOfWeek: 'Sun',
				playsByMonth: [{ month: 10, monthName: 'Oct', playCount: 15, watchDurationSec: 30_000 }],
				topMoviesRankingMode: 'watches',
				topMovies: [{ ratingKey: 'm-1', title: 'Spirited Away', playCount: 3, watchDurationSec: 21_600 }],
				topShows: [{ ratingKey: 's-1', title: 'Severance', playCount: 12, watchDurationSec: 43_200 }]
			}),
			{ subjectName: 'Alice' }
		);
		expect(summary).toContain('Alice’s 2026 Year in Review (Miru)');
		expect(summary).toContain('25h 0m · 42 plays across 28 active days');
		expect(summary).toContain('14d streak · 91% avg completion (38 finished)');
		expect(summary).toContain('Top movie: Spirited Away');
		expect(summary).toContain('Top show: Severance');
		expect(summary).toContain('Peak activity: 15 plays in Oct · Sundays busiest');

		const serverSummary = formatWrappedRecapSummary(baseWrapped({ year: 2025 }), { isServerWide: true });
		expect(serverSummary).toContain('Server-wide 2025 Year in Review (Miru)');
	});
});
