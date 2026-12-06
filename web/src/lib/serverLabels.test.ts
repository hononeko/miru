import { describe, expect, it } from 'vitest';
import { formatDisambiguatedServerName, getServerDisambiguator } from './serverLabels';

describe('serverLabels', () => {
	it('returns null disambiguator when server names are unique', () => {
		const servers = [
			{ id: 'srv-1', slug: 'home-plex', name: 'Home Plex' },
			{ id: 'srv-2', slug: 'studio-jellyfin', name: 'Studio Jellyfin' }
		];

		expect(getServerDisambiguator(servers[0], servers)).toBeNull();
		expect(formatDisambiguatedServerName(servers[0], servers)).toBe('Home Plex');
	});

	it('uses persistent slug to disambiguate duplicate display names (case-insensitive)', () => {
		const servers = [
			{ id: 'srv-1', slug: 'media-server', name: 'Media Server' },
			{ id: 'srv-2', slug: 'media-server-4k', name: '  media server  ' },
			{ id: 'srv-3', slug: 'studio-jf', name: 'Studio Jellyfin' }
		];

		expect(getServerDisambiguator(servers[0], servers)).toBe('media-server');
		expect(getServerDisambiguator(servers[1], servers)).toBe('media-server-4k');
		expect(getServerDisambiguator(servers[2], servers)).toBeNull();

		expect(formatDisambiguatedServerName(servers[0], servers)).toBe('Media Server (media-server)');
		expect(formatDisambiguatedServerName(servers[1], servers)).toBe('media server (media-server-4k)');
		expect(formatDisambiguatedServerName(servers[2], servers)).toBe('Studio Jellyfin');
	});

	it('falls back to a short id prefix when a duplicate server has no slug', () => {
		const servers = [
			{ id: '550e8400-e29b-41d4-a716-446655440000', slug: null, name: 'Living Room' },
			{ id: '661f9511-f30c-52e5-b827-557766551111', slug: '', name: 'Living Room' }
		];

		expect(getServerDisambiguator(servers[0], servers)).toBe('550e8400');
		expect(formatDisambiguatedServerName(servers[1], servers)).toBe('Living Room (661f9511)');
	});
});
