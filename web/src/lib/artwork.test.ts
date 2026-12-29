import { describe, expect, it } from 'vitest';
import {
	ARTWORK_WIDTH_BUCKETS,
	BACKDROP_SRCSET_BUCKETS,
	POSTER_SRCSET_BUCKETS,
	buildMediaArtworkSrcSet,
	buildProxiedImageUrl,
	quantizeArtworkWidth,
	resolveIntrinsicDimensions
} from './artwork';

describe('artwork helpers', () => {
	it('snaps requested widths upward to canonical server buckets without unbucketed values', () => {
		expect(ARTWORK_WIDTH_BUCKETS).toEqual([160, 320, 640, 960, 1280]);
		expect(quantizeArtworkWidth(0)).toBe(160);
		expect(quantizeArtworkWidth(-50)).toBe(160);
		expect(quantizeArtworkWidth(Number.NaN)).toBe(160);
		expect(quantizeArtworkWidth(70)).toBe(160);
		expect(quantizeArtworkWidth(160)).toBe(160);
		expect(quantizeArtworkWidth(161)).toBe(320);
		expect(quantizeArtworkWidth(320)).toBe(320);
		expect(quantizeArtworkWidth(480)).toBe(640);
		expect(quantizeArtworkWidth(640)).toBe(640);
		expect(quantizeArtworkWidth(800)).toBe(960);
		expect(quantizeArtworkWidth(960)).toBe(960);
		expect(quantizeArtworkWidth(1100)).toBe(1280);
		expect(quantizeArtworkWidth(2000)).toBe(1280);
	});

	it('builds safe proxied image URLs, blocks external or non-artwork API URLs, and preserves explicit dimensions', () => {
		expect(buildProxiedImageUrl('https://evil.example/a.jpg', { quantizeWidth: true })).toBeNull();
		expect(buildProxiedImageUrl(null)).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/auth/oidc/logout')).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/media/../admin/servers')).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/media/42/thumb\n')).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/auth/accounts/acc-1/avatar')).toBe('/api/v1/auth/accounts/acc-1/avatar');
		expect(buildProxiedImageUrl('/api/v1/users/u-1/avatar', { serverId: 'srv-1', quantizeWidth: true })).toBe(
			'/api/v1/users/u-1/avatar'
		);
		expect(
			buildProxiedImageUrl('/api/v1/media/42/thumb', { serverId: 'srv-1', width: 420, quantizeWidth: true })
		).toBe('/api/v1/media/42/thumb?serverId=srv-1&w=640');
		expect(
			buildProxiedImageUrl('/api/v1/media/42/thumb?h=200', { serverId: 'srv-1', width: 160, quantizeWidth: true })
		).toBe('/api/v1/media/42/thumb?h=200&serverId=srv-1');
		expect(
			buildProxiedImageUrl('/api/v1/admin/requests/req-1/poster?v=abc123', {
				serverId: 'srv-1',
				width: 48,
				quantizeWidth: true
			})
		).toBe('/api/v1/admin/requests/req-1/poster?v=abc123&w=160');
		expect(buildProxiedImageUrl('/api/v1/admin/requests/config')).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/admin/requests/summary')).toBeNull();
		expect(buildProxiedImageUrl('/api/v1/admin/requests/../users/u-1/avatar')).toBeNull();
	});

	it('emits canonical bucketed srcset entries for media URLs and omits srcset for avatars or explicit dimension URLs', () => {
		expect(buildMediaArtworkSrcSet('/api/v1/users/u-1/avatar')).toBeUndefined();
		expect(buildMediaArtworkSrcSet('/api/v1/media/42/thumb?h=200')).toBeUndefined();
		expect(buildMediaArtworkSrcSet('/api/v1/media/42/thumb?w=320')).toBeUndefined();
		expect(buildMediaArtworkSrcSet('https://plex.tv/thumb')).toBeUndefined();
		expect(
			buildMediaArtworkSrcSet('/api/v1/admin/requests/req-1/poster?v=abc123', {
				serverId: 'srv-1',
				buckets: POSTER_SRCSET_BUCKETS
			})
		).toBe(
			[
				'/api/v1/admin/requests/req-1/poster?v=abc123&w=160 160w',
				'/api/v1/admin/requests/req-1/poster?v=abc123&w=320 320w',
				'/api/v1/admin/requests/req-1/poster?v=abc123&w=640 640w',
				'/api/v1/admin/requests/req-1/poster?v=abc123&w=960 960w'
			].join(', ')
		);

		const posterSrcSet = buildMediaArtworkSrcSet('/api/v1/media/42/thumb', {
			serverId: 'srv-1',
			buckets: POSTER_SRCSET_BUCKETS
		});
		expect(posterSrcSet).toBe(
			[
				'/api/v1/media/42/thumb?serverId=srv-1&w=160 160w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=320 320w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=640 640w',
				'/api/v1/media/42/thumb?serverId=srv-1&w=960 960w'
			].join(', ')
		);

		const backdropSrcSet = buildMediaArtworkSrcSet('/api/v1/media/42/art?v=abc', {
			serverId: 'srv-2',
			buckets: BACKDROP_SRCSET_BUCKETS
		});
		expect(backdropSrcSet).toBe(
			[
				'/api/v1/media/42/art?v=abc&serverId=srv-2&w=640 640w',
				'/api/v1/media/42/art?v=abc&serverId=srv-2&w=960 960w',
				'/api/v1/media/42/art?v=abc&serverId=srv-2&w=1280 1280w'
			].join(', ')
		);
	});

	it('resolves integer intrinsic width/height for 2:3 poster, 1:1 square/avatar, and 16:9 backdrop ratios', () => {
		expect(resolveIntrinsicDimensions({ variant: 'poster' })).toEqual({ width: 320, height: 480 });
		expect(resolveIntrinsicDimensions({ variant: 'poster', width: 160 })).toEqual({ width: 160, height: 240 });
		expect(resolveIntrinsicDimensions({ variant: 'poster', width: 88, aspect: 'square' })).toEqual({
			width: 88,
			height: 88
		});
		expect(resolveIntrinsicDimensions({ variant: 'poster', aspect: 'backdrop' })).toEqual({
			width: 960,
			height: 540
		});
		expect(resolveIntrinsicDimensions({ variant: 'poster', width: 70, height: 104 })).toEqual({
			width: 70,
			height: 104
		});
		expect(resolveIntrinsicDimensions({ variant: 'avatar' })).toEqual({ width: 40, height: 40 });
		expect(resolveIntrinsicDimensions({ variant: 'avatar', width: 56 })).toEqual({ width: 56, height: 56 });
	});
});
