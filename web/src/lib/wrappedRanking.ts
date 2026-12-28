import type {
	AnalyticsMetricPreference,
	RewatchedMediaStatDto,
	TopMediaStatDto,
	TopTrackStatDto,
	WrappedStatsResponse
} from '$api/types';
import { formatDurationSec, zonedDateRangeBoundsMs } from '$lib/format/datetime';
import { formatCount, formatStatPercent } from '$lib/format/numbers';

export type TopMoviesRankingMode = 'viewers' | 'watches' | 'longest';

const WEEKDAY_PLURAL: Readonly<Record<string, string>> = {
	sun: 'Sundays',
	sunday: 'Sundays',
	mon: 'Mondays',
	monday: 'Mondays',
	tue: 'Tuesdays',
	tues: 'Tuesdays',
	tuesday: 'Tuesdays',
	wed: 'Wednesdays',
	wednesday: 'Wednesdays',
	thu: 'Thursdays',
	thur: 'Thursdays',
	thurs: 'Thursdays',
	thursday: 'Thursdays',
	fri: 'Fridays',
	friday: 'Fridays',
	sat: 'Saturdays',
	saturday: 'Saturdays'
};

function pad2(n: number): string {
	return String(n).padStart(2, '0');
}

function pluralizeWeekday(day: string): string {
	const trimmed = day.trim();
	const mapped = WEEKDAY_PLURAL[trimmed.toLowerCase()];
	if (mapped) return mapped;
	return trimmed.endsWith('s') ? trimmed : `${trimmed}s`;
}

export function resolveTopMoviesRankingMode(
	wrapped: Pick<WrappedStatsResponse, 'topMovies' | 'topMoviesRankingMode'> | null | undefined
): TopMoviesRankingMode {
	if (!wrapped) return 'watches';
	const explicit = wrapped.topMoviesRankingMode;
	if (explicit === 'viewers' || explicit === 'watches' || explicit === 'longest') {
		return explicit;
	}
	if (wrapped.topMovies.length === 0) {
		return 'watches';
	}
	if (wrapped.topMovies.some((movie) => (movie.uniqueViewers ?? 0) > 0)) {
		return 'viewers';
	}
	if (wrapped.topMovies.some((movie) => (movie.completedPlayCount ?? movie.playCount) > 1)) {
		return 'watches';
	}
	return 'longest';
}

export function buildDuplicateTitleSet(items: ReadonlyArray<{ title: string }>): Set<string> {
	const counts = new Map<string, number>();
	for (const item of items) {
		const key = item.title.trim().toLowerCase();
		if (!key) continue;
		counts.set(key, (counts.get(key) ?? 0) + 1);
	}
	const duplicates = new Set<string>();
	for (const [key, count] of counts) {
		if (count > 1) duplicates.add(key);
	}
	return duplicates;
}

export type ServerNameResolver = (serverId: string | null | undefined) => string | null | undefined;

export function formatMediaTitleWithYear(
	item: { title: string; year?: number | null; serverId?: string | null },
	duplicateTitles: ReadonlySet<string>,
	resolveServerName?: ServerNameResolver | null
): string {
	const key = item.title.trim().toLowerCase();
	if (!duplicateTitles.has(key)) {
		return item.title;
	}
	const qualifiers: string[] = [];
	if (item.year != null && item.year > 0) {
		qualifiers.push(String(item.year));
	}
	const serverName = resolveServerName?.(item.serverId)?.trim();
	if (serverName) {
		qualifiers.push(serverName);
	}
	return qualifiers.length > 0 ? `${item.title} (${qualifiers.join(' · ')})` : item.title;
}

export function topMoviesCardHeading(
	year: number | null | undefined,
	mode: TopMoviesRankingMode
): string {
	const base = mode === 'longest' ? 'Longest Films' : 'Top Movies';
	return year != null ? `${base} (${year})` : base;
}

export function topMoviesModeCaption(
	mode: TopMoviesRankingMode,
	options?: { concise?: boolean }
): string {
	if (mode === 'longest') return options?.concise ? 'By runtime' : 'No movies rewatched this year';
	if (mode === 'viewers') return 'By viewers';
	return 'By watches';
}

export function formatTopMovieMeta(movie: TopMediaStatDto, mode: TopMoviesRankingMode): string {
	const watches = movie.completedPlayCount ?? movie.playCount;
	const duration = formatDurationSec(movie.watchDurationSec);
	if (mode === 'longest') {
		return `${duration} · ${formatCount(watches, 'watch', 'watches')}`;
	}
	if (movie.uniqueViewers != null && movie.uniqueViewers > 0) {
		return `${formatCount(movie.uniqueViewers, 'viewer', 'viewers')} · ${formatCount(watches, 'watch', 'watches')} · ${duration}`;
	}
	return `${formatCount(watches, 'watch', 'watches')} · ${duration}`;
}

export function showsHaveViewerReach(shows: ReadonlyArray<TopMediaStatDto>): boolean {
	return shows.some((show) => (show.uniqueViewers ?? 0) > 0);
}

export function formatTopShowMeta(show: TopMediaStatDto): string {
	const plays = show.completedPlayCount ?? show.playCount;
	const duration = formatDurationSec(show.watchDurationSec);
	if (show.uniqueViewers != null && show.uniqueViewers > 0) {
		return `${formatCount(show.uniqueViewers, 'viewer', 'viewers')} · ${formatCount(plays, 'play', 'plays')} · ${duration}`;
	}
	return `${formatCount(plays, 'play', 'plays')} · ${duration}`;
}

export function rewatchBadgeCount(
	item: Pick<RewatchedMediaStatDto, 'playCount' | 'completedPlayCount'>
): number {
	return item.completedPlayCount ?? item.playCount;
}

export function formatRewatchViewersLabel(uniqueRewatchers: number | null | undefined): string | null {
	if (uniqueRewatchers == null || uniqueRewatchers <= 0) return null;
	return uniqueRewatchers === 1
		? '1 viewer'
		: `${uniqueRewatchers.toLocaleString()} viewers rewatched`;
}

export function formatRewatchedMeta(
	item: RewatchedMediaStatDto,
	options?: { omitBadgeCount?: boolean }
): string {
	const duration = formatDurationSec(item.watchDurationSec);
	const viewersLabel = formatRewatchViewersLabel(item.uniqueRewatchers);
	if (viewersLabel) {
		if (item.rewatchCount != null && item.rewatchCount > 0) {
			return `${viewersLabel} · ${formatCount(item.rewatchCount, 'rewatch', 'rewatches')} · ${duration}`;
		}
		return `${viewersLabel} · ${duration}`;
	}
	if (options?.omitBadgeCount) {
		return duration;
	}
	if (item.completedPlayCount != null) {
		return `${formatCount(item.completedPlayCount, 'watch', 'watches')} · ${duration}`;
	}
	return `${formatCount(item.playCount, 'play', 'plays')} · ${duration}`;
}

export function formatTopTrackTitle(track: Pick<TopTrackStatDto, 'title' | 'artist'>): string {
	const artist = track.artist?.trim();
	return artist ? `${artist} · ${track.title}` : track.title;
}

export function formatTopTrackMeta(
	track: TopTrackStatDto,
	metric: AnalyticsMetricPreference = 'plays',
	options?: { omitAlbum?: boolean; omitBadgeMetric?: boolean }
): string {
	const duration = formatDurationSec(track.listenDurationSec);
	const parts: string[] = [];
	const album = track.album?.trim();
	if (album && !options?.omitAlbum) {
		parts.push(album);
	}
	if (track.uniqueListeners != null && track.uniqueListeners > 0) {
		parts.push(formatCount(track.uniqueListeners, 'listener', 'listeners'));
	}
	if (metric === 'duration') {
		if (!options?.omitBadgeMetric) {
			parts.push(duration);
		}
		parts.push(formatCount(track.playCount, 'play', 'plays'));
	} else {
		if (!options?.omitBadgeMetric) {
			parts.push(formatCount(track.playCount, 'play', 'plays'));
		}
		parts.push(duration);
	}
	return parts.join(' · ');
}

export function formatTopTrackBadge(
	track: Pick<TopTrackStatDto, 'playCount' | 'listenDurationSec'>,
	metric: AnalyticsMetricPreference = 'plays'
): string {
	return metric === 'duration' ? formatDurationSec(track.listenDurationSec) : `${track.playCount}x`;
}

export function formatMusicRecapSummary(
	wrapped: Pick<WrappedStatsResponse, 'totalMusicPlays' | 'totalListenDurationSec' | 'uniqueTracksCount'>
): string | null {
	const plays = wrapped.totalMusicPlays ?? 0;
	const tracks = wrapped.uniqueTracksCount ?? 0;
	const durationSec = wrapped.totalListenDurationSec ?? 0;
	if (plays <= 0 && tracks <= 0) return null;
	const parts: string[] = [];
	if (tracks > 0) parts.push(formatCount(tracks, 'track', 'tracks'));
	if (plays > 0) parts.push(formatCount(plays, 'play', 'plays'));
	if (durationSec > 0) parts.push(`${formatDurationSec(durationSec)} listening`);
	return parts.join(' · ');
}

export function formatPeakActivitySubtitle(wrapped: WrappedStatsResponse): string {
	const parts: string[] = [];
	const peakMonthName = wrapped.peakMonth?.trim() || null;
	const months = wrapped.playsByMonth ?? [];
	const matchedMonth = peakMonthName
		? months.find((m) => m.monthName.trim().toLowerCase() === peakMonthName.toLowerCase())
		: null;
	const busiestMonth =
		matchedMonth && matchedMonth.playCount > 0
			? matchedMonth
			: months.reduce<(typeof months)[number] | null>(
					(best, item) => (item.playCount > (best?.playCount ?? 0) ? item : best),
					null
				);

	if (busiestMonth && busiestMonth.playCount > 0) {
		parts.push(
			`${formatCount(busiestMonth.playCount, 'play', 'plays')} in ${busiestMonth.monthName}`
		);
	} else if (peakMonthName) {
		parts.push(`Busiest in ${peakMonthName}`);
	}

	const peakDay = wrapped.peakDayOfWeek?.trim();
	if (peakDay) {
		parts.push(`${pluralizeWeekday(peakDay)} busiest`);
	}

	return parts.length > 0 ? parts.join(' · ') : `${wrapped.year} peak cadence`;
}

export function buildWrappedHistoryHref(options: {
	year: number;
	month?: number | null;
	timeZone?: string | null;
	userId?: string | null;
}): string {
	const { year, month, timeZone, userId } = options;
	let startDate: string;
	let endDate: string;
	if (month != null && Number.isInteger(month) && month >= 1 && month <= 12) {
		const lastDay = new Date(Date.UTC(year, month, 0)).getUTCDate();
		startDate = `${year}-${pad2(month)}-01`;
		endDate = `${year}-${pad2(month)}-${pad2(lastDay)}`;
	} else {
		startDate = `${year}-01-01`;
		endDate = `${year}-12-31`;
	}

	const bounds =
		zonedDateRangeBoundsMs(startDate, endDate, timeZone) ??
		zonedDateRangeBoundsMs(startDate, endDate, 'UTC');

	const params = new URLSearchParams();
	if (bounds) {
		params.set('from', new Date(bounds.fromMs).toISOString());
		params.set('to', new Date(bounds.toMs).toISOString());
	}
	const trimmedUserId = userId?.trim();
	if (trimmedUserId) {
		params.set('userId', trimmedUserId);
	}
	const query = params.toString();
	return query ? `/history?${query}` : '/history';
}

export function formatWrappedRecapSummary(
	wrapped: WrappedStatsResponse,
	options?: {
		subjectName?: string | null;
		isServerWide?: boolean;
		resolveServerName?: ServerNameResolver | null;
	}
): string {
	const subject = options?.subjectName?.trim();
	const header = subject
		? `${subject}’s ${wrapped.year} Year in Review (Miru)`
		: options?.isServerWide
			? `Server-wide ${wrapped.year} Year in Review (Miru)`
			: `${wrapped.year} Year in Review (Miru)`;

	const lines: string[] = [
		header,
		`${formatDurationSec(wrapped.totalWatchDurationSec)} · ${formatCount(wrapped.totalPlays, 'play', 'plays')} across ${formatCount(wrapped.activeDaysCount, 'active day', 'active days')}`,
		`${wrapped.longestBingeStreakDays}d streak · ${formatStatPercent(wrapped.averageCompletionPercent, 0)} avg completion (${wrapped.completedPlays.toLocaleString()} finished)`
	];

	const movieMode = resolveTopMoviesRankingMode(wrapped);
	const movieDuplicates = buildDuplicateTitleSet(wrapped.topMovies);
	const showDuplicates = buildDuplicateTitleSet(wrapped.topShows);
	const topMovie = wrapped.topMovies[0];
	const topShow = wrapped.topShows[0];
	const topTrack = wrapped.topTracks?.[0];

	if (topMovie?.title) {
		const label = movieMode === 'longest' ? 'Longest film' : 'Top movie';
		lines.push(
			`${label}: ${formatMediaTitleWithYear(topMovie, movieDuplicates, options?.resolveServerName)}`
		);
	}
	if (topShow?.title) {
		lines.push(
			`Top show: ${formatMediaTitleWithYear(topShow, showDuplicates, options?.resolveServerName)}`
		);
	}
	if (topTrack?.title) {
		lines.push(`Top track: ${formatTopTrackTitle(topTrack)}`);
	}

	const peakSubtitle = formatPeakActivitySubtitle(wrapped);
	if (peakSubtitle && peakSubtitle !== `${wrapped.year} peak cadence`) {
		lines.push(`Peak activity: ${peakSubtitle}`);
	}

	return lines.join('\n');
}

export function isMusicOnlyWrappedYear(
	wrapped: WrappedStatsResponse | null | undefined,
	musicEnabled: boolean
): boolean {
	return Boolean(
		musicEnabled &&
			wrapped &&
			wrapped.totalPlays > 0 &&
			(wrapped.totalMusicPlays ?? 0) === wrapped.totalPlays &&
			wrapped.uniqueMoviesCount === 0 &&
			wrapped.uniqueShowsCount === 0
	);
}

export function hasMixedMusicAndVideoWrapped(
	wrapped: WrappedStatsResponse | null | undefined,
	musicEnabled: boolean
): boolean {
	return Boolean(
		musicEnabled &&
			wrapped &&
			(wrapped.totalMusicPlays ?? 0) > 0 &&
			((wrapped.totalMusicPlays ?? 0) < wrapped.totalPlays ||
				wrapped.uniqueMoviesCount > 0 ||
				wrapped.uniqueShowsCount > 0)
	);
}

export function formatPeakActivityLabel(
	wrapped: Pick<WrappedStatsResponse, 'peakMonth' | 'peakDayOfWeek'> | null | undefined,
	fallback: string
): string {
	if (!wrapped) return fallback;
	const parts = [wrapped.peakMonth, wrapped.peakDayOfWeek].filter(
		(part): part is string => Boolean(part && part.trim())
	);
	return parts.length > 0 ? parts.join(' · ') : fallback;
}

export function formatWrappedMonthTick(
	value: number,
	metric: AnalyticsMetricPreference,
	maxValue?: number
): string {
	if (metric === 'duration') {
		if (value <= 0) return '0m';
		if (value >= 3600) {
			const hours = value / 3600;
			return hours < 10 && !Number.isInteger(Math.round(hours * 2) / 2)
				? `${Math.round(hours)}h`
				: `${Number.isInteger(hours) ? hours : hours.toFixed(hours < 10 ? 1 : 0)}h`;
		}
		return `${Math.max(1, Math.round(value / 60))}m`;
	}
	const rounded = Math.round(value);
	if (maxValue !== undefined && rounded > 0 && rounded === Math.round(maxValue)) {
		return formatCount(rounded, 'play', 'plays');
	}
	return String(rounded);
}

export function buildWrappedMonthBars(
	wrapped: Pick<WrappedStatsResponse, 'playsByMonth' | 'year'> | null | undefined,
	fallbackYear: number,
	metric: AnalyticsMetricPreference
): Array<{ id: string; label: string; value: number; tooltip: string; ariaLabel: string }> {
	const year = wrapped?.year ?? fallbackYear;
	return (wrapped?.playsByMonth ?? []).map((m) => ({
		id: String(m.month),
		label: m.monthName,
		value: metric === 'duration' ? m.watchDurationSec : m.playCount,
		tooltip: `${m.monthName} ${year}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`,
		ariaLabel: `${m.monthName} ${year}: ${formatCount(m.playCount, 'play', 'plays')}, ${formatDurationSec(m.watchDurationSec)}`
	}));
}
