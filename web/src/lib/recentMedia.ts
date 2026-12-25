import type { RecentMediaItemResponse } from '$api/types';

export interface RecentDisplayCard {
	key: string;
	item: RecentMediaItemResponse;
	title: string;
	seriesTitle: string | null;
	episodeCount: number;
	latestAddedAtMs: number | null;
}

export interface GroupRecentMediaOptions {
	sectionType?: string | null;
	fallbackServerId?: string | null;
	/** Deduplicate identical shows/movies mirrored across bundled servers in Unified view. */
	dedupeAcrossServers?: boolean;
}

function shouldPreferReplacement(
	existing: RecentMediaItemResponse,
	candidate: RecentMediaItemResponse,
	existingAddedAtMs: number | null
): boolean {
	const existingHasThumb = Boolean(existing.thumbUrl);
	const candidateHasThumb = Boolean(candidate.thumbUrl);
	if (candidateHasThumb && !existingHasThumb) return true;
	if (existingHasThumb && !candidateHasThumb) return false;
	return (
		candidate.addedAtMs != null &&
		(existingAddedAtMs == null || candidate.addedAtMs > existingAddedAtMs)
	);
}

/**
 * Collapses multiple recently added episodes from the same series on the same server & library section into a single
 * poster card, keeping the newest episode as the target item while preserving standalone items and single episodes.
 * When `dedupeAcrossServers` is true (Unified bundled view), identical shows and standalone items mirrored across
 * servers also collapse into one card so bundled catalogs don't repeat side-by-side.
 */
export function groupRecentMediaItems(
	items: ReadonlyArray<RecentMediaItemResponse>,
	options: GroupRecentMediaOptions = {}
): RecentDisplayCard[] {
	const dedupeAcrossServers = Boolean(options.dedupeAcrossServers);
	const shouldGroupEpisodes =
		options.sectionType === 'show' ||
		items.some((item) => item.mediaType.toLowerCase() === 'episode' && Boolean(item.grandparentTitle?.trim()));

	if (!shouldGroupEpisodes && !dedupeAcrossServers) {
		return items.map((item) => ({
			key: `${item.serverId ?? options.fallbackServerId ?? ''}:${item.ratingKey}`,
			item,
			title: item.title,
			seriesTitle: null,
			episodeCount: 1,
			latestAddedAtMs: item.addedAtMs ?? null
		}));
	}

	const cards: RecentDisplayCard[] = [];
	const groupsByKey = new Map<string, RecentDisplayCard>();
	const seenEpisodesByGroup = new Map<string, Set<string>>();

	for (const item of items) {
		const mediaType = item.mediaType.toLowerCase();
		const isEpisode = mediaType === 'episode';
		const series = shouldGroupEpisodes && isEpisode ? item.grandparentTitle?.trim() || null : null;
		const serverKey = item.serverId ?? options.fallbackServerId ?? '';

		if (!series) {
			if (!dedupeAcrossServers) {
				cards.push({
					key: `${serverKey}:${item.ratingKey}`,
					item,
					title: item.title,
					seriesTitle: null,
					episodeCount: 1,
					latestAddedAtMs: item.addedAtMs ?? null
				});
				continue;
			}
			const dedupeKey = `item::${mediaType}::${item.title.trim().toLowerCase()}::${item.year ?? ''}::${(item.grandparentTitle ?? '').trim().toLowerCase()}`;
			const existing = groupsByKey.get(dedupeKey);
			if (existing) {
				if (shouldPreferReplacement(existing.item, item, existing.latestAddedAtMs)) {
					existing.item = item;
				}
				if (
					item.addedAtMs != null &&
					(existing.latestAddedAtMs == null || item.addedAtMs > existing.latestAddedAtMs)
				) {
					existing.latestAddedAtMs = item.addedAtMs;
				}
			} else {
				const card: RecentDisplayCard = {
					key: dedupeKey,
					item,
					title: item.title,
					seriesTitle: null,
					episodeCount: 1,
					latestAddedAtMs: item.addedAtMs ?? null
				};
				groupsByKey.set(dedupeKey, card);
				cards.push(card);
			}
			continue;
		}

		const groupKey = dedupeAcrossServers
			? `episode::${series.toLowerCase()}`
			: `${serverKey}::${item.sectionKey}::${series.toLowerCase()}`;
		const episodeSignature = `${item.title.trim().toLowerCase()}::${item.parentTitle?.trim().toLowerCase() ?? ''}`;
		const existing = groupsByKey.get(groupKey);
		if (existing) {
			if (dedupeAcrossServers) {
				const seen = seenEpisodesByGroup.get(groupKey)!;
				if (!seen.has(episodeSignature)) {
					seen.add(episodeSignature);
					existing.episodeCount += 1;
				}
				if (shouldPreferReplacement(existing.item, item, existing.latestAddedAtMs)) {
					existing.item = item;
				}
				if (
					item.addedAtMs != null &&
					(existing.latestAddedAtMs == null || item.addedAtMs > existing.latestAddedAtMs)
				) {
					existing.latestAddedAtMs = item.addedAtMs;
				}
			} else {
				existing.episodeCount += 1;
				if (
					item.addedAtMs != null &&
					(existing.latestAddedAtMs == null || item.addedAtMs > existing.latestAddedAtMs)
				) {
					existing.latestAddedAtMs = item.addedAtMs;
					existing.item = item;
				}
			}
		} else {
			const card: RecentDisplayCard = {
				key: groupKey,
				item,
				title: item.title,
				seriesTitle: series,
				episodeCount: 1,
				latestAddedAtMs: item.addedAtMs ?? null
			};
			groupsByKey.set(groupKey, card);
			if (dedupeAcrossServers) {
				seenEpisodesByGroup.set(groupKey, new Set([episodeSignature]));
			}
			cards.push(card);
		}
	}

	return cards;
}
