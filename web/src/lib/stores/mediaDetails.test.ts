import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type { MediaDetailsResponse, PrincipalResponse } from '$api/types';
import { clearRouteCache, readRouteCache } from '$lib/routeCache';
import { authStore } from './auth.svelte';
import { mediaDetailsModal, MediaDetailsModalStore } from './mediaDetails.svelte';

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
		recentPlays: [],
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

function makePrincipal(overrides: Partial<PrincipalResponse> = {}): PrincipalResponse {
	return {
		accountId: 'acc-admin',
		username: 'admin',
		email: null,
		role: 'ADMIN',
		linkedMediaUserIds: [],
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		avatarUrl: null,
		...overrides
	};
}

describe('MediaDetailsModalStore', () => {
	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		clearRouteCache();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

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
		expect(transientErrStore.errorRetryable).toBe(true);

		// 403 Forbidden stays in the modal error view without marking it retryable
		const forbiddenErrStore = new MediaDetailsModalStore(async () => {
			throw new MiruApiError(403, {
				type: 'https://miru.hononeko.app/errors/forbidden',
				title: 'Forbidden',
				status: 403,
				detail: "Access to media '1003' is forbidden"
			});
		});
		await forbiddenErrStore.open('1003');
		expect(forbiddenErrStore.isOpen).toBe(true);
		expect(forbiddenErrStore.unavailable).toBeNull();
		expect(forbiddenErrStore.error).toBe("Access to media '1003' is forbidden");
		expect(forbiddenErrStore.errorRetryable).toBe(false);

		const genericErrStore = new MediaDetailsModalStore(async () => {
			throw new Error('Network offline');
		});
		await genericErrStore.open('100');
		expect(genericErrStore.isOpen).toBe(true);
		expect(genericErrStore.error).toBe('Network offline');
		expect(genericErrStore.errorRetryable).toBe(true);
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

	it('delays opening the loading sheet on cold fetches so fast responses open directly to content and slow fetches reveal after 120ms', async () => {
		vi.useFakeTimers();

		// Fast cold fetch (< 120ms): stays closed during fetch, opens directly once data resolves
		const fast = deferred<MediaDetailsResponse>();
		const fastStore = new MediaDetailsModalStore(() => fast.promise, { loadingRevealDelayMs: 120 });
		const fastPending = fastStore.open('rk-fast');
		expect(fastStore.loading).toBe(true);
		expect(fastStore.isOpen).toBe(false);

		vi.advanceTimersByTime(60);
		expect(fastStore.isOpen).toBe(false);

		fast.resolve(makeDetails('rk-fast', 'Fast Episode'));
		await fastPending;
		expect(fastStore.isOpen).toBe(true);
		expect(fastStore.loading).toBe(false);
		expect(fastStore.data?.title).toBe('Fast Episode');

		// Slow cold fetch (>= 120ms): reveals loading sheet at 120ms
		const slow = deferred<MediaDetailsResponse>();
		const slowStore = new MediaDetailsModalStore(() => slow.promise, { loadingRevealDelayMs: 120 });
		const slowPending = slowStore.open('rk-slow');
		expect(slowStore.isOpen).toBe(false);

		vi.advanceTimersByTime(120);
		expect(slowStore.isOpen).toBe(true);
		expect(slowStore.loading).toBe(true);
		expect(slowStore.data).toBeNull();

		slow.resolve(makeDetails('rk-slow', 'Slow Episode'));
		await slowPending;
		expect(slowStore.isOpen).toBe(true);
		expect(slowStore.loading).toBe(false);
		expect(slowStore.data?.title).toBe('Slow Episode');

		// Closing before 120ms cancels the reveal timer so the sheet never pops open
		const cancelled = deferred<MediaDetailsResponse>();
		const cancelStore = new MediaDetailsModalStore(() => cancelled.promise, { loadingRevealDelayMs: 120 });
		const cancelPending = cancelStore.open('rk-cancel');
		cancelStore.close();
		vi.advanceTimersByTime(200);
		expect(cancelStore.isOpen).toBe(false);
		cancelled.resolve(makeDetails('rk-cancel', 'Cancelled'));
		await cancelPending;
		expect(cancelStore.isOpen).toBe(false);
	});

	it('hydrates repeat opens synchronously from routeCache and revalidates in the background', async () => {
		authStore.authMode = 'none';
		authStore.principal = {
			accountId: 'system-noauth-admin',
			username: '__miru_noauth_admin__',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		let calls = 0;
		const revalidation = deferred<MediaDetailsResponse>();
		const store = new MediaDetailsModalStore(async (key) => {
			calls++;
			if (calls === 1) return makeDetails(key, 'Distraction Action');
			return revalidation.promise;
		});

		await store.open('ep-7', { serverId: 'srv-1' });
		expect(store.data?.title).toBe('Distraction Action');
		store.close();

		// Second open hits cache immediately on frame 0 without entering loading state
		const secondOpen = store.open('ep-7', { serverId: 'srv-1' });
		expect(store.isOpen).toBe(true);
		expect(store.loading).toBe(false);
		expect(store.data?.title).toBe('Distraction Action');

		revalidation.resolve({ ...makeDetails('ep-7', 'Distraction Action'), year: 2022 });
		await secondOpen;
		expect(store.data?.year).toBe(2022);
		expect(store.error).toBeNull();

		// Identical background revalidation preserves the exact data object reference to avoid a post-load refresh stutter
		store.close();
		const identicalStore = new MediaDetailsModalStore(async (key) => ({
			...makeDetails(key, 'Distraction Action'),
			year: 2022
		}));
		const thirdOpen = identicalStore.open('ep-7', { serverId: 'srv-1' });
		const cachedRef = identicalStore.data;
		expect(cachedRef?.year).toBe(2022);
		await thirdOpen;
		expect(identicalStore.data).toBe(cachedRef);

		// Failed background revalidation keeps cached snapshot visible without flashing an error
		store.close();
		const failingStore = new MediaDetailsModalStore(async () => {
			throw new Error('Temporary blip');
		});
		await failingStore.open('ep-7', { serverId: 'srv-1' });
		expect(failingStore.isOpen).toBe(true);
		expect(failingStore.data?.title).toBe('Distraction Action');
		expect(failingStore.error).toBeNull();
	});

	it('preserves existing data without height collapse when navigating to another item while open', async () => {
		vi.useFakeTimers();
		const nextItem = deferred<MediaDetailsResponse>();
		let calls = 0;
		const store = new MediaDetailsModalStore(
			async (key) => {
				calls++;
				if (calls === 1) return makeDetails(key, 'Episode 7');
				return nextItem.promise;
			},
			{ useRouteCache: false, refreshDimDelayMs: 150 }
		);

		await store.open('ep-7');
		expect(store.isOpen).toBe(true);
		expect(store.data?.title).toBe('Episode 7');

		const navPromise = store.open('series-1');
		expect(store.isOpen).toBe(true);
		expect(store.loading).toBe(true);
		expect(store.refreshing).toBe(false);
		expect(store.data?.title).toBe('Episode 7');

		vi.advanceTimersByTime(150);
		expect(store.refreshing).toBe(true);

		nextItem.resolve({ ...makeDetails('series-1', 'Archer'), mediaType: 'show', season: undefined });
		await navPromise;
		expect(store.loading).toBe(false);
		expect(store.refreshing).toBe(false);
		expect(store.data?.title).toBe('Archer');
	});

	it('handles fast/slow 404s and stale routeCache snapshots cleanly without leaving the loading modal open', async () => {
		vi.useFakeTimers();
		authStore.authMode = 'none';

		const notFoundError = () =>
			new MiruApiError(404, {
				type: 'https://miru.hononeko.app/errors/not-found',
				title: 'Not Found',
				status: 404,
				detail: 'This media item is no longer available on the server.'
			});

		// Fast 404 (< 120ms): cancels reveal timer so the dialog never flashes open
		const fastMissing = deferred<MediaDetailsResponse>();
		const fastStore = new MediaDetailsModalStore(() => fastMissing.promise, { loadingRevealDelayMs: 120 });
		const fastPending = fastStore.open('gone-fast', { serverId: 'srv-1', title: 'Gone Fast' });
		expect(fastStore.isOpen).toBe(false);
		fastMissing.reject(notFoundError());
		await fastPending;
		vi.advanceTimersByTime(200);
		expect(fastStore.isOpen).toBe(false);
		expect(fastStore.loading).toBe(false);
		expect(fastStore.unavailable?.ratingKey).toBe('gone-fast');

		// Slow 404 (>= 120ms): closes the revealed loading sheet and transitions to unavailable popover
		const slowMissing = deferred<MediaDetailsResponse>();
		const slowStore = new MediaDetailsModalStore(() => slowMissing.promise, { loadingRevealDelayMs: 120 });
		const slowPending = slowStore.open('gone-slow', { serverId: 'srv-1', title: 'Gone Slow' });
		vi.advanceTimersByTime(120);
		expect(slowStore.isOpen).toBe(true);
		expect(slowStore.loading).toBe(true);
		slowMissing.reject(notFoundError());
		await slowPending;
		expect(slowStore.isOpen).toBe(false);
		expect(slowStore.loading).toBe(false);
		expect(slowStore.data).toBeNull();
		expect(slowStore.unavailable?.ratingKey).toBe('gone-slow');

		// Stale live routeCache entry + background 404 revalidation closes modal and opens popover
		let revalCalls = 0;
		const revalStore = new MediaDetailsModalStore(async (key) => {
			revalCalls++;
			if (revalCalls === 1) return makeDetails(key, 'Recently Deleted');
			throw notFoundError();
		});
		await revalStore.open('stale-1', { serverId: 'srv-1', title: 'Recently Deleted' });
		expect(revalStore.isOpen).toBe(true);
		revalStore.close();

		await revalStore.open('stale-1', { serverId: 'srv-1', title: 'Recently Deleted' });
		expect(revalStore.isOpen).toBe(false);
		expect(revalStore.data).toBeNull();
		expect(revalStore.unavailable?.ratingKey).toBe('stale-1');

		// forceFetch after deletion does not flash a stale non-archived routeCache snapshot
		const archivedDeferred = deferred<MediaDetailsResponse>();
		let liveCalls = 0;
		const archivedStore = new MediaDetailsModalStore(
			async (key) => {
				liveCalls++;
				if (liveCalls === 1) return makeDetails(key, 'Soon Archived');
				return archivedDeferred.promise;
			},
			{ loadingRevealDelayMs: 120 }
		);
		await archivedStore.open('arch-1', { serverId: 'srv-1' });
		archivedStore.close();

		const archivedPending = archivedStore.open('arch-1', {
			serverId: 'srv-1',
			title: 'Soon Archived',
			forceFetch: true
		});
		expect(archivedStore.data).toBeNull();
		expect(archivedStore.loading).toBe(true);
		archivedDeferred.resolve({ ...makeDetails('arch-1', 'Soon Archived'), removedFromServer: true });
		await archivedPending;
		expect(archivedStore.isOpen).toBe(true);
		expect(archivedStore.data?.removedFromServer).toBe(true);
	});

	it('forwards archived=true, keeps archived cache distinct from live cache, and skips preferSeries when archivedOnly is set', async () => {
		authStore.authMode = 'none';
		const calls: Array<{ key: string; serverId?: string | null; archived?: boolean }> = [];
		const store = new MediaDetailsModalStore(async (key, serverId, options) => {
			calls.push({ key, serverId, archived: options?.archived });
			if (options?.archived) {
				return {
					...makeDetails(key, 'The Mentalist (Archived)'),
					mediaType: 'episode',
					removedFromServer: true
				};
			}
			return makeDetails(key, 'Live Episode');
		});

		await store.open('ep-recycled', { serverId: 'srv-1' });
		expect(store.data?.title).toBe('Live Episode');
		store.close();

		// Opening with archivedOnly=true must NOT hydrate from live cache, must pass { archived: true },
		// and must NOT trigger a secondary preferSeries fetch even when preferSeries=true.
		await store.open('ep-recycled', {
			serverId: 'srv-1',
			preferSeries: true,
			forceFetch: true,
			archivedOnly: true
		});
		expect(calls).toEqual([
			{ key: 'ep-recycled', serverId: 'srv-1', archived: undefined },
			{ key: 'ep-recycled', serverId: 'srv-1', archived: true }
		]);
		expect(store.isOpen).toBe(true);
		expect(store.data?.title).toBe('The Mentalist (Archived)');
		expect(store.data?.removedFromServer).toBe(true);
	});

	it('resets all modal state, timers, and missingKeys on reset() and clears singleton on clearRouteCache()/logout', async () => {
		vi.useFakeTimers();
		const adminPrincipal = makePrincipal({ accountId: 'acc-admin', role: 'ADMIN' });
		authStore.principal = adminPrincipal;

		const notFound = new MiruApiError(404, {
			type: 'https://miru.hononeko.app/errors/not-found',
			title: 'Not Found',
			status: 404,
			detail: 'Not found'
		});
		let missingCalls = 0;
		const store = new MediaDetailsModalStore(
			async (key) => {
				if (key === 'missing-1') {
					missingCalls++;
					throw notFound;
				}
				return makeDetails(key, 'Admin Film');
			},
			{ loadingRevealDelayMs: 120 }
		);

		await store.open('missing-1', { serverId: 'srv-1', title: 'Gone' });
		expect(store.unavailable?.ratingKey).toBe('missing-1');
		await store.open('rk-admin', { serverId: 'srv-1' });
		expect(store.isOpen).toBe(true);
		expect(store.data?.title).toBe('Admin Film');
		expect(store.ratingKey).toBe('rk-admin');
		expect(store.serverId).toBe('srv-1');

		store.reset();
		expect(store.isOpen).toBe(false);
		expect(store.data).toBeNull();
		expect(store.ratingKey).toBeNull();
		expect(store.serverId).toBeNull();
		expect(store.loading).toBe(false);
		expect(store.refreshing).toBe(false);
		expect(store.error).toBeNull();
		expect(store.errorRetryable).toBe(true);
		expect(store.unavailable).toBeNull();

		// missingKeys was cleared by reset(), so re-opening missing-1 issues a fresh fetch
		await store.open('missing-1', { serverId: 'srv-1' });
		expect(missingCalls).toBe(2);

		// Global singleton subscribes to onRouteCacheClear(), so logout wipes state and in-flight requests
		const pendingDetails = deferred<MediaDetailsResponse>();
		vi.spyOn(api, 'GET').mockReturnValueOnce(
			pendingDetails.promise.then((data) => ({
				data,
				response: new Response(null, { status: 200 })
			})) as never
		);
		vi.spyOn(api, 'POST').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		mediaDetailsModal.data = makeDetails('old-rk', 'Previous Admin Item');
		mediaDetailsModal.ratingKey = 'old-rk';
		mediaDetailsModal.serverId = 'srv-1';
		mediaDetailsModal.isOpen = true;

		const inFlight = mediaDetailsModal.open('secret-admin-rk', { serverId: 'srv-1' });
		await authStore.logout();

		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.data).toBeNull();
		expect(mediaDetailsModal.ratingKey).toBeNull();
		expect(mediaDetailsModal.serverId).toBeNull();
		expect(mediaDetailsModal.loading).toBe(false);
		expect(mediaDetailsModal.unavailable).toBeNull();

		// Switching to a regular user and resolving the old admin request must not populate state or routeCache
		const userPrincipal = makePrincipal({
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['mu-viewer']
		});
		authStore.principal = userPrincipal;
		pendingDetails.resolve(makeDetails('secret-admin-rk', 'Admin Restricted Details'));
		await inFlight;
		vi.advanceTimersByTime(300);

		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.data).toBeNull();
		expect(readRouteCache('media:details:srv-1:item:secret-admin-rk')).toBeNull();
	});

	it('discards in-flight primary, preferSeries, error, and reveal-timer completions if activeRouteCacheScope changes', async () => {
		vi.useFakeTimers();
		const adminPrincipal = makePrincipal({ accountId: 'acc-admin', role: 'ADMIN' });
		const userPrincipal = makePrincipal({
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['mu-viewer']
		});

		// 1. Primary fetch resolves after scope switches from Admin to User (without explicit reset)
		authStore.principal = adminPrincipal;
		const primary = deferred<MediaDetailsResponse>();
		const store = new MediaDetailsModalStore(() => primary.promise, { loadingRevealDelayMs: 120 });

		const primaryPending = store.open('54321', { serverId: 'srv-1' });
		authStore.principal = userPrincipal;

		// Reveal timer firing under the new scope must not open the prior scope's loading sheet
		vi.advanceTimersByTime(150);
		expect(store.isOpen).toBe(false);
		expect(store.loading).toBe(false);

		primary.resolve({
			...makeDetails('54321', 'Admin Only Metadata'),
			recentPlays: [
				{
					id: 'play-1',
					userId: 'other-user',
					username: 'alice',
					displayName: 'Alice',
					userDeactivated: false,
					ratingKey: '54321',
					mediaType: 'episode',
					title: 'Admin Only Metadata',
					durationMs: 2_820_000,
					viewOffsetMs: 2_679_000,
					watchedDurationSec: 2700,
					pausedDurationSec: 0,
					completionPercent: 95,
					isWatched: true,
					startedAtMs: 1000,
					stoppedAtMs: 2000,
					streamTech: { streamDecision: 'direct_play', hwTranscode: false },
					player: { playerName: 'Apple TV', playerPlatform: 'tvOS' }
				}
			]
		});
		await primaryPending;

		expect(store.isOpen).toBe(false);
		expect(store.data).toBeNull();
		expect(store.ratingKey).toBeNull();
		expect(store.loading).toBe(false);
		expect(readRouteCache('media:details:srv-1:item:54321')).toBeNull();

		// 2. Secondary preferSeries fetch resolves after scope switches from Admin to User
		authStore.principal = adminPrincipal;
		const seriesDeferred = deferred<MediaDetailsResponse>();
		const seriesStore = new MediaDetailsModalStore(
			async (key) => {
				if (key === '54000') return seriesDeferred.promise;
				return makeDetails(key, 'Ozymandias');
			},
			{ loadingRevealDelayMs: 120 }
		);
		const seriesPending = seriesStore.open('54321', { serverId: 'srv-1', preferSeries: true });
		await Promise.resolve();
		authStore.principal = userPrincipal;
		seriesDeferred.resolve({ ...makeDetails('54000', 'Breaking Bad'), mediaType: 'show' });
		await seriesPending;

		expect(seriesStore.isOpen).toBe(false);
		expect(seriesStore.data).toBeNull();
		expect(readRouteCache('media:details:srv-1:series:54321')).toBeNull();
		expect(readRouteCache('media:details:srv-1:item:54000')).toBeNull();

		// 3. Rejection (including 404) after scope switch must not poison missingKeys or show unavailable popover
		authStore.principal = adminPrincipal;
		const errDeferred = deferred<MediaDetailsResponse>();
		const errStore = new MediaDetailsModalStore(() => errDeferred.promise, { loadingRevealDelayMs: 120 });
		const errPending = errStore.open('404-key', { serverId: 'srv-1', title: 'Restricted' });
		authStore.principal = userPrincipal;
		errDeferred.reject(
			new MiruApiError(404, {
				type: 'https://miru.hononeko.app/errors/not-found',
				title: 'Not Found',
				status: 404,
				detail: 'Not found'
			})
		);
		await errPending;

		expect(errStore.isOpen).toBe(false);
		expect(errStore.unavailable).toBeNull();
		expect(errStore.error).toBeNull();
	});

	it('restores trigger focus on close unless restoreFocus is false, and supports in-modal Back history', async () => {
		const triggerBtn = document.createElement('button');
		triggerBtn.textContent = 'Open item';
		document.body.appendChild(triggerBtn);
		triggerBtn.focus();

		const store = new MediaDetailsModalStore(async (key) => {
			if (key === 'series-1') {
				return { ...makeDetails('series-1', 'Breaking Bad'), mediaType: 'show' };
			}
			return makeDetails(key, 'Ozymandias');
		});

		await store.open('ep-1', { serverId: 'srv-1', anchorEl: triggerBtn });
		expect(store.canGoBack).toBe(false);

		// Drill into parent series while modal is already open -> pushes ep-1 to history
		await store.open('series-1', { serverId: 'srv-1' });
		expect(store.data?.ratingKey).toBe('series-1');
		expect(store.canGoBack).toBe(true);
		expect(store.previousItem?.title).toBe('Ozymandias');

		// Going back restores ep-1 without pushing series-1 back onto history
		await store.back();
		expect(store.data?.ratingKey).toBe('ep-1');
		expect(store.canGoBack).toBe(false);

		// Closing restores focus to original trigger button
		const otherBtn = document.createElement('button');
		document.body.appendChild(otherBtn);
		otherBtn.focus();
		store.close();
		await Promise.resolve();
		expect(document.activeElement).toBe(triggerBtn);

		// Closing with restoreFocus: false leaves focus alone (for route navigation links)
		await store.open('ep-1', { serverId: 'srv-1', anchorEl: triggerBtn });
		otherBtn.focus();
		store.close({ restoreFocus: false });
		await Promise.resolve();
		expect(document.activeElement).toBe(otherBtn);

		triggerBtn.remove();
		otherBtn.remove();
	});

	it('aborts in-flight requests on close/supersede and cancels hidden cold opens on Escape', async () => {
		vi.useFakeTimers();
		const signals: AbortSignal[] = [];
		const req1 = deferred<MediaDetailsResponse>();
		const req2 = deferred<MediaDetailsResponse>();

		const store = new MediaDetailsModalStore(
			async (key, _serverId, options) => {
				if (options?.signal) signals.push(options.signal);
				return key === 'first' ? req1.promise : req2.promise;
			},
			{ loadingRevealDelayMs: 180 }
		);

		const p1 = store.open('first', { serverId: 'srv-1', title: 'Slow Film' });
		expect(store.pendingTitle).toBe('Slow Film');
		expect(store.isOpen).toBe(false);
		expect(signals[0]?.aborted).toBe(false);

		// Pressing Escape during the 180ms grace window cancels the pending open and aborts fetch
		window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
		expect(signals[0]?.aborted).toBe(true);
		expect(store.loading).toBe(false);
		expect(store.pendingTitle).toBeNull();
		req1.resolve(makeDetails('first', 'Slow Film'));
		await p1;
		expect(store.isOpen).toBe(false);

		// Opening a new item supersedes and aborts the previous in-flight request
		const p2 = store.open('second', { serverId: 'srv-1' });
		expect(signals[1]?.aborted).toBe(false);
		store.close();
		expect(signals[1]?.aborted).toBe(true);
		req2.resolve(makeDetails('second', 'Second Film'));
		await p2;
		vi.useRealTimers();
	});

	it('expires missingKeys after TTL and exposes errorStatus + errorCanViewRecordedStats on upstream outage', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date('2026-12-20T00:00:00Z'));

		let calls = 0;
		const store = new MediaDetailsModalStore(
			async (key) => {
				calls++;
				if (key === 'gone-key' && calls === 1) {
					throw new MiruApiError(404, {
						type: 'https://miru.hononeko.app/errors/not-found',
						title: 'Not Found',
						status: 404,
						detail: 'Not found'
					});
				}
				if (key === 'outage-key') {
					throw new MiruApiError(503, {
						type: 'https://miru.hononeko.app/errors/upstream-unavailable',
						title: 'Service Unavailable',
						status: 503,
						detail: 'Server offline'
					});
				}
				return makeDetails(key, 'Recovered Item');
			},
			{ missingKeyTtlMs: 60_000 }
		);

		await store.open('gone-key', { serverId: 'srv-1', title: 'Gone' });
		expect(calls).toBe(1);
		expect(store.unavailable?.ratingKey).toBe('gone-key');

		// Within TTL, cached miss avoids network call
		await store.open('gone-key', { serverId: 'srv-1', title: 'Gone' });
		expect(calls).toBe(1);

		// Past 60s TTL, store retries the live fetch and recovers
		vi.advanceTimersByTime(60_001);
		await store.open('gone-key', { serverId: 'srv-1', title: 'Gone' });
		expect(calls).toBe(2);
		expect(store.isOpen).toBe(true);
		expect(store.data?.title).toBe('Recovered Item');
		store.close();

		// 503 upstream outage records errorStatus and enables View Recorded Stats fallback
		await store.open('outage-key', { serverId: 'srv-1', title: 'Outage Show' });
		expect(store.isOpen).toBe(true);
		expect(store.errorStatus).toBe(503);
		expect(store.errorRetryable).toBe(true);
		expect(store.errorCanViewRecordedStats).toBe(true);
		vi.useRealTimers();
	});
});
