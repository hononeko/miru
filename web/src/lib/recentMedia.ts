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
}

/**
 * Collapses multiple recently added episodes from the same series on the same server & library section into a single
 * poster card, keeping the newest episode as the target item while preserving standalone items and single episodes.
 */
export function groupRecentMediaItems(
	items: ReadonlyArray<RecentMediaItemResponse>,
	options: GroupRecentMediaOptions = {}
): RecentDisplayCard[] {
	const shouldGroupEpisodes =
		options.sectionType === 'show' ||
		items.some((item) => item.mediaType.toLowerCase() === 'episode' && Boolean(item.grandparentTitle?.trim()));

	if (!shouldGroupEpisodes) {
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

	for (const item of items) {
		const isEpisode = item.mediaType.toLowerCase() === 'episode';
		const series = isEpisode ? item.grandparentTitle?.trim() || null : null;
		const serverKey = item.serverId ?? options.fallbackServerId ?? '';
		if (!series) {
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
		const groupKey = `${serverKey}::${item.sectionKey}::${series.toLowerCase()}`;
		const existing = groupsByKey.get(groupKey);
		if (existing) {
			existing.episodeCount += 1;
			if (
				item.addedAtMs != null &&
				(existing.latestAddedAtMs == null || item.addedAtMs > existing.latestAddedAtMs)
			) {
				existing.latestAddedAtMs = item.addedAtMs;
				existing.item = item;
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
			cards.push(card);
		}
	}

	return cards;
}
