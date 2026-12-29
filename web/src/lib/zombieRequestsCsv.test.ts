import { describe, expect, it } from 'vitest';
import type { ZombieRequestItemResponse } from '$api/types';
import {
	buildZombieRequestsCsv,
	formatZombieAge,
	formatZombieWatchStatus,
	zombieRequestsCsvFilename
} from './zombieRequestsCsv';

function makeItem(overrides: Partial<ZombieRequestItemResponse> = {}): ZombieRequestItemResponse {
	return {
		requestId: 101,
		mediaType: 'movie',
		is4k: true,
		title: 'Dune: Part Two',
		year: 2024,
		ratingKey: 'rk-dune',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		thumbUrl: '/api/v1/media/rk-dune/thumb?serverId=srv-plex',
		fileSizeBytes: 42 * 1024 ** 3,
		videoResolution: '4k',
		episodeCount: null,
		requesterKey: 'account:acc-alice',
		requesterDisplayName: 'Alice',
		miruUserId: 'u-alice',
		miruAccountId: 'acc-alice',
		requesterMatched: true,
		requestedAtMs: Date.UTC(2026, 0, 1, 12, 0, 0),
		availableAtMs: Date.UTC(2026, 0, 2, 12, 0, 0),
		daysSinceAvailable: 90,
		totalPlayCount: 0,
		requesterPlayCount: 0,
		...overrides
	};
}

describe('zombieRequestsCsv', () => {
	it('formats watch status and age cleanly', () => {
		expect(formatZombieWatchStatus({ totalPlayCount: 0, requesterPlayCount: 0 })).toBe('Never watched');
		expect(formatZombieWatchStatus({ totalPlayCount: 1, requesterPlayCount: 0 })).toBe(
			'Unwatched by requester (1 play by others)'
		);
		expect(formatZombieWatchStatus({ totalPlayCount: 4, requesterPlayCount: 0 })).toBe(
			'Unwatched by requester (4 plays by others)'
		);
		expect(formatZombieAge(1)).toBe('1 day');
		expect(formatZombieAge(90)).toBe('90 days');
		expect(formatZombieAge(-5)).toBe('0 days');
	});

	it('serializes RFC 4180 CSV with formula-injection neutralization and TV show metadata', () => {
		const csv = buildZombieRequestsCsv([
			makeItem({
				title: '=HYPERLINK("http://evil.example","Click")',
				requesterDisplayName: '+Alice, "Admin"'
			}),
			makeItem({
				requestId: 202,
				sourceType: 'silo',
				sourceName: 'Home Silo',
				externalRequestId: 'silo-req-uuid-202',
				mediaType: 'tv',
				is4k: false,
				title: 'Andor',
				episodeCount: 12,
				videoResolution: '1080',
				totalPlayCount: 3,
				requesterMatched: false
			})
		]);

		const lines = csv.trimEnd().split('\r\n');
		expect(lines).toHaveLength(3);
		expect(lines[0]).toContain('Title,Year,Type,4K,Resolution,Episodes,Server');
		expect(lines[0]).toContain('Total Plays,Requester Plays,Source,Request ID,Rating Key');
		expect(lines[1]).toContain('"\'=HYPERLINK(""http://evil.example"",""Click"")"');
		expect(lines[1]).toContain('"\'+Alice, ""Admin"""');
		expect(lines[1]).toContain(',101,rk-dune');
		expect(lines[2]).toContain('Andor,2024,TV Show,No,1080,12,Home Plex');
		expect(lines[2]).toContain('Unwatched by requester (3 plays by others)');
		expect(lines[2]).toContain(',Home Silo,silo-req-uuid-202,rk-dune');
	});

	it('builds deterministic export filenames', () => {
		expect(zombieRequestsCsvFilename(60, 'anyone')).toBe('miru-zombie-requests-anyone-60d.csv');
		expect(zombieRequestsCsvFilename(90, 'requester', 'Alice Smith!')).toBe(
			'miru-zombie-requests-requester-90d-alice-smith.csv'
		);
	});
});
