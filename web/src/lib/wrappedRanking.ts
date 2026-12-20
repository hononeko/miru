import type {
	AnalyticsMetricPreference,
	RewatchedMediaStatDto,
	TopMediaStatDto,
	TopTrackStatDto,
	WrappedStatsResponse
} from '$api/types';
import { formatCount, formatDurationSec } from '$lib/utils';

export type TopMoviesRankingMode = 'viewers' | 'watches' | 'longest';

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

export function topMoviesCardHeading(year: number, mode: TopMoviesRankingMode): string {
	return mode === 'longest' ? `Longest Films (${year})` : `Top Movies (${year})`;
}

export function topMoviesModeCaption(mode: TopMoviesRankingMode): string {
	if (mode === 'longest') return 'No movies rewatched this year';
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

export function formatRewatchedMeta(item: RewatchedMediaStatDto): string {
	const duration = formatDurationSec(item.watchDurationSec);
	const viewersLabel = formatRewatchViewersLabel(item.uniqueRewatchers);
	if (viewersLabel) {
		if (item.rewatchCount != null && item.rewatchCount > 0) {
			return `${viewersLabel} · ${formatCount(item.rewatchCount, 'rewatch', 'rewatches')} · ${duration}`;
		}
		return `${viewersLabel} · ${duration}`;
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
	metric: AnalyticsMetricPreference = 'plays'
): string {
	const duration = formatDurationSec(track.listenDurationSec);
	const parts: string[] = [];
	const album = track.album?.trim();
	if (album) {
		parts.push(album);
	}
	if (track.uniqueListeners != null && track.uniqueListeners > 0) {
		parts.push(formatCount(track.uniqueListeners, 'listener', 'listeners'));
	}
	if (metric === 'duration') {
		parts.push(duration);
		parts.push(formatCount(track.playCount, 'play', 'plays'));
	} else {
		parts.push(formatCount(track.playCount, 'play', 'plays'));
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

export function formatPeakActivitySubtitle(
	wrapped: WrappedStatsResponse,
	resolveServerName?: ServerNameResolver | null
): string {
	const mode = resolveTopMoviesRankingMode(wrapped);
	const movieDuplicates = buildDuplicateTitleSet(wrapped.topMovies);
	const showDuplicates = buildDuplicateTitleSet(wrapped.topShows);
	const topMovie = wrapped.topMovies[0];
	const topShow = wrapped.topShows[0];

	if (mode !== 'longest' && topMovie?.title) {
		return `Top movie: ${formatMediaTitleWithYear(topMovie, movieDuplicates, resolveServerName)}`;
	}
	if (topShow?.title) {
		return `Top show: ${formatMediaTitleWithYear(topShow, showDuplicates, resolveServerName)}`;
	}
	if (mode === 'longest' && topMovie?.title) {
		return `Longest film: ${formatMediaTitleWithYear(topMovie, movieDuplicates, resolveServerName)}`;
	}
	if (wrapped.uniqueMoviesCount > 0) {
		return `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} finished`;
	}
	const topTrack = wrapped.topTracks?.[0];
	if (topTrack?.title) {
		return `Top track: ${formatTopTrackTitle(topTrack)}`;
	}
	return `${wrapped.year} peak cadence`;
}
