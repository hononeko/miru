import Disc3 from '@lucide/svelte/icons/disc-3';
import Film from '@lucide/svelte/icons/film';
import Folder from '@lucide/svelte/icons/folder';
import Image from '@lucide/svelte/icons/image';
import Music from '@lucide/svelte/icons/music';
import Radio from '@lucide/svelte/icons/radio';
import Tv from '@lucide/svelte/icons/tv';
import { formatCount, pluralize } from '$lib/format/numbers';

export type MediaIconComponent = typeof Film;

export type LibrarySectionGroupKey = 'movie' | 'show' | 'artist' | 'photo' | 'other';

export interface LibrarySectionGroupMeta {
	key: LibrarySectionGroupKey;
	label: string;
	typeLabel: string;
	icon: MediaIconComponent;
	singular: string;
	plural: string;
	growthSingular: string;
	growthPlural: string;
}

export const LIBRARY_SECTION_GROUPS: ReadonlyArray<LibrarySectionGroupMeta> = [
	{
		key: 'movie',
		label: 'Movies',
		typeLabel: 'movie',
		icon: Film,
		singular: 'movie',
		plural: 'movies',
		growthSingular: 'movie',
		growthPlural: 'movies'
	},
	{
		key: 'show',
		label: 'TV Shows',
		typeLabel: 'TV show',
		icon: Tv,
		singular: 'show',
		plural: 'shows',
		growthSingular: 'episode',
		growthPlural: 'episodes'
	},
	{
		key: 'artist',
		label: 'Music',
		typeLabel: 'music',
		icon: Disc3,
		singular: 'artist',
		plural: 'artists',
		growthSingular: 'track',
		growthPlural: 'tracks'
	},
	{
		key: 'photo',
		label: 'Photos',
		typeLabel: 'photo',
		icon: Image,
		singular: 'photo',
		plural: 'photos',
		growthSingular: 'item',
		growthPlural: 'items'
	},
	{
		key: 'other',
		label: 'Other',
		typeLabel: 'other',
		icon: Folder,
		singular: 'item',
		plural: 'items',
		growthSingular: 'item',
		growthPlural: 'items'
	}
];

const GROUP_META_BY_KEY: Readonly<Record<LibrarySectionGroupKey, LibrarySectionGroupMeta>> = {
	movie: LIBRARY_SECTION_GROUPS[0],
	show: LIBRARY_SECTION_GROUPS[1],
	artist: LIBRARY_SECTION_GROUPS[2],
	photo: LIBRARY_SECTION_GROUPS[3],
	other: LIBRARY_SECTION_GROUPS[4]
};

/** Normalizes a raw library `sectionType` string into a canonical `LibrarySectionGroupKey`. */
export function normalizeSectionGroupKey(sectionType: string | null | undefined): LibrarySectionGroupKey {
	const normalized = (sectionType ?? '').trim().toLowerCase();
	if (normalized === 'movie') return 'movie';
	if (normalized === 'show') return 'show';
	if (normalized === 'artist') return 'artist';
	if (normalized === 'photo') return 'photo';
	return 'other';
}

/** Returns canonical metadata for a library `sectionType`. */
export function getSectionGroupMeta(sectionType: string | null | undefined): LibrarySectionGroupMeta {
	return GROUP_META_BY_KEY[normalizeSectionGroupKey(sectionType)];
}

/** Returns the Lucide icon component representing a library `sectionType`. */
export function sectionIcon(sectionType: string | null | undefined): MediaIconComponent {
	return getSectionGroupMeta(sectionType).icon;
}

/** Returns the Lucide icon component representing an individual item's `mediaType`. */
export function mediaTypeIcon(mediaType: string | null | undefined): MediaIconComponent {
	switch ((mediaType ?? '').trim().toLowerCase()) {
		case 'movie':
			return Film;
		case 'show':
		case 'season':
		case 'episode':
			return Tv;
		case 'artist':
		case 'album':
			return Disc3;
		case 'track':
			return Music;
		case 'live_tv':
			return Radio;
		case 'photo':
			return Image;
		default:
			return Folder;
	}
}

/** Lowercase noun phrase for a library section type (e.g. `'movie'`, `'TV show'`, `'music'`, `'photo'`). */
export function sectionTypeLabel(sectionType: string | null | undefined): string {
	const key = normalizeSectionGroupKey(sectionType);
	if (key !== 'other') return GROUP_META_BY_KEY[key].typeLabel;
	const raw = (sectionType ?? '').trim().toLowerCase();
	return raw || 'other';
}

/** Pluralized unit noun for items in a library section (`'movie'`/`'movies'`, `'show'`/`'shows'`, etc.). */
export function sectionUnit(sectionType: string | null | undefined, count: number): string {
	const meta = getSectionGroupMeta(sectionType);
	return pluralize(count, meta.singular, meta.plural);
}

/** Formats a count with its section unit (e.g. `'12 movies'`, `'1 show'`). */
export function formatSectionItemCount(sectionType: string | null | undefined, count: number): string {
	const meta = getSectionGroupMeta(sectionType);
	return formatCount(count, meta.singular, meta.plural);
}

/** Singular/plural unit pair used when describing added/removed items in library growth charts. */
export function sectionGrowthUnit(sectionType: string | null | undefined): { one: string; many: string } {
	const meta = getSectionGroupMeta(sectionType);
	return { one: meta.growthSingular, many: meta.growthPlural };
}

/** Formats the primary + child/leaf catalog count parts for a library section or cross-server bundle. */
export function formatSectionCatalogParts(section: {
	sectionType: string;
	itemCount: number;
	childCount?: number | null;
	leafCount?: number | null;
}): string[] {
	const key = normalizeSectionGroupKey(section.sectionType);
	const parts: string[] = [formatSectionItemCount(section.sectionType, section.itemCount)];
	if (key === 'show') {
		if ((section.leafCount ?? 0) > 0) {
			parts.push(formatCount(section.leafCount!, 'episode', 'episodes'));
		}
	} else if (key === 'artist') {
		if ((section.childCount ?? 0) > 0) {
			parts.push(formatCount(section.childCount!, 'album', 'albums'));
		}
		if ((section.leafCount ?? 0) > 0) {
			parts.push(formatCount(section.leafCount!, 'track', 'tracks'));
		}
	}
	return parts;
}

const MEDIA_TYPE_LABELS: Readonly<Record<string, string>> = {
	live_tv: 'Live TV',
	show: 'Show',
	season: 'Season',
	episode: 'Episode',
	movie: 'Movie',
	track: 'Track',
	album: 'Album',
	artist: 'Artist',
	photo: 'Photo',
	clip: 'Clip'
};

/** Human-readable display label for a media item type (e.g. `'live_tv'` -> `'Live TV'`, `'episode'` -> `'Episode'`). */
export function formatMediaTypeLabel(rawType: string | null | undefined): string {
	const normalized = (rawType ?? '').trim().toLowerCase();
	if (!normalized) return 'Media';
	const known = MEDIA_TYPE_LABELS[normalized];
	if (known) return known;
	return normalized
		.split('_')
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
		.join(' ');
}

/** True when `mediaType` belongs to the music hierarchy (`artist`, `album`, or `track`). */
export function isMusicMediaType(mediaType: string | null | undefined): boolean {
	const normalized = (mediaType ?? '').trim().toLowerCase();
	return normalized === 'track' || normalized === 'album' || normalized === 'artist';
}

/** True when `mediaType` is a hierarchical container (`show`, `season`, `album`, or `artist`). */
export function isContainerMediaType(mediaType: string | null | undefined): boolean {
	const normalized = (mediaType ?? '').trim().toLowerCase();
	return (
		normalized === 'show' ||
		normalized === 'season' ||
		normalized === 'album' ||
		normalized === 'artist'
	);
}
