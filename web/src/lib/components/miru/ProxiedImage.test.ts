import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { authStore } from '$stores/auth.svelte';
import { clearRouteCache } from '$lib/routeCache';
import ProxiedImage from './ProxiedImage.svelte';

describe('ProxiedImage', () => {
	beforeEach(() => {
		clearRouteCache();
	});

	afterEach(() => {
		clearRouteCache();
		cleanup();
	});
	it('renders avatar proxy URL and reveals image on load while showing initial until ready', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-1/avatar',
				alt: 'Alex Kerr',
				fallbackLabel: 'Alex Kerr',
				variant: 'avatar',
				class: 'h-10 w-10'
			}
		});

		const img = screen.getByRole('img', { name: 'Alex Kerr' }) as HTMLImageElement;
		expect(img.getAttribute('src')).toBe('/api/v1/users/u-1/avatar');
		expect(img.className).toContain('opacity-0');
		expect(container.textContent).toContain('AK');

		await fireEvent.load(img);
		expect(img.className).toContain('opacity-100');
		expect(container.querySelector('span[aria-hidden="true"]')).toBeNull();
	});

	it('falls back cleanly to initials when avatar image fails to load', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-missing/avatar',
				alt: 'Yuki Tanaka',
				fallbackLabel: 'Yuki Tanaka',
				variant: 'avatar'
			}
		});

		const img = screen.getByRole('img', { name: 'Yuki Tanaka' });
		await fireEvent.error(img);

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.textContent?.trim()).toBe('YT');
	});

	it('falls back to initials when an avatar returns a 1x1 transparent placeholder', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-jellyfin/avatar',
				alt: 'Maya Lin',
				fallbackLabel: 'Maya Lin',
				variant: 'avatar'
			}
		});

		const img = screen.getByRole('img', { name: 'Maya Lin' }) as HTMLImageElement;
		Object.defineProperty(img, 'naturalWidth', { value: 1, configurable: true });
		Object.defineProperty(img, 'naturalHeight', { value: 1, configurable: true });
		await fireEvent.load(img);

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.textContent?.trim()).toBe('ML');
	});

	it('blocks non-proxy external URLs and renders initials fallback', () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: 'https://plex.tv/users/raw/avatar?X-Plex-Token=secret',
				alt: 'Blocked User',
				fallbackLabel: 'Blocked User',
				variant: 'avatar'
			}
		});

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.textContent?.trim()).toBe('BU');
	});

	it('renders initial fallback when src is null', () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'Guest',
				fallbackLabel: 'Guest',
				variant: 'avatar'
			}
		});

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.textContent?.trim()).toBe('G');
	});

	it('renders poster fallback when poster image fails or is missing', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/42/thumb',
				alt: 'Spirited Away',
				fallbackLabel: 'Spirited Away',
				variant: 'poster'
			}
		});

		const img = screen.getByRole('img', { name: 'Spirited Away' });
		expect(img.getAttribute('src')).toBe('/api/v1/media/42/thumb?w=320');
		await fireEvent.error(img);

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.textContent).toContain('Spirited Away');
	});

	it('quantizes poster width requests across canonical server buckets, emits srcset/sizes, and preserves explicit dimensions', () => {
		const { rerender } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/42/thumb',
				serverId: 'srv-1',
				alt: 'Poster',
				variant: 'poster',
				width: 120
			}
		});
		const poster120 = screen.getByRole('img', { name: 'Poster' });
		expect(poster120.getAttribute('src')).toBe('/api/v1/media/42/thumb?serverId=srv-1&w=160');
		expect(poster120.getAttribute('srcset')).toBe(
			[
				'/api/v1/media/42/thumb?serverId=srv-1&w=160 160w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=320 320w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=640 640w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=960 960w'
			].join(', ')
		);
		expect(poster120.getAttribute('sizes')).toBe('120px');
		expect(poster120.getAttribute('width')).toBe('120');
		expect(poster120.getAttribute('height')).toBe('180');

		rerender({
			src: '/api/v1/media/42/thumb',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 240,
			sizes: '(min-width: 1024px) 180px, 50vw'
		});
		const poster240 = screen.getByRole('img', { name: 'Poster' });
		expect(poster240.getAttribute('src')).toBe('/api/v1/media/42/thumb?serverId=srv-1&w=320');
		expect(poster240.getAttribute('sizes')).toBe('(min-width: 1024px) 180px, 50vw');

		rerender({
			src: '/api/v1/media/42/thumb',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 480
		});
		expect(screen.getByRole('img', { name: 'Poster' }).getAttribute('src')).toBe(
			'/api/v1/media/42/thumb?serverId=srv-1&w=640'
		);

		rerender({
			src: '/api/v1/media/42/art',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 800,
			aspect: 'backdrop'
		});
		const backdrop = screen.getByRole('img', { name: 'Poster' });
		expect(backdrop.getAttribute('src')).toBe('/api/v1/media/42/art?serverId=srv-1&w=960');
		expect(backdrop.getAttribute('srcset')).toBe(
			[
				'/api/v1/media/42/art?serverId=srv-1&w=640 640w',
				'/api/v1/media/42/art?serverId=srv-1&w=960 960w',
				'/api/v1/media/42/art?serverId=srv-1&w=1280 1280w'
			].join(', ')
		);
		expect(backdrop.getAttribute('width')).toBe('800');
		expect(backdrop.getAttribute('height')).toBe('450');

		rerender({
			src: '/api/v1/media/42/thumb?h=200',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 160
		});
		const explicit = screen.getByRole('img', { name: 'Poster' });
		expect(explicit.getAttribute('src')).toBe('/api/v1/media/42/thumb?h=200&serverId=srv-1');
		expect(explicit.getAttribute('srcset')).toBeNull();
		expect(explicit.getAttribute('sizes')).toBeNull();
	});

	it('pairs eager loading with fetchpriority="high", keeps lazy grids unprioritized, and supports intrinsic aspect ratios', () => {
		const { rerender } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/42/thumb',
				alt: 'Lazy Poster',
				variant: 'poster',
				width: 160,
				aspect: 'square'
			}
		});
		const lazyImg = screen.getByRole('img', { name: 'Lazy Poster' });
		expect(lazyImg.getAttribute('loading')).toBe('lazy');
		expect(lazyImg.getAttribute('decoding')).toBe('async');
		expect(lazyImg.getAttribute('fetchpriority')).toBeNull();
		expect(lazyImg.getAttribute('width')).toBe('160');
		expect(lazyImg.getAttribute('height')).toBe('160');

		rerender({
			src: '/api/v1/media/42/thumb',
			alt: 'Eager Hero',
			variant: 'poster',
			width: 102,
			height: 152,
			eager: true
		});
		const eagerImg = screen.getByRole('img', { name: 'Eager Hero' });
		expect(eagerImg.getAttribute('loading')).toBe('eager');
		expect(eagerImg.getAttribute('fetchpriority')).toBe('high');
		expect(eagerImg.getAttribute('width')).toBe('102');
		expect(eagerImg.getAttribute('height')).toBe('152');

		rerender({
			src: '/api/v1/media/42/thumb',
			alt: 'Eager Auto',
			variant: 'poster',
			eager: true,
			fetchpriority: 'auto'
		});
		expect(screen.getByRole('img', { name: 'Eager Auto' }).getAttribute('fetchpriority')).toBe('auto');

		rerender({
			src: '/api/v1/users/u-1/avatar',
			alt: 'Avatar',
			variant: 'avatar',
			width: 56,
			height: 56,
			eager: true,
			fetchpriority: undefined
		});
		const avatarImg = screen.getByRole('img', { name: 'Avatar' });
		expect(avatarImg.getAttribute('width')).toBe('56');
		expect(avatarImg.getAttribute('height')).toBe('56');
		expect(avatarImg.getAttribute('fetchpriority')).toBe('high');
		expect(avatarImg.getAttribute('srcset')).toBeNull();
	});

	it('resets failed/loaded state when serverId changes on the same src', async () => {
		const { rerender } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/42/thumb',
				serverId: 'srv-1',
				alt: 'Spirited Away',
				fallbackLabel: 'Spirited Away',
				variant: 'avatar'
			}
		});

		const firstImg = screen.getByRole('img', { name: 'Spirited Away' }) as HTMLImageElement;
		expect(firstImg.getAttribute('src')).toBe('/api/v1/media/42/thumb?serverId=srv-1');
		await fireEvent.error(firstImg);
		expect(screen.queryByRole('img')).toBeNull();

		await rerender({
			src: '/api/v1/media/42/thumb',
			serverId: 'srv-2',
			alt: 'Spirited Away',
			fallbackLabel: 'Spirited Away',
			variant: 'avatar'
		});

		const retryImg = screen.getByRole('img', { name: 'Spirited Away' }) as HTMLImageElement;
		expect(retryImg.getAttribute('src')).toBe('/api/v1/media/42/thumb?serverId=srv-2');
		expect(retryImg.className).toContain('opacity-0');
		await fireEvent.load(retryImg);
		expect(retryImg.className).toContain('opacity-100');

		await rerender({
			src: '/api/v1/media/42/thumb',
			serverId: 'srv-3',
			alt: 'Spirited Away',
			fallbackLabel: 'Spirited Away',
			variant: 'avatar'
		});

		const thirdImg = screen.getByRole('img', { name: 'Spirited Away' }) as HTMLImageElement;
		expect(thirdImg.getAttribute('src')).toBe('/api/v1/media/42/thumb?serverId=srv-3');
		expect(thirdImg.className).toContain('opacity-0');
	});

	it('paints previously loaded avatar URLs immediately at opacity-100 on remount and evicts on error', async () => {
		authStore.principal = {
			accountId: 'acc-avatar-cache',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const first = render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-cached/avatar',
				alt: 'Alex Kerr',
				fallbackLabel: 'Alex Kerr',
				variant: 'avatar'
			}
		});
		await fireEvent.load(screen.getByRole('img', { name: 'Alex Kerr' }));
		first.unmount();

		const second = render(ProxiedImage, {
			props: {
				src: '/api/v1/users/u-cached/avatar',
				alt: 'Alex Kerr',
				fallbackLabel: 'Alex Kerr',
				variant: 'avatar'
			}
		});
		const remounted = screen.getByRole('img', { name: 'Alex Kerr' }) as HTMLImageElement;
		expect(remounted.className).toContain('opacity-100');
		expect(remounted.className).not.toContain('transition-opacity');
		expect(second.container.querySelector('span[aria-hidden="true"]')).toBeNull();

		await fireEvent.error(remounted);
		expect(screen.queryByRole('img')).toBeNull();
	});

	it('shows a skeleton placeholder with media silhouette while a poster is loading and crossfades on load', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/99/thumb',
				alt: 'Princess Mononoke',
				fallbackLabel: 'Princess Mononoke',
				variant: 'poster',
				width: 160,
				class: 'h-36 w-24'
			}
		});

		const img = screen.getByRole('img', { name: 'Princess Mononoke' }) as HTMLImageElement;
		const placeholder = container.querySelector('[data-poster-placeholder]') as HTMLElement;
		expect(placeholder).not.toBeNull();
		expect(placeholder.getAttribute('aria-hidden')).toBe('true');
		expect(placeholder.querySelector('svg')).not.toBeNull();
		expect(img.className).toContain('opacity-0');
		expect(img.className).toContain('transition-opacity');

		await fireEvent.load(img);

		expect(img.className).toContain('opacity-100');
		expect(img.className).toContain('transition-opacity');
		expect(container.querySelector('[data-poster-placeholder]')).toBeNull();
	});

	it('renders a compact silhouette icon inside small poster loading skeletons (< 44px)', () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/101/thumb',
				alt: 'Tiny Poster',
				variant: 'poster',
				width: 36,
				height: 54
			}
		});

		const placeholder = container.querySelector('[data-poster-placeholder]') as HTMLElement;
		expect(placeholder).not.toBeNull();
		const icon = placeholder.querySelector('svg');
		expect(icon).not.toBeNull();
		expect(icon?.getAttribute('class')).toContain('h-3.5');
	});

	it('falls back to poster card when a poster returns a 1x1 transparent placeholder', async () => {
		const { container } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/102/thumb',
				alt: 'Empty Poster',
				fallbackLabel: 'Empty Poster',
				variant: 'poster'
			}
		});

		const img = screen.getByRole('img', { name: 'Empty Poster' }) as HTMLImageElement;
		Object.defineProperty(img, 'naturalWidth', { value: 1, configurable: true });
		Object.defineProperty(img, 'naturalHeight', { value: 1, configurable: true });
		await fireEvent.load(img);

		expect(screen.queryByRole('img')).toBeNull();
		expect(container.querySelector('[data-poster-placeholder]')).toBeNull();
		expect(container.textContent).toContain('Empty Poster');
	});

	it('renders a clean centered icon fallback for compact posters (< 72px) and word-wrapped text for larger posters (>= 72px)', async () => {
		const { container, unmount } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/103/thumb',
				alt: 'Spirited Away',
				fallbackLabel: 'Spirited Away',
				variant: 'poster',
				width: 36,
				height: 54
			}
		});

		const img = screen.getByRole('img', { name: 'Spirited Away' });
		await fireEvent.error(img);

		const fallback = container.querySelector('[data-compact-poster-fallback]');
		expect(fallback).not.toBeNull();
		expect(fallback?.querySelector('svg')).not.toBeNull();
		expect(fallback?.textContent?.trim()).toBe('');
		unmount();

		const playRowSized = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'Futurama',
				fallbackLabel: 'Futurama',
				variant: 'poster',
				width: 56,
				height: 84
			}
		});
		const playRowFallback = playRowSized.container.querySelector('[data-compact-poster-fallback]');
		expect(playRowFallback).not.toBeNull();
		expect(playRowFallback?.querySelector('svg')).not.toBeNull();
		expect(playRowFallback?.textContent?.trim()).toBe('');
		playRowSized.unmount();

		const square = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'Album Cover',
				fallbackLabel: 'Album Cover',
				variant: 'poster',
				aspect: 'square',
				width: 32,
				height: 32
			}
		});
		const squareFallback = square.container.querySelector('[data-compact-poster-fallback]');
		expect(squareFallback).not.toBeNull();
		expect(squareFallback?.querySelector('svg')).not.toBeNull();
		expect(squareFallback?.textContent?.trim()).toBe('');
		square.unmount();

		const large = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'Futurama',
				fallbackLabel: 'Futurama',
				variant: 'poster',
				width: 72,
				height: 108
			}
		});
		expect(large.container.querySelector('[data-compact-poster-fallback]')).toBeNull();
		const labelEl = large.getByText('Futurama');
		expect(labelEl.className).toContain('break-words');
	});

	it('paints previously loaded poster URLs immediately without placeholder or fade on remount', async () => {
		authStore.principal = {
			accountId: 'acc-poster-cache',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const first = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/200/thumb',
				alt: 'Cached Poster',
				fallbackLabel: 'Cached Poster',
				variant: 'poster'
			}
		});
		await fireEvent.load(screen.getByRole('img', { name: 'Cached Poster' }));
		first.unmount();

		const second = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/200/thumb',
				alt: 'Cached Poster',
				fallbackLabel: 'Cached Poster',
				variant: 'poster'
			}
		});
		const remounted = screen.getByRole('img', { name: 'Cached Poster' }) as HTMLImageElement;
		expect(remounted.className).toContain('opacity-100');
		expect(remounted.className).not.toContain('transition-opacity');
		expect(second.container.querySelector('[data-poster-placeholder]')).toBeNull();
	});

	it('scales multi-letter initials inside compact (<=24px) avatars without shrinking single-letter or large avatars', () => {
		const compactMulti = render(ProxiedImage, {
			props: {
				src: null,
				alt: '',
				fallbackLabel: 'Kenji Sato',
				variant: 'avatar',
				width: 24,
				height: 24,
				class: 'h-6 w-6 text-xs'
			}
		});
		const ksSpan = compactMulti.getByText('KS');
		expect(ksSpan.className).toContain('scale-[0.84]');
		compactMulti.unmount();

		const compactSingle = render(ProxiedImage, {
			props: {
				src: null,
				alt: '',
				fallbackLabel: 'Alice',
				variant: 'avatar',
				width: 24,
				height: 24,
				class: 'h-6 w-6 text-xs'
			}
		});
		expect(compactSingle.getByText('A').className).not.toContain('scale-[0.84]');
		compactSingle.unmount();

		const largeMulti = render(ProxiedImage, {
			props: {
				src: null,
				alt: '',
				fallbackLabel: 'Kenji Sato',
				variant: 'avatar',
				width: 40,
				height: 40,
				class: 'h-10 w-10 text-sm'
			}
		});
		expect(largeMulti.getByText('KS').className).not.toContain('scale-[0.84]');
	});

	it('renders the Radio placeholder and compact fallback icon for live_tv square artwork instead of Music', () => {
		const loadingView = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/channel-1/thumb',
				alt: 'ESPN HD',
				variant: 'poster',
				aspect: 'square',
				placeholderKind: 'live_tv',
				width: 88,
				height: 88
			}
		});
		const loadingPlaceholder = loadingView.container.querySelector('[data-poster-placeholder]');
		expect(loadingPlaceholder?.getAttribute('data-placeholder-kind')).toBe('live_tv');
		expect(loadingPlaceholder?.querySelector('svg.lucide-radio')).not.toBeNull();
		expect(loadingPlaceholder?.querySelector('svg.lucide-music')).toBeNull();
		loadingView.unmount();

		const compactLiveTv = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'ESPN HD',
				variant: 'poster',
				aspect: 'square',
				placeholderKind: 'live_tv',
				width: 32,
				height: 32
			}
		});
		const compactFallback = compactLiveTv.container.querySelector('[data-compact-poster-fallback]');
		expect(compactFallback?.getAttribute('data-placeholder-kind')).toBe('live_tv');
		expect(compactFallback?.querySelector('svg.lucide-radio')).not.toBeNull();
		expect(compactFallback?.querySelector('svg.lucide-music')).toBeNull();
		compactLiveTv.unmount();

		// Default aspect="square" without placeholderKind still uses Music
		const compactMusic = render(ProxiedImage, {
			props: {
				src: null,
				alt: 'Album Cover',
				variant: 'poster',
				aspect: 'square',
				width: 32,
				height: 32
			}
		});
		const musicFallback = compactMusic.container.querySelector('[data-compact-poster-fallback]');
		expect(musicFallback?.getAttribute('data-placeholder-kind')).toBe('music');
		expect(musicFallback?.querySelector('svg.lucide-music')).not.toBeNull();
	});
});
