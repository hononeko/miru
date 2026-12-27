import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ActiveStreamDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import MusicStreamCard from './MusicStreamCard.svelte';

function makeTrackStream(overrides: Partial<ActiveStreamDto> = {}): ActiveStreamDto {
	return {
		serverId: 'srv-navi',
		serverType: 'navidrome',
		serverName: 'Home Navidrome',
		sessionKey: 's-music-1',
		sessionId: 's-music-1',
		user: {
			id: 'u-alice',
			username: 'alice',
			displayName: 'Alice',
			avatarUrl: null
		},
		media: {
			ratingKey: 'track:trk-1',
			mediaType: 'track',
			title: 'Feather',
			parentTitle: 'Modal Soul',
			grandparentTitle: 'Nujabes',
			year: 2005,
			thumbUrl: '/api/v1/media/track:trk-1/thumb',
			librarySectionKey: 'music-1',
			durationMs: 175_000
		},
		player: {
			name: 'Symfonium',
			platform: 'Android',
			product: 'Symfonium',
			location: 'lan',
			ipAddress: '192.168.1.44'
		},
		technical: {
			streamDecision: 'direct_play',
			videoDecision: null,
			audioDecision: 'direct_play',
			hwTranscode: false,
			videoCodec: null,
			videoResolution: null,
			audioCodec: 'flac',
			transcodeAudioCodec: null,
			container: 'flac',
			bandwidthKbps: 940,
			throttled: false
		},
		state: 'playing',
		viewOffsetMs: 0,
		progressPercent: 0,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_010_000,
		pausedDurationSec: 0,
		...overrides
	};
}

describe('MusicStreamCard', () => {
	beforeEach(() => {
		serversStore.reset();
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('renders Navidrome music track without fake progress bar or terminate button and opens media details', async () => {
		serversStore.applyServers([
			{
				id: 'srv-navi',
				name: 'Home Navidrome',
				serverType: 'navidrome',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: false,
					supportsUserRoster: true,
					supportsTermination: false,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportsMediaDetails: true,
					supportsPlaybackProgress: false,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['artist', 'album', 'track'],
					historyExportMode: 'NONE'
				}
			}
		]);

		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onTerminate = vi.fn();

		render(MusicStreamCard, {
			props: {
				stream: makeTrackStream(),
				onTerminate
			}
		});

		const card = screen.getByTestId('music-stream-card');
		expect(card.className).toContain('stream-card-live');
		// Do not pair @layer utilities `border-border` with @layer components `stream-card-live`
		expect(card.className.split(/\s+/)).not.toContain('border-border');
		// Unified 3-row art-framed grid matching StreamCard (album cover anchors top-left beside Title/Status, Listener, and Tech)
		const header = screen.getByTestId('music-stream-header');
		const status = screen.getByTestId('music-stream-status');
		const listener = screen.getByTestId('music-stream-listener');
		const tech = screen.getByTestId('music-stream-tech');
		expect(header.contains(status)).toBe(true);
		expect(header.contains(listener)).toBe(true);
		expect(header.contains(tech)).toBe(true);
		expect(tech.className).toContain('col-span-2');
		expect(tech.className).toContain('sm:col-span-1');
		expect(tech.className).toContain('sm:self-end');
		expect(card.textContent).toContain('Feather');
		expect(card.textContent).toContain('Nujabes · Modal Soul');
		expect(card.textContent).toContain('Alice');
		expect(card.textContent).toContain('Direct Play');
		expect(card.textContent).toContain('FLAC');
		expect(card.textContent).toContain('LAN');
		expect(card.textContent).toContain('940 kbps');
		expect(card.textContent).toContain('2:55');

		// Animated equalizer cue present inside Playing badge
		expect(card.querySelector('.miru-eq-bars')).toBeTruthy();

		// Navidrome does not report playback progress or termination
		expect(screen.queryByRole('progressbar')).toBeNull();
		expect(screen.queryByRole('button', { name: /Stop|Terminate/i })).toBeNull();

		// Clicking track title opens MediaDetailsModal with serverId
		await fireEvent.click(screen.getByRole('button', { name: /^Feather/i }));
		expect(openSpy).toHaveBeenCalledWith('track:trk-1', { serverId: 'srv-navi' });

		// Expanding Details shows audio diagnostics without any Video row
		await fireEvent.click(screen.getByRole('button', { name: /Details/i }));
		const diagnostics = screen.getByTestId('stream-diagnostics');
		expect(diagnostics.textContent).toContain('192.168.1.44');
		expect(diagnostics.textContent).toContain('FLAC');
		expect(diagnostics.textContent).not.toContain('Video');
	});

	it('renders progress bar, Audio Transcode chain, WAN pill, and Stop control for Plexamp tracks', async () => {
		serversStore.applyServers([
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: true,
					supportsUserRoster: true,
					supportsTermination: true,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportsMediaDetails: true,
					supportsPlaybackProgress: true,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'episode', 'track'],
					historyExportMode: 'PER_PLAY_LOG'
				}
			}
		]);

		const onTerminate = vi.fn();
		const plexTrack = makeTrackStream({
			serverId: 'srv-plex',
			serverType: 'plex',
			serverName: 'Home Plex',
			player: { name: 'iPhone', platform: 'iOS', product: 'Plexamp', location: 'wan' },
			technical: {
				streamDecision: 'transcode',
				videoDecision: null,
				audioDecision: 'transcode',
				hwTranscode: false,
				videoCodec: null,
				videoResolution: null,
				audioCodec: 'flac',
				transcodeAudioCodec: 'opus',
				bandwidthKbps: 320,
				throttled: false
			},
			viewOffsetMs: 60_000,
			progressPercent: 34
		});

		render(MusicStreamCard, {
			props: {
				stream: plexTrack,
				onTerminate
			}
		});

		const card = screen.getByTestId('music-stream-card');
		expect(card.textContent).toContain('Audio Transcode');
		expect(card.querySelector('[data-indicator="audio-transcode-ring"]')).toBeTruthy();
		expect(card.textContent).toContain('FLAC → OPUS');
		expect(card.textContent).not.toContain('SW Transcode');
		expect(screen.getByTestId('stream-network').className).toContain('bg-primary-soft');
		expect(screen.getByTestId('music-stream-tech').querySelector('[data-server-glyph]')).toBeNull();

		const progress = screen.getByRole('progressbar', { name: 'Playback progress for Feather' });
		expect(progress.getAttribute('aria-valuenow')).toBe('34');
		expect(progress.className).toContain('miru-progress-music');
		expect(progress.getAttribute('data-progress-media')).toBe('music');
		expect(progress.getAttribute('data-progress-state')).toBe('playing');
		expect(progress.querySelector('[data-progress-fx]')?.getAttribute('aria-hidden')).toBe('true');
		expect(progress.querySelector('[data-progress-head]')?.getAttribute('aria-hidden')).toBe('true');
		expect(card.textContent).toContain('1:00 / 2:55');

		const stopBtn = screen.getByRole('button', { name: /Stop/i });
		await fireEvent.click(stopBtn);
		expect(onTerminate).toHaveBeenCalledWith(plexTrack);
	});

	it('adapts state badge cleanly for paused, buffering, and stale music streams', async () => {
		const activeBadge = () =>
			document.querySelector('[data-testid="stream-state-badge"]:not([inert])');
		const { rerender } = render(MusicStreamCard, {
			props: {
				stream: makeTrackStream({ state: 'paused', currentPausedDurationSec: 185 })
			}
		});
		expect(activeBadge()?.textContent).toContain('Paused · 3m');
		expect(document.querySelector('.miru-eq-bars')).toBeNull();
		const pausedCard = screen.getByTestId('music-stream-card');
		expect(pausedCard.className).not.toContain('stream-card-live');
		expect(pausedCard.className.split(/\s+/)).toContain('border-border');

		await rerender({ stream: makeTrackStream({ state: 'buffering' }) });
		expect(activeBadge()?.textContent).toContain('Buffering');

		await rerender({ stream: makeTrackStream({ state: 'playing' }), stale: true });
		expect(activeBadge()?.textContent).toContain('Last seen');
		expect(screen.getByTestId('music-stream-card').getAttribute('data-stale')).toBe('true');
	});

	it('falls back to serverType capabilities before serversStore resolves and hides progress bar when durationMs is 0', () => {
		// 1. Empty serversStore: stream.serverType='dispatcharr' disables media details; anonymous user omits user identity links
		serversStore.reset();
		const { container, unmount } = render(MusicStreamCard, {
			props: {
				stream: makeTrackStream({
					serverId: 'srv-unloaded',
					serverType: 'dispatcharr',
					serverName: 'Dispatcharr',
					user: {
						id: 'u-client',
						username: 'TiviMate',
						displayName: 'TiviMate',
						avatarUrl: null,
						anonymous: true
					}
				})
			}
		});
		const heading = screen.getByRole('heading', { name: 'Feather' });
		expect(heading.closest('button')).toBeNull();
		expect(container.querySelector('a[href*="/users/"]')).toBeNull();
		unmount();

		// 2. Plex track with supportsPlaybackProgress=true but durationMs=0 hides progressbar & avoids "0:42 / 0:00"
		serversStore.applyServers([
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: true,
					supportsUserRoster: true,
					supportsTermination: true,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportsMediaDetails: true,
					supportsPlaybackProgress: true,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'episode', 'track'],
					historyExportMode: 'PER_PLAY_LOG'
				}
			}
		]);

		render(MusicStreamCard, {
			props: {
				stream: makeTrackStream({
					serverId: 'srv-plex',
					serverType: 'plex',
					serverName: 'Home Plex',
					media: {
						ratingKey: 'track:radio-1',
						mediaType: 'track',
						title: 'Live Radio Mix',
						parentTitle: 'Radio',
						grandparentTitle: 'Station',
						durationMs: 0
					},
					viewOffsetMs: 42_000,
					progressPercent: 0
				})
			}
		});

		expect(screen.queryByRole('progressbar')).toBeNull();
		const card = screen.getByTestId('music-stream-card');
		expect(card.textContent).not.toContain('0:42 / 0:00');
		expect(card.textContent).toContain('Listening now');
	});
});
