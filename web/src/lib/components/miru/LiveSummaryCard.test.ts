import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import type { ActiveStreamDto } from '$api/types';
import LiveSummaryCard from './LiveSummaryCard.svelte';

function makeStream(overrides: Partial<ActiveStreamDto> = {}): ActiveStreamDto {
	return {
		serverId: 'srv-1',
		sessionKey: 's-1',
		sessionId: 's-1',
		user: { id: 'u-1', username: 'alice', displayName: 'Alice', avatarUrl: null },
		media: {
			ratingKey: 'rk-1',
			mediaType: 'movie',
			title: 'Spirited Away',
			grandparentTitle: null,
			parentIndex: null,
			mediaIndex: null,
			year: 2001,
			thumbUrl: null,
			librarySectionKey: '1',
			durationMs: 7_500_000
		},
		player: { name: 'Apple TV', platform: 'tvOS', product: 'Plex', location: 'lan' },
		technical: {
			streamDecision: 'direct_play',
			hwTranscode: false,
			videoCodec: 'hevc',
			audioCodec: 'ac3',
			videoResolution: '1080p',
			bandwidthKbps: 10_000,
			throttled: false
		},
		state: 'playing',
		viewOffsetMs: 1_000_000,
		progressPercent: 15,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_005_000,
		pausedDurationSec: 0,
		...overrides
	};
}

describe('LiveSummaryCard', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders a calm idle state with zero streams and omits the Stream Delivery footer', () => {
		render(LiveSummaryCard, {
			props: {
				streams: [],
				totalCount: 0,
				totalBandwidthKbps: 0,
				lanBandwidthKbps: 0,
				wanBandwidthKbps: 0
			}
		});

		const region = screen.getByRole('region', { name: 'Live metrics' });
		expect(region.textContent).toContain('0 idle');
		expect(region.textContent).toContain('0 playing');
		expect(region.textContent).toContain('0 paused');
		expect(region.textContent).toContain('0 Mbps');
		expect(screen.queryByTestId('bandwidth-lan-segment')).toBeNull();
		expect(screen.queryByTestId('bandwidth-wan-segment')).toBeNull();
		expect(screen.queryByTestId('wan-share-badge')).toBeNull();
		expect(screen.queryByTestId('live-delivery-breakdown')).toBeNull();
	});

	it('shows proportional LAN/WAN split, highlights non-zero WAN upload, and folds Stream Delivery into the footer', () => {
		const streams = [
			makeStream({
				sessionKey: 's-1',
				state: 'playing',
				player: { name: 'Living Room', platform: 'tvOS', product: 'Plex', location: 'lan' },
				technical: {
					streamDecision: 'direct_play',
					hwTranscode: false,
					videoCodec: 'hevc',
					audioCodec: 'ac3',
					videoResolution: '4k',
					bandwidthKbps: 12_000,
					throttled: false
				}
			}),
			makeStream({
				sessionKey: 's-2',
				state: 'paused',
				player: { name: 'Phone', platform: 'iOS', product: 'Plex', location: 'wan' },
				technical: {
					streamDecision: 'transcode',
					hwTranscode: true,
					videoCodec: 'h264',
					audioCodec: 'aac',
					videoResolution: '1080p',
					bandwidthKbps: 4_000,
					throttled: false
				}
			})
		];

		render(LiveSummaryCard, {
			props: {
				streams,
				totalCount: 2,
				totalBandwidthKbps: 16_000,
				lanBandwidthKbps: 12_000,
				wanBandwidthKbps: 4_000
			}
		});

		const region = screen.getByRole('region', { name: 'Live metrics' });
		expect(region.textContent).toContain('2 active');
		expect(region.textContent).toContain('1 playing');
		expect(region.textContent).toContain('1 paused');
		expect(region.textContent).toContain('16.0 Mbps');

		expect(screen.getByTestId('bandwidth-lan-segment').style.width).toBe('75%');
		expect(screen.getByTestId('bandwidth-wan-segment').style.width).toBe('25%');
		expect(screen.getByTestId('wan-share-badge').textContent?.trim()).toBe('WAN 25%');

		const delivery = screen.getByTestId('live-delivery-breakdown');
		expect(screen.getByRole('heading', { name: 'Stream Delivery' })).toBeTruthy();
		expect(delivery.textContent).toContain('Direct Play');
		expect(delivery.textContent).toContain('1 stream · 12.0 Mbps');
		expect(delivery.textContent).toContain('HW Transcode');
		expect(delivery.textContent).toContain('1 stream · 4.0 Mbps');
	});

	it('groups video-copy audio-only transcodes under Direct Stream and music transcodes under Audio Transcode', () => {
		const streams = [
			makeStream({
				sessionKey: 's-ds-audio',
				technical: {
					streamDecision: 'transcode',
					videoDecision: 'direct_stream',
					audioDecision: 'transcode',
					hwTranscode: false,
					bandwidthKbps: 8_000,
					throttled: false
				}
			}),
			makeStream({
				sessionKey: 's-track-audio',
				media: {
					ratingKey: 'rk-track',
					mediaType: 'track',
					title: 'Resonance',
					durationMs: 210_000
				},
				technical: {
					streamDecision: 'transcode',
					videoDecision: null,
					audioDecision: 'transcode',
					hwTranscode: false,
					bandwidthKbps: 320,
					throttled: false
				}
			})
		];

		render(LiveSummaryCard, {
			props: {
				streams,
				totalCount: 2,
				totalBandwidthKbps: 8_320,
				lanBandwidthKbps: 8_320,
				wanBandwidthKbps: 0
			}
		});

		const delivery = screen.getByTestId('live-delivery-breakdown');
		expect(delivery.textContent).toContain('Direct Stream');
		expect(delivery.textContent).toContain('1 stream · 8.0 Mbps');
		expect(delivery.textContent).toContain('Audio Transcode');
		expect(delivery.textContent).toContain('1 stream · 320 kbps');
		expect(delivery.textContent).not.toContain('SW Transcode');
		expect(delivery.querySelector('.bg-cyan')).toBeNull();
		expect(delivery.querySelectorAll('.bg-direct-stream').length).toBeGreaterThanOrEqual(2);
	});

	it('marks the summary as stale with Last seen and dashed border when live updates stop', () => {
		render(LiveSummaryCard, {
			props: {
				streams: [makeStream()],
				totalCount: 1,
				totalBandwidthKbps: 10_000,
				lanBandwidthKbps: 10_000,
				wanBandwidthKbps: 0,
				stale: true
			}
		});

		const region = screen.getByRole('region', { name: 'Live metrics' });
		expect(region.dataset.stale).toBe('true');
		expect(region.className).toContain('border-dashed');
		expect(region.textContent).toContain('Last seen');
	});

	it('renders an honest offline/unreachable state instead of 0 idle when scoped media servers are offline', () => {
		render(LiveSummaryCard, {
			props: {
				streams: [],
				totalCount: 0,
				totalBandwidthKbps: 0,
				lanBandwidthKbps: 0,
				wanBandwidthKbps: 0,
				stale: true,
				offline: true
			}
		});

		const region = screen.getByRole('region', { name: 'Live metrics' });
		expect(region.dataset.offline).toBe('true');
		expect(region.className).toContain('border-dashed');
		expect(region.className).toContain('border-danger/50');
		expect(region.textContent).toContain('Offline');
		expect(region.textContent).toContain('unreachable');
		expect(region.textContent).not.toContain('0 idle');
	});
});
