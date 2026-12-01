import { describe, expect, it } from 'vitest';
import { MiruApiError } from '$api/client';
import type { MediaDetailsResponse } from '$api/types';
import { MediaDetailsModalStore } from './mediaDetails.svelte';

function makeDetails(ratingKey: string, title: string): MediaDetailsResponse {
	return {
		ratingKey,
		mediaType: 'episode',
		title,
		year: 2013,
		genres: ['Crime', 'Drama'],
		directors: ['Rian Johnson'],
		thumbUrl: `/api/v1/media/${ratingKey}/thumb`,
		artUrl: `/api/v1/media/${ratingKey}/art`,
		series: {
			ratingKey: '54000',
			title: 'Breaking Bad',
			genres: ['Crime', 'Drama'],
			seasonCount: 5,
			episodeCount: 62,
			thumbUrl: '/api/v1/media/54000/thumb'
		},
		season: {
			ratingKey: '54300',
			title: 'Season 5',
			seasonIndex: 5,
			episodeCount: 16,
			currentEpisodeIndex: 14,
			thumbUrl: '/api/v1/media/54300/thumb'
		},
		playSummary: {
			totalPlays: 2,
			uniqueUsers: 1,
			directPlay: 2,
			directStream: 0,
			transcode: 0,
			totalWatchDurationSec: 5400
		},
		removedFromServer: false
	};
}

function deferred<T>() {
	let resolve!: (value: T) => void;
	let reject!: (reason?: unknown) => void;
	const promise = new Promise<T>((res, rej) => {
		resolve = res;
		reject = rej;
	});
	return { promise, resolve, reject };
}

describe('MediaDetailsModalStore', () => {
	it('starts closed with empty state and ignores blank ratingKey', async () => {
		let calls = 0;
		const store = new MediaDetailsModalStore(async (key) => {
			calls++;
			return makeDetails(key, 'Movie');
		});

		expect(store.isOpen).toBe(false);
		expect(store.ratingKey).toBeNull();
		expect(store.loading).toBe(false);
		expect(store.error).toBeNull();
		expect(store.data).toBeNull();

		await store.open('   ');
		expect(calls).toBe(0);
		expect(store.isOpen).toBe(false);
	});

	it('opens, loads details, and resets on close', async () => {
		const store = new MediaDetailsModalStore(async (key) => makeDetails(key, 'Ozymandias'));

		await store.open('54321');
		expect(store.isOpen).toBe(true);
		expect(store.ratingKey).toBe('54321');
		expect(store.loading).toBe(false);
		expect(store.error).toBeNull();
		expect(store.data?.title).toBe('Ozymandias');
		expect(store.data?.series?.title).toBe('Breaking Bad');
		expect(store.data?.season?.currentEpisodeIndex).toBe(14);

		store.close();
		expect(store.isOpen).toBe(false);
		expect(store.loading).toBe(false);
		expect(store.error).toBeNull();
	});

	it('opens non-retryable popover with 0 fetches on bare 404 and caches the miss in-session, while keeping modal error for 503/network', async () => {
		let calls = 0;
		const apiErrStore = new MediaDetailsModalStore(async () => {
			calls++;
			throw new MiruApiError(404, {
				type: 'https://miru.hononeko.app/errors/not-found',
				title: 'Not Found',
				status: 404,
				detail: 'This media item is no longer available on the server.'
			});
		});

		await apiErrStore.open('999', { serverId: 'srv-1', title: 'Missing Film', serverName: 'Main Plex' });
		expect(calls).toBe(1);
		expect(apiErrStore.isOpen).toBe(false);
		expect(apiErrStore.loading).toBe(false);
		expect(apiErrStore.data).toBeNull();
		expect(apiErrStore.error).toBeNull();
		expect(apiErrStore.unavailable).toEqual({
			ratingKey: '999',
			serverId: 'srv-1',
			title: 'Missing Film',
			serverName: 'Main Plex',
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: false
		});

		// Second click on the same (serverId, ratingKey) hits the in-session 404 cache with 0 network calls
		apiErrStore.dismissUnavailable();
		expect(apiErrStore.unavailable).toBeNull();
		await apiErrStore.open('999', { serverId: 'srv-1', title: 'Missing Film', serverName: 'Main Plex' });
		expect(calls).toBe(1);
		expect(apiErrStore.isOpen).toBe(false);
		expect(apiErrStore.unavailable?.canViewRecordedStats).toBe(false);

		// Clearing the cache allows a fresh fetch again
		apiErrStore.clearMissingCache();
		await apiErrStore.open('999', { serverId: 'srv-1' });
		expect(calls).toBe(2);

		// Transient 503 and generic network errors stay in the modal error view (so Retry works)
		const transientErrStore = new MediaDetailsModalStore(async () => {
			throw new MiruApiError(503, {
				type: 'https://miru.hononeko.app/errors/service-unavailable',
				title: 'Service Unavailable',
				status: 503,
				detail: 'Plex server is temporarily unreachable'
			});
		});
		await transientErrStore.open('503-rk');
		expect(transientErrStore.isOpen).toBe(true);
		expect(transientErrStore.unavailable).toBeNull();
		expect(transientErrStore.error).toBe('Plex server is temporarily unreachable');

		const genericErrStore = new MediaDetailsModalStore(async () => {
			throw new Error('Network offline');
		});
		await genericErrStore.open('100');
		expect(genericErrStore.isOpen).toBe(true);
		expect(genericErrStore.error).toBe('Network offline');
	});

	it('suppresses fetch and opens popover when mediaAvailable is false, and allows opt-in forceFetch for archived stats', async () => {
		let calls = 0;
		const store = new MediaDetailsModalStore(async (key) => {
			calls++;
			return {
				...makeDetails(key, 'Deleted Movie'),
				mediaType: 'movie',
				thumbUrl: null,
				artUrl: null,
				series: null,
				season: null,
				removedFromServer: true
			};
		});

		const anchor = document.createElement('button');
		await store.open('del-1', {
			serverId: 'srv-1',
			mediaAvailable: false,
			title: 'Deleted Movie',
			serverName: 'Main Plex',
			anchorEl: anchor
		});
		expect(calls).toBe(0);
		expect(store.isOpen).toBe(false);
		expect(store.unavailable).toEqual({
			ratingKey: 'del-1',
			serverId: 'srv-1',
			title: 'Deleted Movie',
			serverName: 'Main Plex',
			anchorEl: anchor,
			preferSeries: false,
			canViewRecordedStats: true
		});

		// Opt-in forceFetch fetches archived Miru stats into the modal and dismisses the popover
		await store.open('del-1', {
			serverId: 'srv-1',
			mediaAvailable: false,
			title: 'Deleted Movie',
			serverName: 'Main Plex',
			forceFetch: true
		});
		expect(calls).toBe(1);
		expect(store.unavailable).toBeNull();
		expect(store.isOpen).toBe(true);
		expect(store.data?.removedFromServer).toBe(true);
		expect(store.data?.title).toBe('Deleted Movie');
	});

	it('prevents stale responses or errors from overwriting newer requests or closed state', async () => {
		const first = deferred<MediaDetailsResponse>();
		const second = deferred<MediaDetailsResponse>();
		const store = new MediaDetailsModalStore(async (key) => {
			if (key === 'rk-1') return first.promise;
			return second.promise;
		});

		const p1 = store.open('rk-1');
		expect(store.loading).toBe(true);
		expect(store.ratingKey).toBe('rk-1');

		const p2 = store.open('rk-2');
		expect(store.ratingKey).toBe('rk-2');

		second.resolve(makeDetails('rk-2', 'Felina'));
		await p2;
		expect(store.loading).toBe(false);
		expect(store.data?.ratingKey).toBe('rk-2');
		expect(store.data?.title).toBe('Felina');

		// Stale rk-1 resolves or rejects late — must be ignored
		first.reject(new Error('Late timeout'));
		await p1;
		expect(store.loading).toBe(false);
		expect(store.error).toBeNull();
		expect(store.data?.ratingKey).toBe('rk-2');

		// Closing while a request is in flight invalidates that request
		const third = deferred<MediaDetailsResponse>();
		const store2 = new MediaDetailsModalStore(async () => third.promise);
		const p3 = store2.open('rk-3');
		store2.close();
		third.resolve(makeDetails('rk-3', 'Pilot'));
		await p3;
		expect(store2.isOpen).toBe(false);
		expect(store2.data).toBeNull();
	});

	it('resolves series details when preferSeries is set for an episode', async () => {
		const calls: string[] = [];
		const store = new MediaDetailsModalStore(async (key) => {
			calls.push(key);
			if (key === '54000') {
				return {
					...makeDetails('54000', 'Breaking Bad'),
					mediaType: 'show',
					season: undefined
				};
			}
			return makeDetails(key, 'Ozymandias');
		});

		await store.open('54321', { preferSeries: true });
		expect(calls).toEqual(['54321', '54000']);
		expect(store.ratingKey).toBe('54000');
		expect(store.data?.mediaType).toBe('show');
		expect(store.data?.title).toBe('Breaking Bad');
		expect(store.error).toBeNull();
	});

	it('falls back to episode details if preferSeries secondary fetch fails', async () => {
		const store = new MediaDetailsModalStore(async (key) => {
			if (key === '54000') throw new Error('Series lookup failed');
			return makeDetails(key, 'Ozymandias');
		});

		await store.open('54321', { preferSeries: true });
		expect(store.ratingKey).toBe('54321');
		expect(store.data?.title).toBe('Ozymandias');
		expect(store.error).toBeNull();
	});

	it('ignores stale or closed state during preferSeries secondary fetch and skips extra fetch for shows/movies', async () => {
		const seriesDeferred = deferred<MediaDetailsResponse>();
		const store = new MediaDetailsModalStore(async (key) => {
			if (key === '54000') return seriesDeferred.promise;
			return makeDetails(key, 'Ozymandias');
		});

		const pending = store.open('54321', { preferSeries: true });
		await Promise.resolve();
		store.close();
		seriesDeferred.resolve({
			...makeDetails('54000', 'Breaking Bad'),
			mediaType: 'show'
		});
		await pending;
		expect(store.isOpen).toBe(false);
		expect(store.data).toBeNull();

		const movieCalls: string[] = [];
		const movieStore = new MediaDetailsModalStore(async (key) => {
			movieCalls.push(key);
			return { ...makeDetails(key, 'Spirited Away'), mediaType: 'movie', series: undefined, season: undefined };
		});
		await movieStore.open('12345', { preferSeries: true });
		expect(movieCalls).toEqual(['12345']);
	});
});
