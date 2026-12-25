import { flushSync } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ActiveStreamDto } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import { useStreamCardState } from './useStreamCardState.svelte';

function makeStream(overrides: Partial<ActiveStreamDto> = {}): ActiveStreamDto {
	return {
		sessionKey: 'sess-1',
		serverId: 'srv-1',
		serverName: 'Home Plex',
		serverType: 'plex',
		state: 'playing',
		viewOffsetMs: 30_000,
		progressPercent: 25,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_030_000,
		pausedDurationSec: 0,
		currentPausedDurationSec: 0,
		media: {
			ratingKey: 'rk-42',
			mediaType: 'movie',
			title: 'Spirited Away',
			durationMs: 120_000,
			year: 2001
		},
		user: {
			id: 'u-1',
			username: 'chihiro',
			displayName: 'Chihiro'
		},
		player: {
			name: 'Apple TV',
			product: 'Plex for tvOS',
			platform: 'tvOS',
			location: 'wan',
			ipAddress: '203.0.113.7'
		},
		technical: {
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			audioDecision: 'transcode',
			videoCodec: 'hevc',
			audioCodec: 'dts',
			transcodeAudioCodec: 'aac',
			container: 'mkv',
			transcodeContainer: 'mp4',
			hwTranscode: true,
			throttled: false,
			bandwidthKbps: 12_500
		},
		...overrides
	};
}

describe('useStreamCardState', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('derives status, codec/container chains, paused duration, diagnostics, and opens media details', () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onDetailsTransition = vi.fn();

		let currentStream = $state(makeStream());
		let stale = $state(false);

		const teardown = $effect.root(() => {
			const state = useStreamCardState({
				getStream: () => currentStream,
				getStale: () => stale,
				onDetailsTransition: () => onDetailsTransition
			});

			expect(state.isLive).toBe(true);
			expect(state.isPaused).toBe(false);
			expect(state.isBuffering).toBe(false);
			expect(state.audioChain).toBe('DTS → AAC');
			expect(state.containerChain).toBe('MKV → MP4');
			expect(state.pausedDurationLabel).toBeNull();
			expect(state.locationUpper).toBe('WAN');
			expect(state.displayUser).toBe('Chihiro');
			expect(state.showDiagnosticsClient).toBe(true);
			expect(state.showDiagnosticsAudio).toBe(true);
			expect(state.showProgressBar).toBe(true);
			expect(state.canOpenMediaDetails).toBe(true);

			// Toggle details & notify transition callback; unmount cleans up active transition
			state.toggleDetails();
			expect(state.detailsOpen).toBe(true);
			expect(onDetailsTransition).toHaveBeenCalledWith(true);

			// Media details launch respects serverId
			state.openMedia();
			expect(openSpy).toHaveBeenCalledWith('rk-42', { serverId: 'srv-1' });

			// Transitioning to paused with >= 60s computes pausedDurationLabel and clears isLive
			currentStream = makeStream({
				state: 'paused',
				currentPausedDurationSec: 3_900
			});
			flushSync();
			expect(state.isPaused).toBe(true);
			expect(state.isLive).toBe(false);
			expect(state.pausedDurationLabel).toBe('1h 5m');

			// Stale clears pausedDurationLabel and isLive
			stale = true;
			flushSync();
			expect(state.pausedDurationLabel).toBeNull();
			expect(state.isLive).toBe(false);
		});

		teardown();
		expect(onDetailsTransition).toHaveBeenLastCalledWith(false);
	});

	it('respects audioOnly decision formatting and capability suppression for media details', () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'supportsMediaDetails').mockReturnValue(false);

		const teardown = $effect.root(() => {
			const state = useStreamCardState({
				getStream: () =>
					makeStream({
						serverType: 'dispatcharr',
						media: {
							ratingKey: 'rk-track',
							mediaType: 'track',
							title: 'One Summer Day',
							grandparentTitle: 'Joe Hisaishi',
							parentTitle: 'Spirited Away OST',
							durationMs: 240_000
						},
						technical: {
							streamDecision: 'direct_play',
							videoDecision: 'transcode',
							audioDecision: 'direct_play',
							hwTranscode: false,
							throttled: false,
							audioCodec: 'flac'
						}
					}),
				getStale: () => false,
				audioOnly: true
			});

			expect(state.decision.kind).toBe('direct_play');
			expect(state.audioChain).toBe('FLAC');
			expect(state.showDiagnosticsAudio).toBe(false);
			expect(state.canOpenMediaDetails).toBe(false);

			state.openMedia();
			expect(openSpy).not.toHaveBeenCalled();
		});

		teardown();
	});
});
