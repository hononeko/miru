import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ActiveStreamDto, MediaDetailsResponse } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import MediaDetailsModal from './MediaDetailsModal.svelte';
import ProxiedImage from './ProxiedImage.svelte';
import ServerBadge from './ServerBadge.svelte';
import ServerFilterBar from './ServerFilterBar.svelte';
import StreamCard from './StreamCard.svelte';
import UnlinkedUserEmptyState from './UnlinkedUserEmptyState.svelte';

function makeTwoServers() {
	serversStore.servers = [
		{
			id: 'srv-plex',
			name: 'Home Plex',
			serverType: 'plex',
			configured: true,
			reachable: true,
			websocketEnabled: true,
			websocketState: 'CONNECTED'
		},
		{
			id: 'srv-jf',
			name: 'Studio Jellyfin',
			serverType: 'jellyfin',
			configured: true,
			reachable: false,
			websocketEnabled: false,
			websocketState: 'STOPPED'
		}
	];
	serversStore.loaded = true;
}

function makeJellyfinStream(): ActiveStreamDto {
	return {
		serverId: 'srv-jf',
		serverName: 'Studio Jellyfin',
		serverType: 'jellyfin',
		sessionKey: 'jf-s1',
		sessionId: 'jf-s1',
		state: 'playing',
		progressPercent: 25,
		viewOffsetMs: 300_000,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_030_000,
		pausedDurationSec: 0,
		media: {
			ratingKey: 'jf-item-1',
			mediaType: 'movie',
			title: 'Spirited Away',
			year: 2001,
			thumbUrl: '/api/v1/media/jf-item-1/thumb',
			durationMs: 1_200_000
		},
		user: {
			id: 'u-jf',
			username: 'alice',
			displayName: 'Alice'
		},
		player: {
			name: 'Jellyfin Web',
			product: 'Jellyfin Web',
			platform: 'Firefox',
			location: 'lan'
		},
		technical: {
			streamDecision: 'direct_play',
			hwTranscode: false,
			throttled: false,
			bandwidthKbps: 12_000,
			videoResolution: '1080p',
			videoCodec: 'h264',
			audioCodec: 'aac'
		}
	};
}

describe('Multi-server UI components', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		mediaDetailsModal.close();
		mediaDetailsModal.data = null;
	});

	it('appends ?serverId= only for media proxy URLs in ProxiedImage', () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/jf-1/thumb',
				serverId: 'srv-jf',
				alt: 'Movie Poster',
				variant: 'poster'
			}
		});
		const poster = container.querySelector('img')!;
		expect(poster.getAttribute('src')).toBe('/api/v1/media/jf-1/thumb?serverId=srv-jf&w=320');
		cleanup();

		render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-jf/avatar',
				serverId: 'srv-jf',
				alt: 'Alice',
				variant: 'avatar'
			}
		});
		expect(screen.getByRole('img', { name: 'Alice' }).getAttribute('src')).toBe('/api/v1/users/u-jf/avatar');
	});

	it('renders ServerBadge with equal neutral styling and distinct type glyphs for Plex and Jellyfin', () => {
		makeTwoServers();
		const { container } = render(ServerBadge, {
			props: { serverId: 'srv-plex', serverType: 'plex', serverName: 'Home Plex' }
		});
		const plexBadge = screen.getByText('PLEX · Home Plex').closest('[data-badge="tag"]')!;
		expect(plexBadge.className).toContain('bg-elevated');
		expect(plexBadge.className).not.toContain('bg-primary-soft');
		expect(container.querySelector('[data-server-glyph="plex"]')).toBeTruthy();
		cleanup();

		const jfRender = render(ServerBadge, {
			props: { serverId: 'srv-jf', serverType: 'jellyfin', serverName: 'Studio Jellyfin' }
		});
		const jfBadge = screen.getByText('JELLYFIN · Studio Jellyfin').closest('[data-badge="tag"]')!;
		expect(jfBadge.className).toContain('bg-elevated');
		expect(jfBadge.className).not.toContain('bg-accent-soft');
		expect(jfRender.container.querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		cleanup();

		const siloRender = render(ServerBadge, {
			props: { serverId: 'srv-silo', serverType: 'silo', serverName: 'Home Silo' }
		});
		const siloBadge = screen.getByText('SILO · Home Silo').closest('[data-badge="tag"]')!;
		expect(siloBadge.className).toContain('bg-elevated');
		expect(siloRender.container.querySelector('[data-server-glyph="silo"]')).toBeTruthy();
		cleanup();

		// Opt-in omitRedundantType omits prefix only when glyph is rendered and name already includes the server type
		const omitted = render(ServerBadge, {
			props: {
				serverId: 'srv-jf',
				serverType: 'jellyfin',
				serverName: 'Studio Jellyfin',
				omitRedundantType: true
			}
		});
		expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
		expect(screen.queryByText('JELLYFIN · Studio Jellyfin')).toBeNull();
		expect(omitted.container.querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		cleanup();

		render(ServerBadge, {
			props: {
				serverId: 'srv-living',
				serverType: 'plex',
				serverName: 'Living Room',
				omitRedundantType: true
			}
		});
		expect(screen.getByText('PLEX · Living Room')).toBeTruthy();
	});

	it('renders ServerBadge and ServerFilterBar when multiple servers are configured and emits filter selection', async () => {
		makeTwoServers();
		const onchange = vi.fn();

		render(ServerBadge, {
			props: { serverId: 'srv-jf', serverType: 'jellyfin', serverName: 'Studio Jellyfin' }
		});
		expect(screen.getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();

		render(ServerFilterBar, {
			props: { selectedServerId: null, onchange }
		});
		const allBtn = screen.getByRole('button', { name: 'All Servers' });
		expect(allBtn.getAttribute('aria-pressed')).toBe('true');

		const jfBtn = screen.getByRole('button', { name: /Studio Jellyfin/ });
		await fireEvent.click(jfBtn);
		expect(onchange).toHaveBeenCalledWith('srv-jf');
	});

	it('colours ServerFilterBar dots with the same status as the sidebar', () => {
		makeTwoServers();
		serversStore.servers = [
			...serversStore.servers,
			{
				id: 'srv-old-plex',
				name: 'Old Plex',
				serverType: 'plex',
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			}
		];

		render(ServerFilterBar, { props: { selectedServerId: null, onchange: vi.fn() } });

		const dotStatus = (name: RegExp) =>
			screen.getByRole('button', { name }).querySelector('[data-status]')?.getAttribute('data-status');
		expect(dotStatus(/Home Plex/)).toBe('live');
		expect(dotStatus(/Studio Jellyfin/)).toBe('offline');
		expect(dotStatus(/Old Plex/)).toBe('not-connected');
	});

	it('renders Disconnected server badge and keeps filter bar when 1 active + 1 disconnected server remain', () => {
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf-disc',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			}
		];
		serversStore.loaded = true;

		expect(serversStore.hasMultipleServers).toBe(false);
		expect(serversStore.isDisconnected('srv-jf-disc')).toBe(true);

		render(ServerBadge, {
			props: { serverId: 'srv-jf-disc', serverType: 'jellyfin', serverName: 'Studio Jellyfin' }
		});
		expect(screen.getByText('JELLYFIN · Studio Jellyfin · Disconnected')).toBeTruthy();

		render(ServerFilterBar, { props: { selectedServerId: null, onchange: vi.fn() } });
		expect(screen.getByRole('group', { name: 'Filter by media server' })).toBeTruthy();
		expect(screen.getByRole('button', { name: /Studio Jellyfin \(Disconnected\)/ })).toBeTruthy();
	});

	it('shows compact server badge on StreamCard and passes serverId to mediaDetailsModal', async () => {
		makeTwoServers();
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const { container } = render(StreamCard, { props: { stream: makeJellyfinStream() } });

		expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
		expect(screen.queryByText('JELLYFIN · Studio Jellyfin')).toBeNull();
		expect(container.querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: /^Spirited Away/ }));
		expect(openSpy).toHaveBeenCalledWith('jf-item-1', { serverId: 'srv-jf' });
	});

	it('propagates serverId in MediaDetailsModal backdrop, Series link, and History link', () => {
		makeTwoServers();
		const details: MediaDetailsResponse = {
			ratingKey: 'jf-ep-1',
			serverId: 'srv-jf',
			serverName: 'Studio Jellyfin',
			serverType: 'jellyfin',
			mediaType: 'episode',
			title: 'Pilot',
			genres: ['Sci-Fi'],
			directors: [],
			thumbUrl: '/api/v1/media/jf-ep-1/thumb',
			artUrl: '/api/v1/media/jf-show-1/art',
			series: {
				ratingKey: 'jf-show-1',
				title: 'Andor',
				genres: ['Sci-Fi'],
				thumbUrl: '/api/v1/media/jf-show-1/thumb'
			},
			playSummary: {
				totalPlays: 1,
				uniqueUsers: 1,
				directPlay: 1,
				directStream: 0,
				transcode: 0,
				totalWatchDurationSec: 600
			},
			recentPlays: [],
			removedFromServer: false
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = details;

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		const backdrop = dialog.querySelector<HTMLImageElement>('img[aria-hidden="true"]');
		expect(backdrop?.getAttribute('src')).toBe('/api/v1/media/jf-show-1/art?serverId=srv-jf&w=960');
		expect(screen.getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Filter series in History' }).getAttribute('href')).toBe(
			'/history?q=Andor&serverId=srv-jf'
		);
	});

	it('uses server-agnostic, viewer-neutral copy in UnlinkedUserEmptyState and includes @username handoff hint', () => {
		const { unmount } = render(UnlinkedUserEmptyState, {
			props: { context: 'playback history', username: 'maya' }
		});
		expect(screen.getByRole('status')).toBeTruthy();
		expect(screen.getByText('No media user linked to your account')).toBeTruthy();
		expect(screen.getByText(/link your media server profile to @maya/i)).toBeTruthy();
		expect(screen.queryByText(/Plex|Jellyfin|Silo/i)).toBeNull();
		expect(screen.queryByText(/\bin Users\b/)).toBeNull();
		const profileLink = screen.getByRole('link', { name: /Go to Profile/i });
		expect(profileLink.getAttribute('href')).toBe('/profile');
		expect(screen.getByRole('button', { name: /Copy @maya/i })).toBeTruthy();
		unmount();

		render(UnlinkedUserEmptyState, { props: { context: 'live streams' } });
		expect(
			screen.getByText(/Ask your server administrator to link your media server profile so your live streams/i)
		).toBeTruthy();
		expect(screen.getByRole('link', { name: /Go to Profile/i }).getAttribute('href')).toBe('/profile');
		expect(screen.queryByRole('button', { name: /Copy @/i })).toBeNull();
	});
});
