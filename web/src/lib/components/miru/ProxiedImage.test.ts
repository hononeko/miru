import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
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

	it('quantizes poster width requests to 160, 320, or 960 and preserves explicit dimensions', () => {
		const { rerender } = render(ProxiedImage, {
			props: {
				src: '/api/v1/media/42/thumb',
				serverId: 'srv-1',
				alt: 'Poster',
				variant: 'poster',
				width: 120
			}
		});
		expect(screen.getByRole('img', { name: 'Poster' }).getAttribute('src')).toBe(
			'/api/v1/media/42/thumb?serverId=srv-1&w=160'
		);

		rerender({
			src: '/api/v1/media/42/thumb',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 240
		});
		expect(screen.getByRole('img', { name: 'Poster' }).getAttribute('src')).toBe(
			'/api/v1/media/42/thumb?serverId=srv-1&w=320'
		);

		rerender({
			src: '/api/v1/media/42/art',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 800
		});
		expect(screen.getByRole('img', { name: 'Poster' }).getAttribute('src')).toBe(
			'/api/v1/media/42/art?serverId=srv-1&w=960'
		);

		rerender({
			src: '/api/v1/media/42/thumb?h=200',
			serverId: 'srv-1',
			alt: 'Poster',
			variant: 'poster',
			width: 160
		});
		expect(screen.getByRole('img', { name: 'Poster' }).getAttribute('src')).toBe(
			'/api/v1/media/42/thumb?h=200&serverId=srv-1'
		);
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
});
