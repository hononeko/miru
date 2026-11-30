import { describe, expect, it } from 'vitest';
import type { RecentMediaItemResponse } from '$api/types';
import { groupRecentMediaItems } from './recentMedia';

function makeRecent(overrides: Partial<RecentMediaItemResponse> & { ratingKey: string; title: string }): RecentMediaItemResponse {
	return {
		serverId: 'srv-1',
		sectionKey: '1',
		mediaType: 'movie',
		addedAtMs: 1_000,
		...overrides
	};
}

describe('groupRecentMediaItems', () => {
	it('keeps standalone movies ungrouped in original order', () => {
		const items = [
			makeRecent({ ratingKey: 'm-1', title: 'Spirited Away', addedAtMs: 2_000 }),
			makeRecent({ ratingKey: 'm-2', title: 'Akira', addedAtMs: 1_000 })
		];
		const cards = groupRecentMediaItems(items, { sectionType: 'movie' });
		expect(cards.map((c) => c.item.ratingKey)).toEqual(['m-1', 'm-2']);
		expect(cards.every((c) => c.seriesTitle === null && c.episodeCount === 1)).toBe(true);
	});

	it('groups episodes by server, section, and series while picking the newest episode', () => {
		const items = [
			makeRecent({
				ratingKey: 'ep-1',
				sectionKey: '2',
				mediaType: 'episode',
				title: 'Good News About Hell',
				grandparentTitle: 'Severance',
				addedAtMs: 2_000
			}),
			makeRecent({
				ratingKey: 'ep-2',
				sectionKey: '2',
				mediaType: 'episode',
				title: 'Half Loop',
				grandparentTitle: 'severance',
				addedAtMs: 3_000
			}),
			makeRecent({
				ratingKey: 'ep-jf',
				serverId: 'srv-2',
				sectionKey: 'jf-2',
				mediaType: 'episode',
				title: 'Pilot',
				grandparentTitle: 'Severance',
				addedAtMs: 2_500
			}),
			makeRecent({
				ratingKey: 'm-1',
				sectionKey: '1',
				mediaType: 'movie',
				title: 'Arrival',
				addedAtMs: 1_500
			})
		];

		const cards = groupRecentMediaItems(items);
		expect(cards).toHaveLength(3);
		expect(cards[0]).toMatchObject({
			seriesTitle: 'Severance',
			episodeCount: 2,
			latestAddedAtMs: 3_000,
			item: expect.objectContaining({ ratingKey: 'ep-2' })
		});
		expect(cards[1]).toMatchObject({
			seriesTitle: 'Severance',
			episodeCount: 1,
			item: expect.objectContaining({ ratingKey: 'ep-jf', serverId: 'srv-2' })
		});
		expect(cards[2]).toMatchObject({
			seriesTitle: null,
			episodeCount: 1,
			item: expect.objectContaining({ ratingKey: 'm-1' })
		});
	});
});
