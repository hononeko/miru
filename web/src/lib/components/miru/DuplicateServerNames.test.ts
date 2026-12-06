import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MediaServerSummaryDto } from '$api/types';
import { serversStore } from '$stores/servers.svelte';
import ServerBadge from './ServerBadge.svelte';
import ServerFilterBar from './ServerFilterBar.svelte';
import ServerStatusList from './ServerStatusList.svelte';
import ServerStatusPopover from './ServerStatusPopover.svelte';

function makeSummary(overrides: Partial<MediaServerSummaryDto>): MediaServerSummaryDto {
	return {
		id: 'srv-1',
		slug: 'media-1',
		name: 'Media Server',
		serverType: 'plex',
		configured: true,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		externalUrl: null,
		...overrides
	};
}

describe('Duplicate server name disambiguation (MRU-62)', () => {
	const duplicateServers: MediaServerSummaryDto[] = [
		makeSummary({ id: 'srv-plex-a', slug: 'plex-living', name: 'Media Server', serverType: 'plex' }),
		makeSummary({ id: 'srv-plex-b', slug: 'plex-4k', name: 'Media Server', serverType: 'plex' }),
		makeSummary({ id: 'srv-jf', slug: 'studio-jf', name: 'Studio Jellyfin', serverType: 'jellyfin' })
	];

	beforeEach(() => {
		serversStore.reset();
		serversStore.servers = duplicateServers;
		serversStore.loaded = true;
	});

	afterEach(() => {
		cleanup();
		serversStore.reset();
	});

	it('disambiguates duplicate names in ServerBadge while leaving unique names unchanged', () => {
		render(ServerBadge, { props: { serverId: 'srv-plex-a', serverType: 'plex', serverName: 'Media Server' } });
		render(ServerBadge, { props: { serverId: 'srv-plex-b', serverType: 'plex', serverName: 'Media Server' } });
		render(ServerBadge, { props: { serverId: 'srv-jf', serverType: 'jellyfin', serverName: 'Studio Jellyfin' } });

		expect(screen.getByText('PLEX · Media Server (plex-living)')).toBeTruthy();
		expect(screen.getByText('PLEX · Media Server (plex-4k)')).toBeTruthy();
		expect(screen.getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();
	});

	it('disambiguates duplicate names in ServerFilterBar inline mode and supports searching by slug in picker mode', async () => {
		const onchange = vi.fn();
		const { unmount } = render(ServerFilterBar, { props: { selectedServerId: null, onchange } });

		expect(screen.getByRole('button', { name: /Media Server \(plex-living\)/ })).toBeTruthy();
		expect(screen.getByRole('button', { name: /Media Server \(plex-4k\)/ })).toBeTruthy();
		expect(screen.getByRole('button', { name: /Studio Jellyfin/ })).toBeTruthy();
		unmount();

		// With 7+ servers, desktop switches to Popover picker with search that matches slug
		serversStore.servers = [
			...duplicateServers,
			makeSummary({ id: 'srv-4', slug: 'plex-kids', name: 'Kids Plex' }),
			makeSummary({ id: 'srv-5', slug: 'plex-music', name: 'Music Plex' }),
			makeSummary({ id: 'srv-6', slug: 'jf-backup', name: 'Backup Jellyfin', serverType: 'jellyfin' }),
			makeSummary({ id: 'srv-7', slug: 'jf-archive', name: 'Archive Jellyfin', serverType: 'jellyfin' })
		];

		render(ServerFilterBar, { props: { selectedServerId: 'srv-plex-b', onchange } });
		const trigger = screen.getByTestId('server-filter-trigger');
		expect(trigger.textContent).toContain('Media Server (plex-4k)');

		await fireEvent.click(trigger);
		const searchInput = await waitFor(() => screen.getByRole('searchbox', { name: 'Filter servers' }));
		await fireEvent.input(searchInput, { target: { value: 'plex-living' } });

		expect(screen.getByRole('option', { name: /Media Server \(plex-living\)/ })).toBeTruthy();
		expect(screen.queryByRole('option', { name: /Media Server \(plex-4k\)/ })).toBeNull();
	});

	it('disambiguates duplicate names in ServerStatusList and ServerStatusPopover', () => {
		render(ServerStatusList, { props: { servers: duplicateServers } });
		expect(screen.getByText('(plex-living)')).toBeTruthy();
		expect(screen.getByText('(plex-4k)')).toBeTruthy();
		cleanup();

		render(ServerStatusPopover, { props: { servers: duplicateServers } });
		const btn = screen.getByRole('button');
		expect(btn.getAttribute('aria-label')).toContain('Media Server (plex-living) Live');
		expect(btn.getAttribute('aria-label')).toContain('Media Server (plex-4k) Live');
		expect(btn.getAttribute('aria-label')).toContain('Studio Jellyfin Live');
	});
});
