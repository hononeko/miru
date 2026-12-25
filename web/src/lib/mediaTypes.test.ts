import Disc3 from '@lucide/svelte/icons/disc-3';
import Film from '@lucide/svelte/icons/film';
import Folder from '@lucide/svelte/icons/folder';
import Image from '@lucide/svelte/icons/image';
import Music from '@lucide/svelte/icons/music';
import Radio from '@lucide/svelte/icons/radio';
import Tv from '@lucide/svelte/icons/tv';
import { describe, expect, it } from 'vitest';
import {
	formatMediaTypeLabel,
	formatSectionCatalogParts,
	formatSectionItemCount,
	isContainerMediaType,
	isMusicMediaType,
	LIBRARY_SECTION_GROUPS,
	mediaTypeIcon,
	normalizeSectionGroupKey,
	sectionGrowthUnit,
	sectionIcon,
	sectionTypeLabel,
	sectionUnit
} from './mediaTypes';

describe('mediaTypes centralized helpers', () => {
	it('maps library section types to canonical icons, group keys, labels, and units', () => {
		expect(LIBRARY_SECTION_GROUPS.map((g) => g.key)).toEqual([
			'movie',
			'show',
			'artist',
			'photo',
			'other'
		]);

		expect(sectionIcon('movie')).toBe(Film);
		expect(sectionIcon('SHOW')).toBe(Tv);
		expect(sectionIcon('artist')).toBe(Disc3);
		expect(sectionIcon('photo')).toBe(Image);
		expect(sectionIcon('home_videos')).toBe(Folder);
		expect(sectionIcon(null)).toBe(Folder);

		expect(normalizeSectionGroupKey('Movie')).toBe('movie');
		expect(normalizeSectionGroupKey('unknown')).toBe('other');

		expect(sectionTypeLabel('movie')).toBe('movie');
		expect(sectionTypeLabel('show')).toBe('TV show');
		expect(sectionTypeLabel('artist')).toBe('music');
		expect(sectionTypeLabel('photo')).toBe('photo');
		expect(sectionTypeLabel('audiobook')).toBe('audiobook');

		expect(sectionUnit('movie', 1)).toBe('movie');
		expect(sectionUnit('movie', 5)).toBe('movies');
		expect(sectionUnit('show', 2)).toBe('shows');
		expect(sectionUnit('artist', 1)).toBe('artist');
		expect(sectionUnit('photo', 0)).toBe('photos');
		expect(sectionUnit('other', 3)).toBe('items');

		expect(formatSectionItemCount('movie', 12)).toBe('12 movies');
		expect(formatSectionItemCount('show', 1)).toBe('1 show');
	});

	it('maps individual item media types to icons, display labels, and hierarchy predicates', () => {
		expect(mediaTypeIcon('movie')).toBe(Film);
		expect(mediaTypeIcon('episode')).toBe(Tv);
		expect(mediaTypeIcon('season')).toBe(Tv);
		expect(mediaTypeIcon('album')).toBe(Disc3);
		expect(mediaTypeIcon('track')).toBe(Music);
		expect(mediaTypeIcon('live_tv')).toBe(Radio);
		expect(mediaTypeIcon('photo')).toBe(Image);
		expect(mediaTypeIcon('unknown')).toBe(Folder);

		expect(formatMediaTypeLabel('live_tv')).toBe('Live TV');
		expect(formatMediaTypeLabel('episode')).toBe('Episode');
		expect(formatMediaTypeLabel('TRACK')).toBe('Track');
		expect(formatMediaTypeLabel('music_video')).toBe('Music Video');
		expect(formatMediaTypeLabel(null)).toBe('Media');

		expect(isMusicMediaType('track')).toBe(true);
		expect(isMusicMediaType('ALBUM')).toBe(true);
		expect(isMusicMediaType('artist')).toBe(true);
		expect(isMusicMediaType('movie')).toBe(false);

		expect(isContainerMediaType('show')).toBe(true);
		expect(isContainerMediaType('season')).toBe(true);
		expect(isContainerMediaType('album')).toBe(true);
		expect(isContainerMediaType('artist')).toBe(true);
		expect(isContainerMediaType('episode')).toBe(false);
		expect(isContainerMediaType('movie')).toBe(false);
	});

	it('computes growth units and catalog count parts cleanly', () => {
		expect(sectionGrowthUnit('movie')).toEqual({ one: 'movie', many: 'movies' });
		expect(sectionGrowthUnit('show')).toEqual({ one: 'episode', many: 'episodes' });
		expect(sectionGrowthUnit('artist')).toEqual({ one: 'track', many: 'tracks' });
		expect(sectionGrowthUnit('photo')).toEqual({ one: 'item', many: 'items' });

		expect(formatSectionCatalogParts({ sectionType: 'movie', itemCount: 42 })).toEqual(['42 movies']);
		expect(
			formatSectionCatalogParts({ sectionType: 'show', itemCount: 10, childCount: 25, leafCount: 120 })
		).toEqual(['10 shows', '120 episodes']);
		expect(
			formatSectionCatalogParts({ sectionType: 'artist', itemCount: 5, childCount: 12, leafCount: 140 })
		).toEqual(['5 artists', '12 albums', '140 tracks']);
		expect(formatSectionCatalogParts({ sectionType: 'photo', itemCount: 1 })).toEqual(['1 photo']);
	});
});
