import { cleanup, render, screen, waitFor } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ActiveStreamDto } from '$api/types';
import { blurCrossfade, staggeredDisclosure } from '$lib/motion';
import { authStore } from '$stores/auth.svelte';
import { clock } from '$stores/clock.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import StreamCard from './StreamCard.svelte';

function makeStream(state: string): ActiveStreamDto {
	return {
		serverId: 'srv-1',
		sessionKey: 'sess-1',
		sessionId: 'plex-1',
		state,
		progressPercent: 45,
		viewOffsetMs: 1_200_000,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_060_000,
		pausedDurationSec: 0,
		media: {
			ratingKey: '101',
			mediaType: 'movie',
			title: 'Dune: Part Two',
			year: 2024,
			durationMs: 2_600_000
		},
		user: {
			id: 'u-1',
			username: 'alice',
			displayName: 'Alice'
		},
		player: {
			name: 'Apple TV 4K',
			product: 'Plex for Apple TV',
			platform: 'tvOS',
			location: 'lan'
		},
		technical: {
			streamDecision: 'direct_play',
			hwTranscode: false,
			throttled: false,
			bandwidthKbps: 18_400,
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'truehd'
		}
	};
}

describe('StreamCard active stream animation classes', () => {
	afterEach(() => {
		cleanup();
	});

	it('applies continuous live animation classes only to actively playing streams and marks buffering distinctly', () => {
		const playing = render(StreamCard, { props: { stream: makeStream('playing') } });
		const playingArticle = playing.container.querySelector('article');
		expect(playingArticle?.className).toContain('stream-card-live');
		// Do not pair @layer utilities `border-border` with @layer components `stream-card-live`
		expect(playingArticle?.className.split(/\s+/)).not.toContain('border-border');
		expect(playing.container.querySelector('.stream-progress-live')).toBeNull();
		playing.unmount();

		const buffering = render(StreamCard, { props: { stream: makeStream('buffering') } });
		const bufferingArticle = buffering.container.querySelector('article');
		expect(bufferingArticle?.className).not.toContain('stream-card-live');
		expect(bufferingArticle?.dataset.buffering).toBe('true');
		expect(bufferingArticle?.className).toContain('border-warning');
		expect(bufferingArticle?.className).toContain('bg-warning-soft/20');
		expect(buffering.container.querySelector('.stream-progress-live')).toBeNull();
		expect(buffering.container.querySelector('[data-progress-bar]')?.className).toContain('bg-warning');
	});

	it('drops the live animation and dims the card while Miru is not receiving live updates', () => {
		const { container } = render(StreamCard, { props: { stream: makeStream('playing'), stale: true } });
		const article = container.querySelector('article');
		expect(article?.className).not.toContain('stream-card-live');
		expect(article?.dataset.stale).toBe('true');
		expect(article?.className).toContain('border-dashed');
		expect(article?.className).not.toContain('opacity-60');
		expect(article?.textContent).toContain('Last seen playing');
		expect(container.querySelector('.stream-progress-live')).toBeNull();
		expect(container.querySelector('.animate-ping-ring')).toBeNull();
	});

	it('omits continuous live animation classes when the stream is paused', () => {
		const { container } = render(StreamCard, { props: { stream: makeStream('paused') } });
		const article = container.querySelector('article');
		expect(article?.className).not.toContain('stream-card-live');
		expect(article?.className.split(/\s+/)).toContain('border-border');
		expect(container.querySelector('.stream-progress-live')).toBeNull();
	});
});

describe('StreamCard layout with a long server name', () => {
	const longName = 'Studio Jellyfin in the Basement Rack';

	afterEach(() => {
		cleanup();
		serversStore.reset();
	});

	function renderOnSecondServer() {
		serversStore.servers = [
			{
				id: 'srv-1',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-2',
				name: longName,
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;
		const stream = {
			...makeStream('playing'),
			serverId: 'srv-2',
			serverType: 'jellyfin',
			serverName: longName
		};
		return render(StreamCard, { props: { stream } });
	}

	it('keeps the title out of the badge row so the badges cannot squeeze it', () => {
		const { getByTestId } = renderOnSecondServer();
		const title = screen.getByRole('heading', { name: 'Dune: Part Two' });
		const status = getByTestId('stream-card-status');

		expect(status.contains(title)).toBe(false);
		expect(title.className).toContain('line-clamp-2');
		expect(title.className).not.toContain('truncate');
		// The badge row wraps on narrow screens as well as desktop instead of overflowing
		expect(status.className).toContain('flex-wrap');
		expect(status.className).not.toContain('flex-nowrap');
		expect(status.textContent).toContain('Playing');
	});

	it('omits redundant server-type prefix when the name already includes it and preserves it otherwise', () => {
		const { getByTestId, unmount } = renderOnSecondServer();
		const label = getByTestId('stream-card-status').querySelector(`[title="${longName}"]`);

		expect(label).not.toBeNull();
		expect(label?.className).toContain('truncate');
		expect(label?.textContent).toBe(longName);
		expect(getByTestId('stream-card-status').querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		unmount();

		// Server name without the server type retains the uppercase prefix
		serversStore.servers = [
			{
				id: 'srv-1',
				name: 'Living Room',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-2',
				name: longName,
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;
		const plexStream = {
			...makeStream('playing'),
			serverId: 'srv-1',
			serverType: 'plex',
			serverName: 'Living Room'
		};
		const livingRoomView = render(StreamCard, { props: { stream: plexStream } });
		expect(livingRoomView.getByTestId('stream-card-status').textContent).toContain('PLEX · Living Room');
	});

	it('shows the audio chain and transcode speed at every width with mono strictly on numeric tokens', () => {
		serversStore.reset();
		const stream = makeStream('playing');
		stream.technical = {
			...stream.technical,
			streamDecision: 'transcode',
			hwTranscode: true,
			audioCodec: 'truehd',
			transcodeAudioCodec: 'opus',
			transcodeSpeed: 2.6
		};
		render(StreamCard, { props: { stream } });

		const audio = screen.getByText('TRUEHD → OPUS');
		const speed = screen.getByTestId('stream-transcode-speed');
		expect(speed.textContent?.trim()).toBe('2.6x speed');
		expect(speed.className).toContain('font-sans');
		expect(speed.getAttribute('title')).toContain('>1.0x keeps ahead of playback');
		expect(speed.querySelector('.font-mono')?.textContent).toBe('2.6x');
		for (const chip of [audio, speed]) {
			expect(chip.className).not.toContain('hidden');
		}
	});

	it('renders Direct Stream for video-copy audio-only transcode and Audio Transcode for music tracks', () => {
		serversStore.reset();
		const movieAudioTranscode = makeStream('playing');
		movieAudioTranscode.technical = {
			...movieAudioTranscode.technical,
			streamDecision: 'transcode',
			videoDecision: 'direct_stream',
			audioDecision: 'transcode',
			hwTranscode: false,
			audioCodec: 'truehd',
			transcodeAudioCodec: 'aac'
		};
		const { unmount } = render(StreamCard, { props: { stream: movieAudioTranscode } });
		expect(screen.getByText('Direct Stream')).toBeTruthy();
		expect(screen.queryByText('SW Transcode')).toBeNull();
		expect(screen.getByText('TRUEHD → AAC')).toBeTruthy();
		unmount();

		const trackTranscode = makeStream('playing');
		trackTranscode.player = {
			name: 'iPhone',
			product: 'Plexamp',
			platform: 'iOS',
			location: 'wan'
		};
		trackTranscode.media = {
			...trackTranscode.media,
			mediaType: 'track',
			title: 'Resonance',
			grandparentTitle: 'HOME',
			parentTitle: 'Odyssey'
		};
		trackTranscode.technical = {
			streamDecision: 'transcode',
			videoDecision: null,
			audioDecision: 'transcode',
			hwTranscode: false,
			audioCodec: 'flac',
			transcodeAudioCodec: 'opus',
			bandwidthKbps: 320,
			throttled: false
		};
		render(StreamCard, { props: { stream: trackTranscode } });
		expect(screen.getByText('Audio Transcode')).toBeTruthy();
		expect(screen.queryByText('SW Transcode')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Resonance' })).toBeTruthy();
		expect(screen.getByText('HOME · Odyssey')).toBeTruthy();
		expect(screen.getByText('FLAC → OPUS')).toBeTruthy();
		expect(screen.queryByText(/HEVC|4K|1080P/)).toBeNull();
	});

	it('omits the raw Session ID from the stream card footer and does not apply hover-lift to the non-clickable card', () => {
		const { container } = render(StreamCard, { props: { stream: makeStream('playing') } });
		const article = container.querySelector('article');
		expect(article?.className).not.toContain('miru-card-hover');
		expect(container.textContent).not.toContain('Session plex-1');
		expect(container.textContent).not.toContain('plex-1');
	});

	it('renders GPU-composited scaleX progress bars and interpolates smoothly only when smoothLiveProgress is enabled', () => {
		const rafCallbacks: FrameRequestCallback[] = [];
		const cancelSpy = vi.fn();
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			rafCallbacks.push(cb);
			return rafCallbacks.length;
		});
		vi.stubGlobal('cancelAnimationFrame', cancelSpy);
		vi.spyOn(performance, 'now').mockReturnValue(1_000);

		// Disabled (smoothLiveProgress=false): uses scaleX from server progressPercent without scheduling rAF
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, smoothLiveProgress: false };
		const { container, unmount } = render(StreamCard, { props: { stream: makeStream('playing') } });
		const bar = container.querySelector<HTMLElement>('[data-progress-bar]');
		expect(bar?.style.transform).toBe('scaleX(0.45000)');
		expect(rafCallbacks).toHaveLength(0);
		unmount();

		// Default/Enabled (smoothLiveProgress=true): advances scaleX smoothly via rAF on playing streams
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, smoothLiveProgress: true, motionPreference: 'full' };
		const rendered = render(StreamCard, { props: { stream: makeStream('playing') } });
		const smoothBar = rendered.container.querySelector<HTMLElement>('[data-progress-bar]');
		expect(rafCallbacks.length).toBeGreaterThan(0);

		// Simulate +5 seconds elapsed -> (1_200_000 + 5_000) / 2_600_000 = 0.46346
		rafCallbacks[rafCallbacks.length - 1](6_000);
		expect(smoothBar?.style.transform).toBe('scaleX(0.46346)');
		const smoothTrack = rendered.getByRole('progressbar');
		expect(smoothTrack.className).toContain('miru-progress-video');
		expect(smoothTrack.getAttribute('data-progress-media')).toBe('video');
		expect(smoothTrack.getAttribute('data-progress-state')).toBe('playing');
		expect(smoothTrack.style.getPropertyValue('--miru-progress')).toBe('');
		const fxEl = smoothTrack.querySelector<HTMLElement>('[data-progress-fx]');
		const headEl = smoothTrack.querySelector<HTMLElement>('[data-progress-head]');
		expect(fxEl?.getAttribute('aria-hidden')).toBe('true');
		expect(headEl?.getAttribute('aria-hidden')).toBe('true');
		expect(fxEl?.style.transform).toBe('translate3d(-53.6538%, 0, 0)');
		expect(headEl?.style.transform).toBe('translate3d(-53.6538%, 0, 0)');

		rendered.unmount();
		expect(cancelSpy).toHaveBeenCalled();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		delete document.documentElement.dataset.motion;
		vi.restoreAllMocks();
	});

	it('restarts the smoothLiveProgress rAF loop after a >=15s gap when a fresh serverOffsetMs update arrives', async () => {
		const rafCallbacks: FrameRequestCallback[] = [];
		const cancelSpy = vi.fn();
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			rafCallbacks.push(cb);
			return rafCallbacks.length;
		});
		vi.stubGlobal('cancelAnimationFrame', cancelSpy);
		const nowSpy = vi.spyOn(performance, 'now').mockReturnValue(1_000);

		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, smoothLiveProgress: true, motionPreference: 'full' };
		const initial = makeStream('playing');
		const rendered = render(StreamCard, { props: { stream: initial } });
		const smoothBar = rendered.container.querySelector<HTMLElement>('[data-progress-bar]');
		expect(rafCallbacks).toHaveLength(1);

		// Simulate >= 15s gap without server update -> rAF stops scheduling new frames
		rafCallbacks[0](17_000);
		expect(rafCallbacks).toHaveLength(1);

		// Fresh SSE tick advances viewOffsetMs -> anchor effect must restart the rAF loop
		nowSpy.mockReturnValue(20_000);
		await rendered.rerender({
			stream: { ...initial, viewOffsetMs: 1_220_000, progressPercent: 46.9 }
		});
		expect(rafCallbacks).toHaveLength(2);

		// Next frame at +3s smoothly advances from the new anchor: (1_220_000 + 3_000) / 2_600_000 = 0.47038
		rafCallbacks[1](23_000);
		expect(smoothBar?.style.transform).toBe('scaleX(0.47038)');
		expect(rafCallbacks).toHaveLength(3);

		rendered.unmount();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		delete document.documentElement.dataset.motion;
		vi.restoreAllMocks();
	});

	it('emits high fetchpriority, intrinsic sizing, and canonical bucketed srcset on decorative active stream artwork', () => {
		const stream = makeStream('playing');
		stream.media.thumbUrl = '/api/v1/media/rk-1/thumb';
		const { container, rerender } = render(StreamCard, { props: { stream } });

		const posterButton = container.querySelector('button[aria-hidden="true"]');
		expect(posterButton).toBeTruthy();
		const poster = posterButton?.querySelector('img');
		expect(poster).toBeTruthy();
		expect(poster?.getAttribute('alt')).toBe('');
		expect(poster?.getAttribute('loading')).toBe('eager');
		expect(poster?.getAttribute('fetchpriority')).toBe('high');
		expect(poster?.getAttribute('width')).toBe('70');
		expect(poster?.getAttribute('height')).toBe('104');
		expect(poster?.getAttribute('sizes')).toBe('(min-width: 640px) 70px, 64px');
		expect(poster?.getAttribute('src')).toBe('/api/v1/media/rk-1/thumb?serverId=srv-1&w=160');
		expect(poster?.getAttribute('srcset')).toContain('w=160 160w');
		expect(poster?.getAttribute('srcset')).toContain('w=320 320w');

		const trackStream = makeStream('playing');
		trackStream.media = {
			...trackStream.media,
			mediaType: 'track',
			title: 'Resonance',
			grandparentTitle: 'HOME',
			parentTitle: 'Odyssey',
			thumbUrl: '/api/v1/media/rk-trk/thumb'
		};
		rerender({ stream: trackStream });
		const trackArt = container.querySelector('button[aria-hidden="true"] img');
		expect(trackArt?.getAttribute('width')).toBe('88');
		expect(trackArt?.getAttribute('height')).toBe('88');
		expect(trackArt?.getAttribute('sizes')).toBe('(min-width: 640px) 88px, 80px');
	});

	it('hides the Terminate button when the server declares supportsTermination=false', () => {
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
		serversStore.servers = [
			{
				id: 'srv-1',
				name: 'Live TV',
				serverType: 'dispatcharr',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: {
					supportsLibraries: false,
					supportsLibraryAccess: false,
					supportsUserRoster: false,
					supportsTermination: false,
					supportsRealtime: false,
					supportsDeepLinks: false,
					supportsMediaChildren: false,
					supportsMediaDetails: false,
					supportsPlaybackProgress: false,
					supportsUserIdentity: false,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['live_tv'],
					historyExportMode: 'NONE'
				}
			}
		];
		serversStore.loaded = true;

		render(StreamCard, { props: { stream: makeStream('playing'), onTerminate: vi.fn() } });
		expect(screen.queryByRole('button', { name: /terminate/i })).toBeNull();
		// supportsPlaybackProgress=false hides the progress bar; supportsUserIdentity=false hides user profile links
		expect(screen.queryByRole('progressbar')).toBeNull();
		expect(screen.queryByRole('link', { name: /Alice/i })).toBeNull();

		cleanup();
		serversStore.servers = [
			{
				...serversStore.servers[0],
				capabilities: {
					...serversStore.servers[0].capabilities!,
					supportsTermination: true,
					supportsPlaybackProgress: true,
					supportsUserIdentity: true
				}
			}
		];
		render(StreamCard, { props: { stream: makeStream('playing'), onTerminate: vi.fn() } });
		expect(screen.getByRole('button', { name: /terminate/i })).toBeTruthy();
		expect(screen.getByRole('progressbar')).toBeTruthy();
		expect(screen.getByRole('link', { name: /Alice/i })).toBeTruthy();

		serversStore.reset();
		authStore.principal = null;
	});

	it('styles Throttled neutrally while flagging slow (<1.0x) transcode speed with warning/danger and text cues', () => {
		const throttledStream = makeStream('playing');
		throttledStream.technical = {
			...throttledStream.technical,
			streamDecision: 'transcode',
			hwTranscode: true,
			throttled: true,
			transcodeSpeed: 0.0
		};
		const { unmount } = render(StreamCard, { props: { stream: throttledStream } });
		const throttledEl = screen.getByText(/Throttled/);
		expect(throttledEl.className).toContain('text-fg-secondary');
		expect(throttledEl.className).not.toContain('text-warning');
		unmount();

		const warnSlowStream = makeStream('playing');
		warnSlowStream.technical = {
			...warnSlowStream.technical,
			streamDecision: 'transcode',
			hwTranscode: false,
			throttled: false,
			transcodeSpeed: 0.9
		};
		const warnRendered = render(StreamCard, { props: { stream: warnSlowStream } });
		const warnEl = screen.getByTestId('stream-transcode-speed');
		expect(warnEl.textContent?.trim()).toBe('0.9x speed (slow)');
		expect(warnEl.className).toContain('text-warning');
		expect(warnEl.className).toContain('font-sans');
		warnRendered.unmount();

		const dangerSlowStream = makeStream('playing');
		dangerSlowStream.technical = {
			...dangerSlowStream.technical,
			streamDecision: 'transcode',
			hwTranscode: false,
			throttled: false,
			transcodeSpeed: 0.6
		};
		render(StreamCard, { props: { stream: dangerSlowStream } });
		const dangerEl = screen.getByTestId('stream-transcode-speed');
		expect(dangerEl.textContent?.trim()).toBe('0.6x speed (slow)');
		expect(dangerEl.className).toContain('text-danger');
	});

	it('links viewer identity to /users/[id] only for admins and to /profile for non-admin viewers', () => {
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
		const adminView = render(StreamCard, { props: { stream: makeStream('playing') } });
		expect(adminView.container.querySelector('a[href="/users/u-1"]')).toBeTruthy();
		adminView.unmount();

		authStore.principal = {
			accountId: 'acc-user',
			username: 'alice',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const userView = render(StreamCard, { props: { stream: makeStream('playing') } });
		expect(userView.container.querySelector('a[href="/users/u-1"]')).toBeNull();
		expect(userView.container.querySelector('a[href="/profile"]')).toBeTruthy();
		userView.unmount();

		authStore.principal = null;
	});

	it('surfaces paused duration (>=60s) and same-codec video transcode arrows inline while keeping container remux diffs inside Details', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const stream = makeStream('paused');
		stream.pausedDurationSec = 1_140;
		stream.technical = {
			...stream.technical,
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			hwTranscode: true,
			videoResolution: '4k',
			videoCodec: 'h264',
			transcodeVideoCodec: 'h264',
			container: 'mkv',
			transcodeContainer: 'mp4'
		};
		render(StreamCard, { props: { stream } });
		expect(screen.getByText('Paused · 19m')).toBeTruthy();
		expect(screen.getByText('4K H264 → H264')).toBeTruthy();
		expect(screen.queryByText('MKV → MP4')).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));
		expect(screen.getByTestId('stream-diagnostics').textContent).toContain('MKV → MP4');
	});

	it('crossfades with blur between playing and paused without remounting on paused-minute ticks', async () => {
		const el = document.createElement('span');
		delete document.documentElement.dataset.motion;
		const fullMotion = blurCrossfade(el, { duration: 320, delay: 45 });
		expect(fullMotion.duration).toBe(320);
		expect(fullMotion.delay).toBe(45);
		expect(fullMotion.css?.(0, 1)).toContain('blur(5.00px)');
		expect(fullMotion.css?.(1, 0)).toContain('blur(0.00px)');

		const pinnedExit = blurCrossfade(el, { duration: 240, pin: true });
		expect(pinnedExit.css?.(0.5, 0.5)).toContain('position: absolute; pointer-events: none;');

		document.documentElement.dataset.motion = 'reduced';
		const reducedEnter = blurCrossfade(el, { duration: 215, delay: 45 });
		expect(reducedEnter.duration).toBe(90);
		expect(reducedEnter.delay).toBe(0);
		expect(reducedEnter.css?.(0, 1)).toBe('opacity: 0;');

		const reducedExit = blurCrossfade(el, { duration: 120, pin: true });
		expect(reducedExit.duration).toBe(0);
		expect(reducedExit.delay).toBe(0);
		expect(reducedExit.css?.(0, 1)).toBe('position: absolute; pointer-events: none; opacity: 0;');
		delete document.documentElement.dataset.motion;

		const { rerender, container } = render(StreamCard, { props: { stream: makeStream('playing') } });
		const stateSlot = container.querySelector('[data-testid="stream-state-slot"]') as HTMLElement;
		expect(stateSlot.className).toContain('transition-[width]');
		const playingEl = container.querySelector('[data-testid="stream-state-badge"]') as HTMLElement;
		expect(playingEl.dataset.streamState).toBe('playing');

		await rerender({ stream: { ...makeStream('paused'), pausedDurationSec: 120 } });
		await waitFor(() => {
			const badges = container.querySelectorAll('[data-testid="stream-state-badge"]');
			expect(badges).toHaveLength(1);
			expect((badges[0] as HTMLElement).dataset.streamState).toBe('paused');
		});
		const pausedEl = container.querySelector('[data-testid="stream-state-badge"]') as HTMLElement;
		expect(pausedEl).not.toBe(playingEl);
		expect(pausedEl.textContent).toContain('Paused · 2m');

		// Updating paused duration while staying paused keeps the same badge node without re-crossfading
		await rerender({ stream: { ...makeStream('paused'), pausedDurationSec: 180 } });
		const pausedElAfterMinute = container.querySelector('[data-testid="stream-state-badge"]') as HTMLElement;
		expect(pausedElAfterMinute).toBe(pausedEl);
		expect(pausedElAfterMinute.textContent).toContain('Paused · 3m');

		// Resuming back to playing swaps cleanly back to playing
		await rerender({ stream: makeStream('playing') });
		await waitFor(() => {
			const badges = container.querySelectorAll('[data-testid="stream-state-badge"]');
			expect(badges).toHaveLength(1);
			expect((badges[0] as HTMLElement).dataset.streamState).toBe('playing');
		});
	});

	it('restores state slot width when bouncing playing -> buffering -> playing within the 120ms outro window', async () => {
		const originalOffsetWidth = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetWidth');
		const originalRO = globalThis.ResizeObserver;
		const observers = new Map<Element, ResizeObserverCallback>();

		globalThis.ResizeObserver = class MockResizeObserver {
			private cb: ResizeObserverCallback;
			constructor(cb: ResizeObserverCallback) {
				this.cb = cb;
			}
			observe(target: Element) {
				observers.set(target, this.cb);
			}
			unobserve(target: Element) {
				observers.delete(target);
			}
			disconnect() {
				for (const [el, cb] of observers) {
					if (cb === this.cb) observers.delete(el);
				}
			}
		} as unknown as typeof ResizeObserver;

		Object.defineProperty(HTMLElement.prototype, 'offsetWidth', {
			configurable: true,
			get() {
				const el = this as HTMLElement;
				if (el.dataset.testid !== 'stream-state-badge') return 0;
				const text = el.textContent ?? '';
				if (el.dataset.streamState === 'buffering' || text.includes('Buffering')) return 98;
				if (el.dataset.streamState === 'playing' || text.includes('Playing')) return 72;
				return 0;
			}
		});

		delete document.documentElement.dataset.motion;

		try {
			const { rerender, container } = render(StreamCard, { props: { stream: makeStream('playing') } });
			const stateSlot = container.querySelector('[data-testid="stream-state-slot"]') as HTMLElement;
			const playingEl = container.querySelector('[data-testid="stream-state-badge"]') as HTMLElement;
			expect(playingEl.dataset.streamState).toBe('playing');
			expect(stateSlot.style.width).toBe('72px');

			// Switch to wider buffering badge (starts 120ms outro on playingEl)
			await rerender({ stream: makeStream('buffering') });
			const bufferingEl = container.querySelector('[data-stream-state="buffering"]') as HTMLElement;
			expect(bufferingEl).toBeTruthy();
			expect(container.querySelectorAll('[data-testid="stream-state-badge"]')).toHaveLength(2);
			expect(stateSlot.style.width).toBe('98px');

			// Bounce back to playing before the 120ms outro completes so Svelte resumes playingEl in place
			await rerender({ stream: makeStream('playing') });
			expect(container.querySelector('[data-stream-state="playing"]')).toBe(playingEl);
			expect(stateSlot.style.width).toBe('72px');

			// An outroing buffering badge firing ResizeObserver must not overwrite the active playing width
			observers.get(bufferingEl)?.([], {} as ResizeObserver);
			expect(stateSlot.style.width).toBe('72px');

			// After buffering finishes exiting, playingEl and 72px width remain intact
			await waitFor(() => {
				expect(container.querySelectorAll('[data-testid="stream-state-badge"]')).toHaveLength(1);
			});
			expect(container.querySelector('[data-testid="stream-state-badge"]')).toBe(playingEl);
			expect(stateSlot.style.width).toBe('72px');
			expect(observers.has(bufferingEl)).toBe(false);
		} finally {
			if (originalOffsetWidth) {
				Object.defineProperty(HTMLElement.prototype, 'offsetWidth', originalOffsetWidth);
			} else {
				delete (HTMLElement.prototype as { offsetWidth?: number }).offsetWidth;
			}
			globalThis.ResizeObserver = originalRO;
		}
	});

	it('updates state slot width via ResizeObserver on paused duration changes and recovers from 0px hidden mount', async () => {
		const originalOffsetWidth = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetWidth');
		const originalRO = globalThis.ResizeObserver;
		const observers = new Map<Element, ResizeObserverCallback>();
		let currentPausedWidth = 0;

		globalThis.ResizeObserver = class MockResizeObserver {
			private cb: ResizeObserverCallback;
			constructor(cb: ResizeObserverCallback) {
				this.cb = cb;
			}
			observe(target: Element) {
				observers.set(target, this.cb);
			}
			unobserve(target: Element) {
				observers.delete(target);
			}
			disconnect() {
				for (const [el, cb] of observers) {
					if (cb === this.cb) observers.delete(el);
				}
			}
		} as unknown as typeof ResizeObserver;

		Object.defineProperty(HTMLElement.prototype, 'offsetWidth', {
			configurable: true,
			get() {
				const el = this as HTMLElement;
				if (el.dataset.testid !== 'stream-state-badge') return 0;
				return currentPausedWidth;
			}
		});

		try {
			const { rerender, container } = render(StreamCard, {
				props: { stream: { ...makeStream('paused'), pausedDurationSec: 0, currentPausedDurationSec: 0 } }
			});
			const stateSlot = container.querySelector('[data-testid="stream-state-slot"]') as HTMLElement;
			const pausedEl = container.querySelector('[data-testid="stream-state-badge"]') as HTMLElement;
			expect(pausedEl.dataset.streamState).toBe('paused');
			// Initial hidden-tab 0px measurement leaves width unset instead of collapsing to 0px
			expect(stateSlot.style.width).toBe('');

			// Tab becomes visible: ResizeObserver measures initial "Paused" width
			currentPausedWidth = 64;
			observers.get(pausedEl)?.([], {} as ResizeObserver);
			await tick();
			expect(stateSlot.style.width).toBe('64px');

			// Duration tick keeps the same paused badge node and expands slot via ResizeObserver
			await rerender({
				stream: { ...makeStream('paused'), pausedDurationSec: 60, currentPausedDurationSec: 60 }
			});
			expect(container.querySelector('[data-testid="stream-state-badge"]')).toBe(pausedEl);
			expect(pausedEl.textContent?.trim()).toBe('Paused · 1m');
			currentPausedWidth = 102;
			observers.get(pausedEl)?.([], {} as ResizeObserver);
			await tick();
			expect(stateSlot.style.width).toBe('102px');
		} finally {
			if (originalOffsetWidth) {
				Object.defineProperty(HTMLElement.prototype, 'offsetWidth', originalOffsetWidth);
			} else {
				delete (HTMLElement.prototype as { offsetWidth?: number }).offsetWidth;
			}
			globalThis.ResizeObserver = originalRO;
		}
	});

	it('restarts the paused badge counter from 0 on a subsequent pause using currentPausedDurationSec', async () => {
		const { rerender, container } = render(StreamCard, {
			props: {
				stream: {
					...makeStream('paused'),
					pausedDurationSec: 300,
					currentPausedDurationSec: 300
				}
			}
		});
		expect(container.querySelector('[data-testid="stream-state-badge"]')?.textContent?.trim()).toBe('Paused · 5m');

		// Resume playback (cumulative stays 300, current pause resets to 0)
		await rerender({
			stream: {
				...makeStream('playing'),
				pausedDurationSec: 300,
				currentPausedDurationSec: 0
			}
		});
		await waitFor(() => {
			const badges = container.querySelectorAll('[data-testid="stream-state-badge"]');
			expect(badges).toHaveLength(1);
			expect((badges[0] as HTMLElement).dataset.streamState).toBe('playing');
		});

		// Pause again: cumulative is still 300s, but currentPausedDurationSec restarts at 0 (<60s hides duration)
		await rerender({
			stream: {
				...makeStream('paused'),
				pausedDurationSec: 300,
				currentPausedDurationSec: 0
			}
		});
		await waitFor(() => {
			const badges = container.querySelectorAll('[data-testid="stream-state-badge"]');
			expect(badges).toHaveLength(1);
			expect((badges[0] as HTMLElement).dataset.streamState).toBe('paused');
		});
		expect(container.querySelector('[data-testid="stream-state-badge"]')?.textContent?.trim()).toBe('Paused');

		// After 60s of the second pause, badge counts up from 1m (not 6m)
		await rerender({
			stream: {
				...makeStream('paused'),
				pausedDurationSec: 360,
				currentPausedDurationSec: 60
			}
		});
		expect(container.querySelector('[data-testid="stream-state-badge"]')?.textContent?.trim()).toBe('Paused · 1m');
	});

	it('deduplicates player name and platform when identical or already included', () => {
		const chromeStream = makeStream('playing');
		chromeStream.player = { ...chromeStream.player, name: 'Chrome', platform: 'Chrome', product: 'Plex Web' };
		const first = render(StreamCard, { props: { stream: chromeStream } });
		expect(first.container.textContent).not.toContain('Chrome · Chrome');
		expect(first.container.textContent).toContain('Chrome');
		first.unmount();

		const plexWebStream = makeStream('playing');
		plexWebStream.player = {
			...plexWebStream.player,
			name: 'Plex Web (Chrome)',
			platform: 'Chrome',
			product: 'Plex Web'
		};
		const second = render(StreamCard, { props: { stream: plexWebStream } });
		expect(second.container.textContent).not.toContain('Plex Web (Chrome) · Chrome');
		expect(second.container.textContent).toContain('Plex Web (Chrome)');
		second.unmount();
	});

	it('renders 0.0x stalled transcode speed in danger, highlights the card, and omits live glow', () => {
		const stalled = makeStream('playing');
		stalled.technical = {
			...stalled.technical,
			streamDecision: 'transcode',
			hwTranscode: false,
			throttled: false,
			transcodeSpeed: 0
		};
		const { container } = render(StreamCard, { props: { stream: stalled } });
		const speedEl = screen.getByTestId('stream-transcode-speed');
		expect(speedEl.textContent?.trim()).toBe('0.0x speed (stalled)');
		expect(speedEl.className).toContain('text-danger');
		const article = container.querySelector('article');
		expect(article?.className).not.toContain('stream-card-live');
		expect(article?.className).toContain('border-danger/70');
	});

	it('spans the technical strip full width, moves nominal buffer into Details, surfaces inline buffer only when buffering or slow, and wraps IPv6 addresses', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const stream = makeStream('playing');
		stream.player = { ...stream.player, ipAddress: '2001:0db8:85a3:0000:0000:8a2e:0370:7334' };
		stream.technical = {
			...stream.technical,
			streamDecision: 'transcode',
			hwTranscode: true,
			videoResolution: '1080',
			container: 'mkv',
			transcodeContainer: 'mp4',
			transcodeProgress: 68,
			throttled: true
		};
		const { container, rerender } = render(StreamCard, { props: { stream } });

		const article = container.querySelector('article')!;
		const topGrid = screen.getByTestId('stream-card-top');
		const techStrip = screen.getByTestId('stream-card-tech');
		// Responsive technical strip spans full width on mobile and anchors to the bottom of the poster column on desktop
		expect(techStrip.parentElement).toBe(topGrid);
		expect(techStrip.className).toContain('col-span-2');
		expect(techStrip.className).toContain('sm:col-span-1');
		expect(techStrip.className).toContain('sm:self-end');
		// No standalone middle-dot flex children that can orphan on wrap
		const directDotChildren = Array.from(techStrip.children).filter(
			(el) => el.textContent?.trim() === '·'
		);
		expect(directDotChildren).toHaveLength(0);

		expect(screen.getByText('1080P HEVC')).toBeTruthy();
		// Nominal buffer percentage stays out of the collapsed technical strip
		expect(screen.queryByTestId('stream-inline-buffer')).toBeNull();
		const bufferBar = container.querySelector('[data-buffer-bar]');
		expect(bufferBar).toBeTruthy();
		expect(bufferBar?.className).toContain('bg-buffer-bar');
		expect(bufferBar?.className).not.toContain('bg-accent/65');
		expect(bufferBar?.className).not.toContain('dark:bg-accent/75');
		const progressbar = screen.getByRole('progressbar');
		expect(progressbar.getAttribute('aria-valuetext')).toContain('transcoder buffered to 68%');

		const detailsBtn = screen.getByRole('button', { name: 'Details for Dune: Part Two' });
		expect(detailsBtn.className).toContain('min-h-11');
		expect(detailsBtn.className).toContain('sm:min-h-7');
		expect(screen.queryByTestId('stream-diagnostics')).toBeNull();
		await fireEvent.click(detailsBtn);

		const diag = screen.getByTestId('stream-diagnostics');
		expect(diag.parentElement).toBe(article);
		expect(diag.textContent).toContain('2001:0db8:85a3:0000:0000:8a2e:0370:7334');
		const ipDd = screen.getByText('2001:0db8:85a3:0000:0000:8a2e:0370:7334');
		expect(ipDd.className).toContain('wrap-anywhere');
		expect(diag.textContent).toContain('MKV → MP4');
		expect(diag.textContent).toContain('68%');
		expect(diag.textContent).toContain('pre-transcoded ahead');
		expect(diag.textContent).toContain('buffered ahead of playback');

		// When buffering or transcoding < 1.0x, Buffer % surfaces inline on the technical strip
		await rerender({
			stream: {
				...stream,
				state: 'buffering',
				technical: { ...stream.technical, throttled: false, transcodeSpeed: 0.7 }
			}
		});
		const inlineBuf = screen.getByTestId('stream-inline-buffer');
		expect(inlineBuf.textContent?.trim()).toBe('Buffer 68%');
		expect(inlineBuf.className).toContain('font-sans');
		expect(inlineBuf.querySelector('.font-mono')?.textContent).toBe('68%');
	});

	it('renders Video decision, Audio decision, Started timestamp, and plain-language transcode speed hint inside Details', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const stream = makeStream('playing');
		stream.technical = {
			...stream.technical,
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			audioDecision: 'direct_play',
			hwTranscode: true,
			throttled: false,
			transcodeSpeed: 4.2,
			transcodeProgress: 78
		};
		render(StreamCard, { props: { stream } });

		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));
		expect(screen.getByTestId('stream-diagnostics-video').textContent?.trim()).toBe('HW Transcode');
		expect(screen.getByTestId('stream-diagnostics-audio').textContent?.trim()).toBe('Direct Play');
		const startedEl = screen.getByTestId('stream-diagnostics-started');
		expect(startedEl.querySelector('time')?.getAttribute('datetime')).toBe(
			new Date(stream.startedAtMs).toISOString()
		);
		expect(screen.getByTestId('stream-diagnostics-speed-hint').textContent).toContain(
			'>1.0x keeps ahead of playback'
		);
	});

	it('disables Terminate when offline and changes the button to Send again with inline status when overdue', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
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
		const onTerminate = vi.fn();
		const onResendTerminate = vi.fn();
		const stream = makeStream('playing');

		const offlineView = render(StreamCard, {
			props: { stream, offline: true, onTerminate }
		});
		expect(screen.getByRole('button', { name: 'Terminate' })).toHaveProperty('disabled', true);
		offlineView.unmount();

		render(StreamCard, {
			props: {
				stream,
				onTerminate,
				onResendTerminate,
				terminationNotice: { overdue: true, reason: 'Maintenance' }
			}
		});
		const inlineStatus = screen.getByTestId('stream-card-termination-status');
		expect(inlineStatus.getAttribute('role')).toBe('alert');
		expect(inlineStatus.textContent).toContain('Still active');
		expect(screen.queryByRole('button', { name: 'Terminate' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Send again' }));
		expect(onResendTerminate).toHaveBeenCalledWith(stream, 'Maintenance');
		authStore.principal = null;
	});

	it('renders full IPv6 addresses in expandable diagnostics with wrapping instead of truncation or overflow', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const ipv6 = '2001:0db8:85a3:0000:0000:8a2e:0370:7334';
		const stream = makeStream('playing');
		stream.player = { ...stream.player, location: 'wan', ipAddress: ipv6 };

		render(StreamCard, { props: { stream } });

		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));

		const addressEl = screen.getByTestId('stream-diagnostics-address');
		expect(addressEl.textContent?.trim()).toBe(ipv6);
		expect(addressEl.className).toContain('min-w-0');
		expect(addressEl.className).toContain('wrap-anywhere');
		expect(addressEl.className).not.toContain('truncate');
		expect(addressEl.parentElement?.className).toContain('min-w-0');
	});

	it('distills nominal chrome, omits duplicate Client and Direct Play diagnostics, and flattens the Details drawer', async () => {
		const { fireEvent } = await import('@testing-library/svelte');
		const stream = makeStream('playing');
		stream.player = {
			name: 'Silo Web 0.0.1',
			product: 'Silo Web 0.0.1',
			platform: 'Linux Web',
			location: 'lan',
			ipAddress: '192.168.1.244'
		};
		stream.technical = {
			...stream.technical,
			streamDecision: 'direct_play',
			videoDecision: 'direct_play',
			audioDecision: 'direct_play',
			container: 'mkv'
		};

		const { container } = render(StreamCard, { props: { stream } });

		// Playing stays a consistent StatusBadge pill alongside Paused/Buffering/Stale
		const stateBadge = screen.getByTestId('stream-state-badge');
		expect(stateBadge.textContent?.trim()).toBe('Playing');
		expect(stateBadge.querySelector('[data-badge="status"]')).toBeTruthy();

		// Nominal LAN omits the filled pill box; WAN keeps its warm pill
		const network = screen.getByTestId('stream-network');
		expect(network.className).not.toContain('bg-elevated');
		expect(network.className).not.toContain('bg-primary-soft');

		// Progress footer drops redundant visual percentage (still exposed via progressbar ARIA)
		const progressbar = screen.getByRole('progressbar');
		expect(progressbar.getAttribute('aria-valuenow')).toBe('46');
		expect(container.textContent).not.toContain('46%');
		expect(container.textContent).not.toContain('45%');

		// Expanded Details is hairline-divided (no nested card fill) and omits duplicate Client + redundant Direct Play rows
		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));
		const diag = screen.getByTestId('stream-diagnostics');
		expect(diag.className).toContain('border-t');
		expect(diag.className).not.toContain('bg-elevated/70');
		expect(diag.textContent).not.toContain('Client');
		expect(screen.queryByTestId('stream-diagnostics-video')).toBeNull();
		expect(screen.queryByTestId('stream-diagnostics-audio')).toBeNull();
		expect(diag.textContent).toContain('192.168.1.244');
		expect(diag.textContent).toContain('MKV');

		// Collapsing Details cleanly unmounts after the modalBanner disclosure transition
		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));
		await waitFor(() => expect(screen.queryByTestId('stream-diagnostics')).toBeNull());

		// WAN retains its warm pill and Client renders when product differs from the header player label
		cleanup();
		const wanStream = makeStream('playing');
		wanStream.player = {
			name: 'Living Room TV',
			product: 'Plex for Apple TV',
			platform: 'tvOS',
			location: 'wan',
			ipAddress: '203.0.113.10'
		};
		render(StreamCard, { props: { stream: wanStream } });
		expect(screen.getByTestId('stream-network').className).toContain('bg-primary-soft');
		await fireEvent.click(screen.getByRole('button', { name: 'Details for Dune: Part Two' }));
		expect(screen.getByTestId('stream-diagnostics').textContent).toContain('Plex for Apple TV · tvOS');
	});

	it('choreographs staggeredDisclosure so details opacity leads before height expands and falls back under reduced motion', () => {
		const el = document.createElement('dl');
		el.getBoundingClientRect = () =>
			({
				height: 60,
				width: 400,
				top: 0,
				left: 0,
				bottom: 60,
				right: 400,
				x: 0,
				y: 0,
				toJSON: () => ({})
			}) as DOMRect;
		delete document.documentElement.dataset.motion;

		const enter = staggeredDisclosure(el, { direction: 'in', duration: 280, heightDelayMs: 60 });
		expect(enter.duration).toBe(280);
		// At 60ms (t=60/280): opacity has already led in while height is still holding near 0 before accelerating
		const leadT = 60 / 280;
		const earlyCss = enter.css?.(leadT, 1 - leadT) ?? '';
		const earlyHeight = Number(/height: ([0-9.]+)px/.exec(earlyCss)?.[1] ?? NaN);
		const earlyOpacity = Number(/opacity: ([0-9.]+)/.exec(earlyCss)?.[1] ?? NaN);
		expect(earlyOpacity).toBeGreaterThan(0.65);
		expect(earlyHeight).toBeLessThan(3);

		// At t=1: settled cleanly at full height and opacity
		const endCss = enter.css?.(1, 0) ?? '';
		expect(endCss).toContain('height: 60.00px');
		expect(endCss).toContain('opacity: 1.0000');

		// Reduced motion degrades to opacity-only without animating height
		document.documentElement.dataset.motion = 'reduced';
		const reducedEnter = staggeredDisclosure(el, { direction: 'in', duration: 260 });
		expect(reducedEnter.duration).toBe(90);
		expect(reducedEnter.css?.(0.5, 0.5)).toBe('opacity: 0.5;');
		delete document.documentElement.dataset.motion;
	});

	it('renders unbounded Dispatcharr Live TV with LIVE badge, elapsed watching timer, channel-primary title, and capability gates', () => {
		const liveStream: ActiveStreamDto = {
			...makeStream('playing'),
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			serverName: 'Dispatcharr',
			user: {
				id: 'u-tivimate',
				username: 'TiviMate',
				displayName: 'TiviMate',
				avatarUrl: null,
				anonymous: true
			},
			media: {
				ratingKey: 'channel:espn',
				mediaType: 'live_tv',
				title: 'SportsCenter',
				grandparentTitle: 'ESPN HD',
				thumbUrl: '/api/v1/media/channel%3Aespn/thumb?serverId=srv-disp',
				durationMs: 0
			},
			player: {
				name: 'TiviMate',
				product: 'TiviMate',
				platform: 'Android TV',
				location: 'lan',
				ipAddress: '192.168.1.50'
			},
			viewOffsetMs: 0,
			progressPercent: 0,
			startedAtMs: Date.now() - 14 * 60_000
		};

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
		const onTerminate = vi.fn();

		const { container } = render(StreamCard, { props: { stream: liveStream, onTerminate } });

		// Channel-primary heading without interactive MediaDetailsModal button (supportsMediaDetails=false)
		const channelHeading = screen.getByRole('heading', { name: 'ESPN HD' });
		expect(channelHeading).toBeTruthy();
		expect(screen.getByText('SportsCenter')).toBeTruthy();
		expect(channelHeading.closest('button')).toBeNull();

		// LIVE status badge uses semantic success tone with pulse and elapsed watching footer separates sans label from mono duration
		const liveBadge = screen.getByTestId('stream-state-badge');
		expect(liveBadge.textContent?.trim()).toBe('LIVE');
		expect(liveBadge.querySelector('[data-badge="status"]')?.className).toContain('bg-success-soft');
		expect(liveBadge.querySelector('[data-badge="status"]')?.className).toContain('text-success');
		expect(liveBadge.querySelector('.animate-ping-ring')).toBeTruthy();
		expect(screen.queryByRole('progressbar')).toBeNull();
		const elapsedWatching = screen.getByTestId('stream-elapsed-watching');
		expect(elapsedWatching.className).toContain('font-sans');
		expect(elapsedWatching.textContent?.trim()).toMatch(/Watching \d+m/);
		expect(elapsedWatching.querySelector('.font-mono')?.textContent?.trim()).toMatch(/\d+m/);
		// Dispatcharr supports per-client stream termination (POST /proxy/ts/stop_client/{channel_id})
		expect(screen.getByRole('button', { name: 'Terminate' })).toBeTruthy();

		// Anonymous synthetic user renders plain label without /users/ link or duplicate "TiviMate · TiviMate"
		expect(container.querySelector('a[href*="/users/"]')).toBeNull();
		expect(container.textContent).not.toContain('TiviMate · TiviMate');
		// Channel logo loading placeholder uses Live TV Radio icon instead of Music note
		const placeholder = container.querySelector('[data-poster-placeholder]');
		expect(placeholder?.getAttribute('data-placeholder-kind')).toBe('live_tv');
		authStore.principal = null;
	});

	it('freezes the Live TV elapsed watching counter at lastSeenAtMs when stale even as clock.now advances', async () => {
		const startedAtMs = 1_700_000_000_000;
		const lastSeenAtMs = startedAtMs + 14 * 60_000;
		const prevClockNow = clock.now;
		clock.now = lastSeenAtMs + 2 * 60_000;

		try {
			const liveStream: ActiveStreamDto = {
				...makeStream('playing'),
				serverId: 'srv-disp',
				serverType: 'dispatcharr',
				serverName: 'Dispatcharr',
				media: {
					ratingKey: 'channel:espn',
					mediaType: 'live_tv',
					title: 'SportsCenter',
					grandparentTitle: 'ESPN HD',
					thumbUrl: null,
					durationMs: 0
				},
				viewOffsetMs: 0,
				progressPercent: 0,
				startedAtMs,
				lastSeenAtMs
			};

			render(StreamCard, { props: { stream: liveStream, stale: true } });
			expect(screen.getByTestId('stream-elapsed-watching').textContent?.trim()).toBe('Watching 14m');

			// Advancing the shared clock by 30 minutes must NOT advance the stale watching duration
			clock.now = lastSeenAtMs + 30 * 60_000;
			await tick();
			expect(screen.getByTestId('stream-elapsed-watching').textContent?.trim()).toBe('Watching 14m');
		} finally {
			clock.now = prevClockNow;
		}
	});

	it('renders EPG-backed Plex Live TV with LIVE badge and EPG progress bar when durationMs > 0', () => {
		const plexLive: ActiveStreamDto = {
			...makeStream('playing'),
			serverId: 'srv-plex',
			serverType: 'plex',
			serverName: 'Home Plex',
			media: {
				ratingKey: 'live-epg-1',
				mediaType: 'live_tv',
				title: 'Evening News',
				grandparentTitle: 'NHK General',
				thumbUrl: '/api/v1/media/live-epg-1/thumb?serverId=srv-plex',
				durationMs: 3_600_000
			},
			viewOffsetMs: 1_800_000,
			progressPercent: 50
		};

		render(StreamCard, { props: { stream: plexLive } });

		expect(screen.getByTestId('stream-state-badge').textContent?.trim()).toBe('LIVE');
		expect(screen.getByRole('heading', { name: 'NHK General' })).toBeTruthy();
		expect(screen.getByText('Evening News')).toBeTruthy();
		const bar = screen.getByRole('progressbar');
		expect(bar.getAttribute('aria-valuenow')).toBe('50');
	});

	it('omits COPY from codec chains, warns on borderline 1.0x SW transcodes, places Details in Live TV footers without Live prefix, and uses hollow ring for audio transcode', () => {
		const remuxStream = makeStream('playing');
		remuxStream.technical = {
			...remuxStream.technical,
			streamDecision: 'direct_stream',
			videoDecision: 'direct_stream',
			videoResolution: '4k',
			videoCodec: 'hevc',
			transcodeVideoCodec: 'copy',
			audioCodec: 'eac3',
			transcodeAudioCodec: 'copy'
		};
		const remuxView = render(StreamCard, { props: { stream: remuxStream } });
		expect(remuxView.container.textContent).toContain('4K HEVC');
		expect(remuxView.container.textContent).not.toContain('COPY');
		remuxView.unmount();

		const borderlineSw = makeStream('playing');
		borderlineSw.technical = {
			...borderlineSw.technical,
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			hwTranscode: false,
			throttled: false,
			transcodeSpeed: 1.0
		};
		const swView = render(StreamCard, { props: { stream: borderlineSw } });
		expect(swView.container.querySelector('article')?.className).toContain('border-sw-transcode/50');
		expect(screen.getByTestId('stream-transcode-speed').className).toContain('text-warning');
		swView.unmount();

		const liveStream: ActiveStreamDto = {
			...makeStream('playing'),
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			serverName: 'Mock Dispatcharr',
			media: {
				ratingKey: 'channel:cnn',
				mediaType: 'live_tv',
				title: 'Breaking News',
				grandparentTitle: 'CNN HD',
				durationMs: 0
			},
			startedAtMs: Date.now() - 25 * 60_000
		};
		const liveView = render(StreamCard, { props: { stream: liveStream } });
		const techStrip = screen.getByTestId('stream-card-tech');
		const detailsBtn = screen.getByRole('button', { name: 'Details for CNN HD' });
		expect(techStrip.contains(detailsBtn)).toBe(false);
		expect(screen.getByTestId('stream-elapsed-watching').parentElement?.textContent?.trim()).toMatch(
			/^Watching \d+m$/
		);
		liveView.unmount();
	});
});
