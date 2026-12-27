import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { HistoryDetailResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import PlayDetailContent from './PlayDetailContent.svelte';

function makeDetail(overrides: Partial<HistoryDetailResponse> = {}): HistoryDetailResponse {
	return {
		id: 'hist-1',
		serverId: 'srv-1',
		userId: 'u-1',
		username: 'alice',
		displayName: 'Alice',
		userDeactivated: false,
		media: {
			ratingKey: 'rk-1',
			mediaType: 'movie',
			title: 'Spirited Away',
			durationMs: 7_500_000
		},
		viewOffsetMs: 7_200_000,
		watchedDurationSec: 7_200,
		pausedDurationSec: 60,
		completionPercent: 96,
		isWatched: true,
		streamTech: {
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			audioDecision: 'transcode',
			hwTranscode: true,
			videoCodec: 'hevc',
			audioCodec: 'truehd',
			videoResolution: '4k',
			bandwidthKbps: 12_000,
			transcodeVideoCodec: 'h264',
			transcodeAudioCodec: 'aac',
			container: 'mkv',
			transcodeContainer: 'mpegts',
			subtitleDecision: 'burn'
		},
		player: {
			playerName: 'Living Room TV',
			playerPlatform: 'tvOS',
			playerProduct: 'Plex for Apple TV',
			location: 'lan'
		},
		startedAtMs: 1_700_000_000_000,
		stoppedAtMs: 1_700_007_200_000,
		...overrides
	};
}

describe('PlayDetailContent', () => {
	afterEach(() => {
		cleanup();
		authStore.principal = null;
	});

	it('renders stream conversion details including target codecs, container, and subtitle burn-in without raw enum values', () => {
		const { container } = render(PlayDetailContent, { props: { detail: makeDetail(), onopenMedia: () => {} } });

		expect(screen.getByText('Alice')).toBeTruthy();
		expect(screen.getByText('4K · HEVC → H264 · Transcode')).toBeTruthy();
		expect(screen.getByText('TRUEHD → AAC · Transcode')).toBeTruthy();
		expect(screen.getByText('MKV → MPEGTS')).toBeTruthy();
		expect(screen.getByText('Burn-in')).toBeTruthy();
		expect(container.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
	});

	it('renders root-cause badges, subtitle codec, resolution downscale, audio channel downmix, and HDR tone-mapping', () => {
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					streamTech: {
						streamDecision: 'transcode',
						videoDecision: 'transcode',
						audioDecision: 'transcode',
						hwTranscode: true,
						videoCodec: 'hevc',
						transcodeVideoCodec: 'h264',
						videoResolution: '4k',
						transcodeVideoResolution: '1080p',
						audioCodec: 'truehd',
						transcodeAudioCodec: 'aac',
						audioChannels: 8,
						transcodeAudioChannels: 2,
						container: 'mkv',
						transcodeContainer: 'mpegts',
						subtitleDecision: 'burn',
						subtitleCodec: 'pgs',
						hdrToneMapped: true,
						primaryTranscodeCause: 'subtitle_burn_in',
						transcodeCauses: ['subtitle_burn_in', 'hdr_tone_mapping', 'resolution_or_bitrate']
					}
				}),
				onopenMedia: () => {}
			}
		});

		const causesRow = screen.getByTestId('play-detail-transcode-causes');
		expect(causesRow.textContent).toContain('Subtitle Burn-in');
		expect(causesRow.textContent).toContain('HDR Tone-Mapping');
		expect(causesRow.textContent).toContain('Resolution / Bitrate Cap');
		expect(screen.getByText('4K → 1080P · HEVC → H264 · Transcode')).toBeTruthy();
		expect(screen.getByText('TRUEHD → AAC · 7.1 → 2.0 · Transcode')).toBeTruthy();
		expect(screen.getByText('Burn-in (PGS)')).toBeTruthy();
		expect(screen.getByTestId('play-detail-hdr-tone-mapped').textContent).toContain('HDR → SDR');
	});

	it('formats direct_stream and direct_play track decisions without raw snake_case values', () => {
		const { container } = render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					streamTech: {
						streamDecision: 'direct_stream',
						videoDecision: 'direct_stream',
						audioDecision: 'direct_play',
						hwTranscode: false,
						videoCodec: 'hevc',
						audioCodec: 'aac',
						videoResolution: '1080p',
						bandwidthKbps: 8_000
					}
				}),
				onopenMedia: () => {}
			}
		});

		expect(screen.getByText('Direct Stream')).toBeTruthy();
		expect(screen.getByText('1080P · HEVC · Direct Stream')).toBeTruthy();
		expect(screen.getByText('AAC · Direct Play')).toBeTruthy();
		expect(container.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
		expect(container.textContent).not.toContain('REMUX');
	});

	it('shows Direct Stream and hides Hardware Accel when only audio is transcoded on video media', () => {
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					streamTech: {
						streamDecision: 'transcode',
						videoDecision: 'direct_stream',
						audioDecision: 'transcode',
						hwTranscode: false,
						videoCodec: 'hevc',
						audioCodec: 'truehd',
						transcodeAudioCodec: 'aac',
						videoResolution: '4k',
						bandwidthKbps: 20_000
					}
				}),
				onopenMedia: () => {}
			}
		});

		expect(screen.getByText('Direct Stream')).toBeTruthy();
		expect(screen.queryByText('SW Transcode')).toBeNull();
		expect(screen.getByText('4K · HEVC · Direct Stream')).toBeTruthy();
		expect(screen.getByText('TRUEHD → AAC · Transcode')).toBeTruthy();
		expect(screen.queryByText('Hardware Accel')).toBeNull();
	});

	it('renders Hardware Accel only on video transcodes (HW and SW), deduplicates Media info trigger, uses font-heading on h3, and lets Root Cause tags filter the log (F17, F25)', async () => {
		const onopenMedia = vi.fn();
		const onFilterCause = vi.fn();

		// 1. Direct Play omits Hardware Accel
		const { unmount } = render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					streamTech: {
						streamDecision: 'direct_play',
						videoDecision: 'direct_play',
						audioDecision: 'direct_play',
						hwTranscode: false,
						videoCodec: 'hevc',
						audioCodec: 'aac',
						videoResolution: '1080p',
						bandwidthKbps: 8_000
					}
				}),
				onopenMedia,
				onFilterCause
			}
		});
		expect(screen.queryByText('Hardware Accel')).toBeNull();
		// Single explicit Media info button (poster and h3 are not duplicate buttons)
		expect(screen.getAllByRole('button', { name: /Media info/ })).toHaveLength(1);
		expect(screen.queryByRole('button', { name: /View media details/ })).toBeNull();
		const heading = screen.getByRole('heading', { level: 3, name: 'Spirited Away' });
		expect(heading.className).toContain('font-heading');
		expect(heading.className).toContain('text-lg');
		expect(heading.className).not.toContain('font-display');
		await fireEvent.click(screen.getByRole('button', { name: /Media info/ }));
		expect(onopenMedia).toHaveBeenCalledOnce();
		unmount();

		// 2. SW Transcode shows Hardware Accel: No and clickable Root Cause filter buttons
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					streamTech: {
						streamDecision: 'transcode',
						videoDecision: 'transcode',
						audioDecision: 'direct_play',
						hwTranscode: false,
						videoCodec: 'hevc',
						transcodeVideoCodec: 'h264',
						videoResolution: '4k',
						audioCodec: 'aac',
						bandwidthKbps: 10_000,
						primaryTranscodeCause: 'subtitle_burn_in',
						transcodeCauses: ['subtitle_burn_in']
					}
				}),
				onopenMedia,
				onFilterCause
			}
		});
		expect(screen.getByText('Hardware Accel')).toBeTruthy();
		expect(screen.getByText('No')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Filter Playback Log by Subtitle Burn-in' }));
		expect(onFilterCause).toHaveBeenCalledWith('subtitle_burn_in');
	});

	it('falls back to username and then userId when displayName is absent', () => {
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({ displayName: null, username: null, userId: 'u-fallback' }),
				onopenMedia: () => {}
			}
		});

		expect(screen.getByText('u-fallback')).toBeTruthy();
	});

	it('links the user to their page for admins while they have access', () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		render(PlayDetailContent, { props: { detail: makeDetail(), onopenMedia: () => {} } });

		const link = screen.getByText('Alice').closest('a');
		expect(link?.getAttribute('href')).toBe('/users/u-1');
	});

	it('renders a plain user tag without a link for non-admin viewers', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'alice',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		render(PlayDetailContent, { props: { detail: makeDetail(), onopenMedia: () => {} } });

		const label = screen.getByText('Alice');
		expect(label.closest('a')).toBeNull();
		expect(document.querySelector('a[href^="/users/"]')).toBeNull();
	});

	it('labels a user who lost access as deactivated and does not link to their hidden page', () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		render(PlayDetailContent, {
			props: { detail: makeDetail({ userDeactivated: true }), onopenMedia: () => {} }
		});

		const label = screen.getByText('Alice (deactivated)');
		expect(label.closest('a')).toBeNull();
		expect(document.querySelector('a[href^="/users/"]')).toBeNull();
	});

	it('uses Played wording and hides empty Video and Hardware Accel rows for audio-only music tracks', () => {
		const { container } = render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					media: {
						ratingKey: 'trk-1',
						mediaType: 'track',
						title: 'Feather',
						parentTitle: 'Modal Soul',
						grandparentTitle: 'Nujabes',
						durationMs: 180_000
					},
					watchedDurationSec: 180,
					pausedDurationSec: 0,
					completionPercent: 100,
					isWatched: true,
					streamTech: {
						streamDecision: 'direct_play',
						videoDecision: null,
						audioDecision: 'direct_play',
						hwTranscode: false,
						videoCodec: null,
						audioCodec: 'flac',
						videoResolution: null,
						bandwidthKbps: 980,
						container: 'flac'
					}
				}),
				onopenMedia: () => {}
			}
		});

		expect(screen.getByText('Played · 100%')).toBeTruthy();
		expect(screen.getByText('Played / Paused')).toBeTruthy();
		expect(screen.queryByText(/Watched/)).toBeNull();
		expect(screen.queryByText('Video')).toBeNull();
		expect(screen.queryByText('Hardware Accel')).toBeNull();
		expect(screen.getByText('FLAC · Direct Play')).toBeTruthy();
		expect(container.textContent).not.toContain('Watched ·');
	});

	it('wraps long IPv6 addresses cleanly inside the Player & Network card without overflowing', () => {
		const ipv6 = '2001:0db8:85a3:0000:0000:8a2e:0370:7334';
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					player: {
						playerName: 'Living Room Apple TV',
						playerPlatform: 'tvOS',
						playerProduct: 'Plex for Apple TV',
						location: 'wan',
						ipAddress: ipv6
					}
				}),
				onopenMedia: () => {}
			}
		});

		const networkValue = screen.getByTestId('play-detail-network');
		expect(networkValue.textContent?.trim()).toBe(`WAN · ${ipv6}`);
		expect(networkValue.className).toContain('min-w-0');
		expect(networkValue.className).toContain('wrap-anywhere');
		expect(networkValue.className).not.toContain('truncate');

		const row = networkValue.parentElement;
		expect(row?.className).toContain('items-baseline');
		expect(row?.querySelector('dt')?.className).toContain('shrink-0');
	});

	it('renders scoped link-local IPv6 addresses in the Player & Network card', () => {
		const linkLocal = 'fe80::1ff:fe23:4567:890a%eth0';
		render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					player: {
						playerName: 'Bedroom Shield',
						playerPlatform: 'Android TV',
						playerProduct: 'Jellyfin for Android TV',
						location: 'lan',
						ipAddress: linkLocal
					}
				}),
				onopenMedia: () => {}
			}
		});

		const networkValue = screen.getByTestId('play-detail-network');
		expect(networkValue.textContent?.trim()).toBe(`LAN · ${linkLocal}`);
		expect(networkValue.className).toContain('wrap-anywhere');
	});

	it('renders the completion bar with GPU-composited scaleX and transitions smoothly when switching plays', async () => {
		const { rerender } = render(PlayDetailContent, {
			props: {
				detail: makeDetail({ completionPercent: 25 }),
				onopenMedia: () => {}
			}
		});

		const bar = screen.getByTestId('completion-progress-bar');
		expect(bar.className).toContain('transition-transform');
		expect(bar.className).toContain('duration-300');
		expect(bar.style.transform).toBe('scaleX(0.25)');

		await rerender({
			detail: makeDetail({ completionPercent: 80 }),
			onopenMedia: () => {}
		});

		expect(screen.getByTestId('completion-progress-bar')).toBe(bar);
		expect(bar.style.transform).toBe('scaleX(0.8)');
	});

	it('renders Live TV tag, hides completion bar and Media info button, and omits user link for Dispatcharr live_tv plays', () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const { container } = render(PlayDetailContent, {
			props: {
				detail: makeDetail({
					serverId: 'srv-disp',
					serverType: 'dispatcharr',
					serverName: 'Dispatcharr',
					userId: 'u-tivimate',
					username: 'TiviMate',
					displayName: 'TiviMate',
					userAnonymous: true,
					completionPercent: 0,
					isWatched: true,
					media: {
						ratingKey: 'channel:espn',
						mediaType: 'live_tv',
						title: 'SportsCenter',
						grandparentTitle: 'ESPN HD',
						durationMs: 0,
						thumbUrl: null
					}
				}),
				onopenMedia: () => {}
			}
		});

		expect(screen.getByRole('heading', { level: 3, name: 'ESPN HD' })).toBeTruthy();
		expect(screen.getByText('SportsCenter')).toBeTruthy();
		expect(screen.getByText('Live TV')).toBeTruthy();
		expect(screen.queryByTestId('completion-progress-bar')).toBeNull();
		expect(screen.queryByRole('button', { name: /Media info/ })).toBeNull();
		expect(container.querySelector('a[href*="/users/"]')).toBeNull();
		// Anonymous servers omit redundant player-as-viewer tags in the hero (F19)
		expect(screen.queryByText('TiviMate')).toBeNull();
		authStore.principal = null;
	});
});
