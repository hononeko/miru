import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { WrappedStatsResponse } from '$api/types';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import WrappedSection from './WrappedSection.svelte';

function makeWrapped(overrides: Partial<WrappedStatsResponse> = {}): WrappedStatsResponse {
	return {
		year: 2026,
		timeZone: 'UTC',
		totalPlays: 18,
		totalWatchDurationSec: 64_800,
		completedPlays: 16,
		averageCompletionPercent: 93,
		longestBingeStreakDays: 4,
		activeDaysCount: 10,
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
		vi.useRealTimers();
		capabilitiesStore.reset();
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

	it('renders compact Standout Pick and unified Highlights & Patterns preview in the card and summary sheet, and opens MediaDetailsModal on click', async () => {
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
				}
			},
			patterns: [
				{
					id: 'seasonal:halloween_binge',
					kind: 'halloween_week_binge',
					family: 'seasonal',
					theme: 'halloween',
					surpriseScore: 0.92,
					headline: 'Halloween Week Binge',
					subtitle: 'Watched 5 horror classics in late October',
					metricLabel: '5 films',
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
					surpriseScore: 0.88,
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
				},
				{
					id: 'seasonal:holiday_cozy',
					kind: 'holiday_cozy_week',
					family: 'seasonal',
					theme: 'festive',
					surpriseScore: 0.81,
					headline: 'Holiday Cozy Week',
					subtitle: 'You logged 16 hours between Dec 23 and Jan 1',
					metricLabel: '16 hrs',
					mediaRef: null
				},
				{
					id: 'habits:weekend_viewer',
					kind: 'weekend_viewer',
					family: 'habits',
					theme: null,
					surpriseScore: 0.72,
					headline: 'Weekend Matinee Fan',
					subtitle: 'Most of your watch time landed on Saturday afternoons',
					metricLabel: '64% weekend',
					mediaRef: null
				}
			]
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		expect(screen.getByText('Standout Pick')).toBeTruthy();
		expect(screen.getByText('Watched + replayed favorite scenes')).toBeTruthy();
		expect(screen.getByText('Past Lives (2023)')).toBeTruthy();
		// Compact card previews the top 3 patterns (4th appears in the summary sheet)
		expect(screen.getByText('Halloween Week Binge')).toBeTruthy();
		expect(screen.getByText('Slow Burn: Severance')).toBeTruthy();
		expect(screen.getByText('Holiday Cozy Week')).toBeTruthy();
		expect(screen.queryByText('Weekend Matinee Fan')).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: /Past Lives/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'm-standout',
			expect.objectContaining({ title: 'Past Lives', mediaAvailable: true })
		);

		const showPatternBtn = screen.getByRole('button', { name: /Slow Burn: Severance/ });
		await fireEvent.click(showPatternBtn);
		expect(openSpy).toHaveBeenCalledWith(
			's-1',
			expect.objectContaining({
				preferSeries: true,
				serverId: 'srv-jf',
				title: 'Severance',
				mediaAvailable: true
			})
		);

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.getByRole('heading', { name: 'Highlights & Patterns (2026)' })).toBeTruthy();
		expect(screen.getByText('Weekend Matinee Fan')).toBeTruthy();
	});

	it('falls back gracefully to legacy highlights when patterns is absent', async () => {
		const wrapped = makeWrapped({
			topMoviesRankingMode: 'longest',
			highlights: {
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
			analyticsMetric: 'plays'
		});

		expect(screen.getByText('1990s')).toBeTruthy();
		expect(screen.getByText('Favorite Era')).toBeTruthy();
	});

	it('titles the section Highlights outside Dec 1–Jan 7, Year in Review during Dec 1–Jan 7, and renders eyebrows + mini-posters', () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 6, 15)); // Jul 15 (off-season)

		const wrapped = makeWrapped({
			patterns: [
				{
					id: 'habits:director',
					kind: 'director_obsession',
					family: 'habits',
					theme: null,
					eyebrow: 'Director Spotlight',
					surpriseScore: 0.9,
					headline: 'Denis Villeneuve Run',
					subtitle: 'Watched 4 films directed by Denis Villeneuve',
					metricLabel: '4 films',
					mediaRef: {
						serverId: 'srv-plex',
						ratingKey: 'm-dune',
						mediaType: 'movie',
						title: 'Dune',
						year: 2021,
						thumbPath: '/library/metadata/m-dune/thumb/1',
						mediaAvailable: true
					}
				}
			]
		});

		const { container } = render(WrappedSection, {
			wrapped,
			year: 2025,
			years: [2025, 2024],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		expect(screen.getByRole('heading', { name: 'Highlights' })).toBeTruthy();
		expect(screen.getByText('Director Spotlight')).toBeTruthy();
		expect(container.querySelector('img[src="/api/v1/media/m-dune/thumb?serverId=srv-plex&w=160"]')).toBeTruthy();

		cleanup();
		vi.setSystemTime(new Date(2026, 11, 15)); // Dec 15 (Year in Review season)
		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});
		expect(screen.getByRole('heading', { name: 'Year in Review' })).toBeTruthy();
	});

	it('renders Top Track tile for music-only years and a separate Most Played Music section in the summary sheet', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const wrapped = makeWrapped({
			totalPlays: 11,
			uniqueMoviesCount: 0,
			uniqueShowsCount: 0,
			topMovies: [],
			topShows: [],
			mostRewatched: [],
			uniqueTracksCount: 3,
			totalMusicPlays: 11,
			totalListenDurationSec: 2_400,
			topTracks: [
				{
					ratingKey: 'trk-1',
					title: 'Feather',
					album: 'Modal Soul',
					artist: 'Nujabes',
					playCount: 7,
					listenDurationSec: 1_260,
					uniqueListeners: 2
				}
			]
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		expect(screen.getByText('2026 Listening Time')).toBeTruthy();
		expect(screen.getByText('Streak & Completion')).toBeTruthy();
		expect(screen.getByText('Top Track')).toBeTruthy();
		expect(screen.getByText('Feather')).toBeTruthy();
		expect(screen.getByText('Nujabes')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.getByRole('heading', { name: 'Most Played Music (2026)' })).toBeTruthy();
		expect(screen.getByText('3 tracks · 11 plays · 40m listening')).toBeTruthy();
		expect(screen.getByText('Modal Soul · 2 listeners · 7 plays · 21m')).toBeTruthy();

		// Music + Live TV plays (totalPlays > totalMusicPlays, 0 movies/shows) must use Play Time instead of Listening Time
		cleanup();
		render(WrappedSection, {
			wrapped: { ...wrapped, totalPlays: 14 },
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'duration'
		});
		expect(screen.getByText('2026 Play Time')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.getByText('Modal Soul · 2 listeners · 21m · 7 plays')).toBeTruthy();
	});

	it('hides music recap tiles and Most Played Music summary section when music feature is disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: false };
		const wrapped = makeWrapped({
			totalPlays: 11,
			uniqueMoviesCount: 0,
			uniqueShowsCount: 0,
			topMovies: [],
			topShows: [],
			mostRewatched: [],
			uniqueTracksCount: 3,
			totalMusicPlays: 11,
			totalListenDurationSec: 2_400,
			topTracks: [
				{
					ratingKey: 'trk-1',
					title: 'Feather',
					album: 'Modal Soul',
					artist: 'Nujabes',
					playCount: 7,
					listenDurationSec: 1_260,
					uniqueListeners: 2
				}
			]
		});

		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		expect(screen.queryByText('2026 Listening Time')).toBeNull();
		expect(screen.queryByText('Top Track')).toBeNull();
		expect(screen.getByText('2026 Watch Time')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.queryByRole('heading', { name: 'Most Played Music (2026)' })).toBeNull();
	});

	it('renders summary card skeletons with status semantics while loading', () => {
		const { container } = render(WrappedSection, {
			wrapped: null,
			year: 2026,
			years: [2026, 2025],
			loading: true,
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays'
		});

		const status = screen.getByRole('status');
		expect(status.getAttribute('aria-busy')).toBe('true');
		expect(container.querySelectorAll('[data-skeleton]').length).toBeGreaterThan(0);
	});

	it('displays an explicit All servers tag and scope note when the parent page is filtered by server', async () => {
		const wrapped = makeWrapped();
		render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026, 2025],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays',
			serverFilterActive: true,
			filteredServerName: 'Studio Jellyfin'
		});

		const tag = screen.getByText('All servers').closest('[data-badge="tag"]');
		expect(tag).toBeTruthy();
		expect(
			screen.getByText('Combined across all servers for 2026 (not filtered to Studio Jellyfin)')
		).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Open Summary/ }));
		expect(screen.getByText(/Combined across all servers — annual playback summary/)).toBeTruthy();
	});

	it('passes Open Summary trigger as anchorEl from sheet, renders Retry on error, and uses text-sm on topMediaTile (F21, F24, F27)', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onretry = vi.fn();
		const wrapped = makeWrapped({
			topMoviesRankingMode: 'viewers',
			topMovies: [
				{ ratingKey: 'm-1', title: 'Dune', playCount: 4, completedPlayCount: 3, uniqueViewers: 1, watchDurationSec: 20_000 }
			]
		});

		const { rerender } = render(WrappedSection, {
			wrapped,
			year: 2026,
			years: [2026],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays',
			onretry
		});

		// topMediaTile primary value aligned to text-sm (F27)
		const topTileValue = screen.getByText('Dune');
		expect(topTileValue.className).toContain('text-sm');

		const openSummaryBtn = screen.getByRole('button', { name: /Open Summary/ });
		await fireEvent.click(openSummaryBtn);
		await fireEvent.click(screen.getByRole('button', { name: /1\. Dune/ }));

		expect(openSpy).toHaveBeenCalledWith(
			'm-1',
			expect.objectContaining({
				anchorEl: openSummaryBtn
			})
		);

		// Error banner renders Retry wired to onretry (F24)
		await rerender({
			wrapped: null,
			error: 'Timeout loading highlights',
			year: 2026,
			years: [2026],
			onyearchange: vi.fn(),
			subjectName: 'Alice',
			analyticsMetric: 'plays',
			onretry
		});
		const alert = screen.getByRole('alert');
		expect(alert.textContent).toContain('Timeout loading highlights');
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		expect(onretry).toHaveBeenCalledTimes(1);
	});
});
