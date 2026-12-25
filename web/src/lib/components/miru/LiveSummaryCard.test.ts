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
		// English prose ("stream" / "streams") uses font-sans while counts and Mbps use font-mono
		const monoSpans = Array.from(delivery.querySelectorAll('.font-mono')).map((el) => el.textContent?.trim());
		expect(monoSpans).not.toContain('1 stream · 12.0 Mbps');
		expect(monoSpans).toContain('12.0 Mbps');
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
		expect(delivery.querySelector('.bg-accent')).toBeNull();
		expect(delivery.querySelectorAll('.bg-direct-stream').length).toBeGreaterThanOrEqual(2);
		// Full-opacity direct-stream token preserves >= 3:1 WCAG 1.4.11 contrast in light & dark themes
		expect(delivery.querySelector('.opacity-65')).toBeNull();
		expect(screen.getByTestId('delivery-basis').textContent?.trim()).toBe('by stream');
	});

	it('marks the summary as stale across Streams, Bandwidth, and Stream Delivery when live updates stop', () => {
		render(LiveSummaryCard, {
			props: {
				streams: [
					makeStream({
						player: { name: 'Phone', platform: 'iOS', product: 'Plex', location: 'wan' }
					})
				],
				totalCount: 1,
				totalBandwidthKbps: 10_000,
				lanBandwidthKbps: 2_000,
				wanBandwidthKbps: 8_000,
				stale: true
			}
		});

		const region = screen.getByRole('region', { name: 'Live metrics' });
		expect(region.dataset.stale).toBe('true');
		expect(region.className).toContain('border-dashed');
		expect(region.className).toContain('bg-canvas');
		expect(region.textContent).toContain('Last seen');
		expect(screen.getByTestId('bandwidth-stale-label').textContent?.trim()).toBe('Last seen');
		expect(screen.getByTestId('bandwidth-split-bar').className).toContain('opacity-60');
		expect(screen.getByTestId('wan-share-badge').className).not.toContain('bg-primary-soft');
		const delivery = screen.getByTestId('live-delivery-breakdown');
		expect(delivery.dataset.stale).toBe('true');
		expect(delivery.className).not.toContain('opacity-75');
		expect(screen.getByTestId('delivery-breakdown-bar').className).toContain('opacity-60');
	});

	it('renders an honest offline/unreachable state instead of 0 idle or 0 Mbps when scoped media servers are offline', () => {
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
		expect(region.textContent).not.toContain('0 Mbps');
	});

	it('marks stale 0-stream state with dashed border and Last seen, uses green playing dot, highlights buffering, and weights delivery bar by stream count', () => {
		const staleIdle = render(LiveSummaryCard, {
			props: {
				streams: [],
				totalCount: 0,
				totalBandwidthKbps: 0,
				lanBandwidthKbps: 0,
				wanBandwidthKbps: 0,
				stale: true
			}
		});
		const idleRegion = screen.getByRole('region', { name: 'Live metrics' });
		expect(idleRegion.className).toContain('border-dashed');
		expect(idleRegion.textContent).toContain('Last seen');
		staleIdle.unmount();

		const streams = [
			makeStream({
				sessionKey: 's-1',
				state: 'playing',
				technical: {
					streamDecision: 'direct_play',
					hwTranscode: false,
					bandwidthKbps: 20_000,
					throttled: false
				}
			}),
			makeStream({
				sessionKey: 's-2',
				state: 'buffering',
				technical: {
					streamDecision: 'transcode',
					hwTranscode: false,
					bandwidthKbps: 2_000,
					throttled: false
				}
			})
		];

		const { container } = render(LiveSummaryCard, {
			props: {
				streams,
				totalCount: 2,
				totalBandwidthKbps: 22_000,
				lanBandwidthKbps: 22_000,
				wanBandwidthKbps: 0
			}
		});

		// Heading hierarchy: sr-only h2 with h3 subsections
		expect(screen.getByRole('heading', { level: 2, name: 'Live summary' })).toBeTruthy();
		expect(screen.getByRole('heading', { level: 3, name: 'Streams' })).toBeTruthy();
		expect(screen.getByRole('heading', { level: 3, name: 'Bandwidth' })).toBeTruthy();
		expect(screen.getByRole('heading', { level: 3, name: 'Stream Delivery' })).toBeTruthy();

		// Playing status uses a green Play icon (distinct from circular delivery dots) and omits 0 paused noise
		const playingSpan = Array.from(container.querySelectorAll('span')).find(
			(el) => el.textContent?.replace(/\s+/g, ' ').trim() === '1 playing'
		);
		expect(playingSpan?.querySelector('.text-success')).toBeTruthy();
		expect(playingSpan?.querySelector('.bg-chart-1')).toBeNull();
		expect(container.textContent).not.toContain('0 paused');

		// Buffering count is emphasized in warning color
		const bufferingEl = Array.from(container.querySelectorAll('span')).find(
			(el) => el.textContent?.replace(/\s+/g, ' ').trim() === '1 buffering'
		);
		expect(bufferingEl?.querySelector('.text-warning.font-semibold')).toBeTruthy();

		// Stream Delivery bar is weighted 50%/50% by stream count despite 20 Mbps vs 2 Mbps
		const delivery = screen.getByTestId('live-delivery-breakdown');
		const segments = Array.from(delivery.querySelectorAll<HTMLElement>('[style*="width"]'));
		expect(segments.map((el) => el.style.width)).toEqual(['50%', '50%']);
		expect(container).toBeTruthy();
	});

	it('supports clickable Stream Delivery and buffering triage filters when onSelectTriage is provided', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const onSelectTriage = (await import('vitest')).vi.fn();
		const streams = [
			makeStream({
				sessionKey: 's-1',
				state: 'buffering',
				technical: {
					streamDecision: 'transcode',
					hwTranscode: false,
					bandwidthKbps: 6_000,
					throttled: false
				}
			})
		];

		render(LiveSummaryCard, {
			props: {
				streams,
				totalCount: 1,
				totalBandwidthKbps: 6_000,
				lanBandwidthKbps: 0,
				wanBandwidthKbps: 6_000,
				selectedTriage: null,
				onSelectTriage
			}
		});

		// High WAN share (>=50%) keeps warm primary emphasis
		expect(screen.getByTestId('wan-share-badge').className).toContain('bg-primary-soft');

		const swBtn = screen.getByRole('button', { name: /SW Transcode/ });
		expect(swBtn.getAttribute('aria-pressed')).toBe('false');
		expect(swBtn.className).toContain('min-h-11');
		await fireEvent.click(swBtn);
		expect(onSelectTriage).toHaveBeenLastCalledWith('sw_transcode');

		const bufBtn = screen.getByRole('button', { name: /1 buffering/ });
		expect(bufBtn.className).toContain('min-h-11');
		await fireEvent.click(bufBtn);
		expect(onSelectTriage).toHaveBeenLastCalledWith('buffering');
	});
});
