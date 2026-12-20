import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
	WrappedHighlightsDto,
	WrappedPatternDto,
	WrappedPatternTheme,
	WrappedStandoutPickDto
} from '$api/types';
import {
	buildHighlightCards,
	buildHighlightsAndPatternsDeck,
	clearDismissedHighlightsWindowKey,
	formatArrivalDeltaHours,
	formatArrivalDeltaSec,
	formatNightOwlTime,
	formatPatternEyebrow,
	formatStandoutReason,
	getPatternThemeAccent,
	getSupportedTimeZones,
	HIGHLIGHTS_DISMISSED_STORAGE_KEY,
	readDismissedHighlightsWindowKey,
	resolveBrowserTimeZone,
	resolveEffectiveTimeZone,
	resolvePatternPosterSrc,
	resolvePersonalHighlightsScopeKey,
	writeDismissedHighlightsWindowKey
} from './wrappedHighlights';

function makeStandoutPick(
	overrides: Partial<WrappedStandoutPickDto> = {}
): WrappedStandoutPickDto {
	return {
		ratingKey: 'm-standout',
		title: 'Past Lives',
		year: 2023,
		thumbUrl: null,
		mediaAvailable: true,
		reasonCode: 'instant_watch',
		watchDurationSec: 6_360,
		arrivalDeltaHours: 3.1,
		pauseDurationSec: 45,
		sessionCount: 1,
		completionPercent: 98,
		...overrides
	};
}

describe('wrappedHighlights helpers', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('resolves browser IANA timezone safely and returns null when empty or throwing', () => {
		const dtfSpy = vi.spyOn(Intl, 'DateTimeFormat').mockReturnValue({
			resolvedOptions: () => ({ timeZone: 'America/New_York' })
		} as unknown as Intl.DateTimeFormat);
		expect(resolveBrowserTimeZone()).toBe('America/New_York');

		dtfSpy.mockReturnValue({
			resolvedOptions: () => ({ timeZone: '   ' })
		} as unknown as Intl.DateTimeFormat);
		expect(resolveBrowserTimeZone()).toBeNull();

		dtfSpy.mockReturnValue({
			resolvedOptions: () => ({ timeZone: undefined })
		} as unknown as Intl.DateTimeFormat);
		expect(resolveBrowserTimeZone()).toBeNull();

		dtfSpy.mockImplementation(() => {
			throw new Error('Intl unavailable');
		});
		expect(resolveBrowserTimeZone()).toBeNull();
	});

	it('prefers explicit profile timezone over browser timezone and builds supported timezone options safely', () => {
		vi.spyOn(Intl, 'DateTimeFormat').mockReturnValue({
			resolvedOptions: () => ({ timeZone: 'Europe/London' })
		} as unknown as Intl.DateTimeFormat);

		expect(resolveEffectiveTimeZone('Asia/Tokyo')).toBe('Asia/Tokyo');
		expect(resolveEffectiveTimeZone('  America/Chicago  ')).toBe('America/Chicago');
		expect(resolveEffectiveTimeZone(null)).toBe('Europe/London');
		expect(resolveEffectiveTimeZone('   ')).toBe('Europe/London');

		const zones = getSupportedTimeZones(['Europe/London', 'Etc/GMT+5']);
		expect(zones).toContain('UTC');
		expect(zones).toContain('Europe/London');
		expect(zones).toContain('Etc/GMT+5');
	});

	it('formats arrival deltas cleanly across seconds, minutes, hours, and days', () => {
		expect(formatArrivalDeltaSec(30)).toBe('under 1m');
		expect(formatArrivalDeltaSec(900)).toBe('15m');
		expect(formatArrivalDeltaSec(10_800)).toBe('3h');
		expect(formatArrivalDeltaSec(172_800)).toBe('2d');
		expect(formatArrivalDeltaHours(3.2)).toBe('3h');
	});

	it('formats factual Standout Pick reason chips for every reasonCode without fabricating rankings', () => {
		expect(
			formatStandoutReason(
				makeStandoutPick({ reasonCode: 'instant_watch', arrivalDeltaHours: 3.0, sessionCount: 1 })
			)
		).toBe('Watched 3h after arrival · single sitting');

		expect(
			formatStandoutReason(
				makeStandoutPick({ reasonCode: 'instant_watch', arrivalDeltaHours: 5.0, sessionCount: 2 })
			)
		).toBe('Watched 5h after arrival');

		expect(
			formatStandoutReason(
				makeStandoutPick({ reasonCode: 'instant_watch', arrivalDeltaHours: null, sessionCount: 1 })
			)
		).toBe('Watched right after arrival · single sitting');

		expect(
			formatStandoutReason(makeStandoutPick({ reasonCode: 'scene_replay' }))
		).toBe('Watched + replayed favorite scenes');

		expect(
			formatStandoutReason(
				makeStandoutPick({ reasonCode: 'unbroken_watch', watchDurationSec: 10_800, sessionCount: 1 })
			)
		).toBe('Single sitting · 3h 0m');

		expect(
			formatStandoutReason(
				makeStandoutPick({ reasonCode: 'unbroken_watch', watchDurationSec: 7_200, sessionCount: 2 })
			)
		).toBe('Unbroken watch · 2h 0m');
	});

	it('formats Night Owl HH:mm local finish times in 12h and 24h formats', () => {
		expect(formatNightOwlTime('02:14', '12h')).toBe('2:14 AM');
		expect(formatNightOwlTime('00:05', '12h')).toBe('12:05 AM');
		expect(formatNightOwlTime('23:45', '12h')).toBe('11:45 PM');
		expect(formatNightOwlTime('02:14', '24h')).toBe('02:14');
		expect(formatNightOwlTime('invalid', '12h')).toBe('invalid');
	});

	it('builds only populated highlight cards in canonical order and returns empty for null/empty highlights', () => {
		expect(buildHighlightCards(null)).toEqual([]);
		expect(buildHighlightCards(undefined)).toEqual([]);
		expect(buildHighlightCards({})).toEqual([]);

		const full: WrappedHighlightsDto = {
			standoutPick: makeStandoutPick(),
			instantWatch: {
				ratingKey: 'm-iw',
				title: 'Dune: Part Two',
				year: 2024,
				mediaAvailable: true,
				arrivalDeltaSec: 10_800,
				addedAtMs: 1_710_000_000_000,
				startedAtMs: 1_710_010_800_000
			},
			longestUnbroken: {
				ratingKey: 'm-lu',
				title: 'Oppenheimer',
				year: 2023,
				mediaAvailable: true,
				durationSec: 10_800,
				watchDurationSec: 10_800,
				pauseDurationSec: 0,
				completionPercent: 100
			},
			movieMarathon: {
				movieCount: 3,
				windowStartMs: Date.UTC(2026, 10, 14, 12, 0, 0),
				windowEndMs: Date.UTC(2026, 10, 15, 10, 0, 0),
				totalWatchDurationSec: 21_600,
				titles: ['Alien', 'Aliens', 'Prometheus', 'Covenant']
			},
			favoriteDecade: {
				decade: 1990,
				label: '1990s',
				movieCount: 11,
				totalDatedMovies: 24,
				oldestYear: 1968,
				newestYear: 2026
			},
			nightOwl: {
				ratingKey: 'm-no',
				title: 'Blade Runner',
				year: 1982,
				mediaAvailable: false,
				stoppedAtMs: Date.UTC(2026, 10, 20, 2, 14, 0),
				localTime: '02:14',
				timeZone: 'America/New_York'
			}
		};

		const cards = buildHighlightCards(full, { timeFormat: '12h' });
		expect(cards.map((c) => c.kind)).toEqual([
			'instantWatch',
			'longestUnbroken',
			'movieMarathon',
			'favoriteDecade',
			'nightOwl'
		]);
		expect(cards[0]).toMatchObject({
			label: 'Most Anticipated',
			title: 'Dune: Part Two',
			metric: 'Watched 3h after arrival',
			media: { ratingKey: 'm-iw', title: 'Dune: Part Two', mediaAvailable: true }
		});
		expect(cards[1]).toMatchObject({
			label: 'Longest Unbroken',
			title: 'Oppenheimer',
			metric: '3h 0m · single sitting',
			media: { ratingKey: 'm-lu', title: 'Oppenheimer', mediaAvailable: true }
		});
		expect(cards[2]).toMatchObject({
			label: 'Movie Marathon',
			title: '3 movies in 24h',
			secondary: 'Alien, Aliens, Prometheus +1'
		});
		expect(cards[2].media).toBeUndefined();
		expect(cards[3]).toMatchObject({
			label: 'Favorite Era',
			title: '1990s',
			metric: '11 films · 1968–2026'
		});
		expect(cards[3].media).toBeUndefined();
		expect(cards[4]).toMatchObject({
			label: 'Night Owl Feature',
			title: 'Blade Runner',
			metric: 'Finished at 2:14 AM',
			media: { ratingKey: 'm-no', title: 'Blade Runner', mediaAvailable: false }
		});

		// Partial highlights: only populated cards returned
		const sparse = buildHighlightCards({
			favoriteDecade: {
				decade: 2020,
				label: '2020s',
				movieCount: 5,
				totalDatedMovies: 5,
				oldestYear: 2024,
				newestYear: 2024
			},
			nightOwl: full.nightOwl
		}, { timeFormat: '24h' });
		expect(sparse.map((c) => c.kind)).toEqual(['favoriteDecade', 'nightOwl']);
		expect(sparse[0].metric).toBe('5 films · 2024');
		expect(sparse[1].metric).toBe('Finished at 02:14');
	});

	it('maps all 8 seasonal/occasion themes and unthemed patterns to DESIGN.md-compliant accents', () => {
		const themes: WrappedPatternTheme[] = [
			'festive',
			'halloween',
			'valentines',
			'new_year',
			'spring',
			'summer',
			'autumn',
			'winter'
		];

		for (const theme of themes) {
			const accent = getPatternThemeAccent(theme);
			expect(accent.theme).toBe(theme);
			expect(accent.borderClass).toContain('border-');
			expect(accent.iconWrapClass).toContain('bg-');
			expect(accent.metricClass).toContain('text-');
			// Status and operational warning/danger colors are sacred and must never be used for decorative seasonal themes
			expect(accent.borderClass).not.toMatch(/direct-play|direct-stream|transcode|warning|danger/);
			expect(accent.iconWrapClass).not.toMatch(/direct-play|direct-stream|transcode|warning|danger/);
			expect(accent.metricClass).not.toMatch(/direct-play|direct-stream|transcode|warning|danger/);
		}

		expect(getPatternThemeAccent(null)).toEqual({
			theme: null,
			borderClass: 'border-border',
			iconWrapClass: 'bg-elevated text-fg-secondary',
			metricClass: 'text-accent-hi'
		});
		expect(getPatternThemeAccent(undefined)).toEqual(getPatternThemeAccent(null));
	});

	it('builds the unified Highlights & Patterns deck from patterns, omits when empty, and falls back to legacy highlights only when patterns is absent', () => {
		expect(buildHighlightsAndPatternsDeck(null)).toEqual([]);
		expect(buildHighlightsAndPatternsDeck(undefined)).toEqual([]);

		const patterns: WrappedPatternDto[] = [
			{
				id: 'seasonal:holiday_cozy_week',
				kind: 'holiday_cozy_week',
				family: 'seasonal',
				theme: 'festive',
				surpriseScore: 0.91,
				headline: 'Holiday Cozy Week',
				subtitle: 'You logged 18 hours between Dec 23 and Jan 1',
				metricLabel: '18 hrs',
				mediaRef: null
			},
			{
				id: 'multi_year:long_time_no_see:m-1',
				kind: 'long_time_no_see',
				family: 'multi_year',
				theme: null,
				surpriseScore: 0.85,
				headline: 'Long Time No See: Spirited Away',
				subtitle: 'Returned to Spirited Away after last finishing it in 2022',
				metricLabel: '4 years later',
				mediaRef: {
					serverId: 'srv-plex',
					ratingKey: 'm-1',
					mediaType: 'movie',
					title: 'Spirited Away',
					year: 2001,
					mediaAvailable: true
				}
			}
		];

		const deckFromPatterns = buildHighlightsAndPatternsDeck({
			patterns,
			highlights: {
				favoriteDecade: {
					decade: 1990,
					label: '1990s',
					movieCount: 11,
					totalDatedMovies: 20,
					oldestYear: 1968,
					newestYear: 2026
				}
			}
		});
		expect(deckFromPatterns).toHaveLength(2);
		expect(deckFromPatterns[0]).toMatchObject({
			id: 'seasonal:holiday_cozy_week',
			headline: 'Holiday Cozy Week',
			metricLabel: '18 hrs',
			theme: 'festive',
			mediaRef: null
		});
		expect(deckFromPatterns[1]).toMatchObject({
			id: 'multi_year:long_time_no_see:m-1',
			headline: 'Long Time No See: Spirited Away',
			theme: null,
			mediaRef: {
				serverId: 'srv-plex',
				ratingKey: 'm-1',
				mediaType: 'movie',
				title: 'Spirited Away',
				year: 2001,
				mediaAvailable: true
			}
		});

		// Explicit empty patterns array omits the deck cleanly (no legacy fallback)
		expect(
			buildHighlightsAndPatternsDeck({
				patterns: [],
				highlights: {
					favoriteDecade: {
						decade: 1990,
						label: '1990s',
						movieCount: 11,
						totalDatedMovies: 20,
						oldestYear: 1968,
						newestYear: 2026
					}
				}
			})
		).toEqual([]);

		// Absent patterns (null/undefined) falls back gracefully to legacy highlights cards
		const fallbackDeck = buildHighlightsAndPatternsDeck({
			patterns: null,
			highlights: {
				favoriteDecade: {
					decade: 1990,
					label: '1990s',
					movieCount: 11,
					totalDatedMovies: 20,
					oldestYear: 1968,
					newestYear: 2026
				}
			}
		});
		expect(fallbackDeck).toEqual([
			{
				id: 'legacy:favoriteDecade',
				kind: 'favoriteDecade',
				eyebrow: 'Favorite Era',
				headline: '1990s',
				subtitle: '',
				metricLabel: '11 films · 1968–2026',
				theme: null,
				family: null,
				mediaRef: null
			}
		]);
	});

	it('resolves eyebrows, poster proxy URLs, personal highlights scope keys, and per-window dismiss storage', () => {
		expect(formatPatternEyebrow('Milestone', 'all_time_milestone')).toBe('Milestone');
		expect(formatPatternEyebrow(null, 'director_obsession')).toBe('Director Spotlight');
		expect(formatPatternEyebrow(null, 'timely_festive_cozy_week')).toBe('Festive Season');
		expect(formatPatternEyebrow(null, 'timely_festive_away_from_home')).toBe('On the Road');
		expect(formatPatternEyebrow('  ', 'timely_custom_event')).toBe('custom event');
		expect(formatPatternEyebrow(null, null)).toBe('Highlight');

		expect(resolvePatternPosterSrc(null)).toBeNull();
		expect(resolvePatternPosterSrc({ ratingKey: '101', thumbUrl: '/api/v1/media/101/thumb' })).toBe(
			'/api/v1/media/101/thumb'
		);
		expect(
			resolvePatternPosterSrc({ ratingKey: '101', thumbPath: '/library/metadata/101/thumb/123' })
		).toBe('/api/v1/media/101/thumb');
		expect(resolvePatternPosterSrc({ ratingKey: '101', thumbPath: '/api/v1/media/101/thumb?v=2' })).toBe(
			'/api/v1/media/101/thumb?v=2'
		);
		expect(resolvePatternPosterSrc({ ratingKey: '101', thumbUrl: 'https://evil.example/x.jpg' })).toBeNull();

		expect(
			resolvePersonalHighlightsScopeKey({
				authMode: 'none',
				authenticated: false,
				isUnlinkedUser: false,
				principal: null
			})
		).toBeNull();
		expect(
			resolvePersonalHighlightsScopeKey({
				authMode: 'local',
				authenticated: true,
				isUnlinkedUser: true,
				principal: { accountId: 'acc-1', linkedMediaUserIds: [] }
			})
		).toBeNull();
		expect(
			resolvePersonalHighlightsScopeKey({
				authMode: 'local',
				authenticated: true,
				isUnlinkedUser: false,
				principal: { accountId: 'acc-1', linkedMediaUserIds: ['u-1'] }
			})
		).toBe('acc-1');

		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		expect(readDismissedHighlightsWindowKey()).toBeNull();
		writeDismissedHighlightsWindowKey('2026-04:evergreen');
		expect(readDismissedHighlightsWindowKey()).toBe('2026-04:evergreen');
		clearDismissedHighlightsWindowKey();
		expect(readDismissedHighlightsWindowKey()).toBeNull();
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
	});
});
