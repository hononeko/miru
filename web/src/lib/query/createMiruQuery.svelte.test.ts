import { flushSync } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MiruApiError } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import {
	createMiruQuery,
	invalidateMiruQueries,
	queryKeys,
	setMiruQueryData
} from './createMiruQuery.svelte';

function makePrincipal(
	accountId: string,
	role: 'ADMIN' | 'USER' = 'ADMIN',
	linkedMediaUserIds: string[] = ['u-1'],
	authProvider: 'LOCAL' | 'OIDC' = 'LOCAL'
): PrincipalResponse {
	return {
		accountId,
		username: accountId,
		email: null,
		role,
		linkedMediaUserIds,
		authSource: 'SESSION_COOKIE',
		authProvider,
		avatarUrl: null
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

async function flushMicrotasks() {
	for (let i = 0; i < 4; i++) {
		await Promise.resolve();
	}
}

describe('createMiruQuery', () => {
	const disposers: Array<() => void> = [];

	function mount<T>(fn: () => T): { value: T; unmount: () => void } {
		let value!: T;
		const unmount = $effect.root(() => {
			value = fn();
		});
		disposers.push(unmount);
		flushSync();
		return {
			value,
			unmount: () => {
				unmount();
				const idx = disposers.indexOf(unmount);
				if (idx >= 0) disposers.splice(idx, 1);
			}
		};
	}

	beforeEach(() => {
		clearRouteCache();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = makePrincipal('acc-1');
	});

	afterEach(() => {
		for (const dispose of disposers.splice(0)) {
			dispose();
		}
		vi.useRealTimers();
		vi.restoreAllMocks();
		clearRouteCache();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	it('aborts in-flight AbortSignal on rapid filter/key switch and ignores late stale responses', async () => {
		const signals: AbortSignal[] = [];
		const req30d = deferred<string>();
		const req7d = deferred<string>();

		let range = $state<'30d' | '7d'>('30d');
		const { value: query } = mount(() =>
			createMiruQuery<string>(() => ({
				key: `history:overview:${range}`,
				fetcher: (signal) => {
					signals.push(signal);
					return range === '30d' ? req30d.promise : req7d.promise;
				}
			}))
		);

		expect(signals).toHaveLength(1);
		expect(signals[0].aborted).toBe(false);
		expect(query.loading).toBe(true);

		// Rapid switch 30d -> 7d aborts the 30d request
		range = '7d';
		flushSync();

		expect(signals).toHaveLength(2);
		expect(signals[0].aborted).toBe(true);
		expect(signals[1].aborted).toBe(false);

		// Resolve 7d first, then late 30d arrives and must be ignored
		req7d.resolve('data-7d');
		await flushMicrotasks();
		expect(query.data).toBe('data-7d');
		expect(query.loading).toBe(false);

		req30d.resolve('stale-30d');
		await flushMicrotasks();
		expect(query.data).toBe('data-7d');
		expect(readRouteCache('history:overview:30d')).toBeNull();
		expect(readRouteCache('history:overview:7d')).toBe('data-7d');
	});

	it('deduplicates ref-counted in-flight fetches across dual mounts and only aborts when all unmount', async () => {
		const req = deferred<string>();
		const signals: AbortSignal[] = [];
		const fetcher = vi.fn((signal: AbortSignal) => {
			signals.push(signal);
			return req.promise;
		});

		const first = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'users:all',
				fetcher
			}))
		);
		const second = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'users:all',
				fetcher
			}))
		);

		expect(fetcher).toHaveBeenCalledTimes(1);
		expect(signals[0].aborted).toBe(false);

		// Unmounting first subscriber keeps the shared request alive for second subscriber
		first.unmount();
		expect(signals[0].aborted).toBe(false);

		req.resolve('shared-users');
		await flushMicrotasks();
		expect(second.value.data).toBe('shared-users');
		expect(second.value.loading).toBe(false);

		// Verify abort when BOTH unmount while in flight
		const req2 = deferred<string>();
		const signals2: AbortSignal[] = [];
		const fetcher2 = vi.fn((signal: AbortSignal) => {
			signals2.push(signal);
			return req2.promise;
		});
		const a = mount(() => createMiruQuery<string>(() => ({ key: 'users:srv-2', fetcher: fetcher2 })));
		const b = mount(() => createMiruQuery<string>(() => ({ key: 'users:srv-2', fetcher: fetcher2 })));
		expect(fetcher2).toHaveBeenCalledTimes(1);
		a.unmount();
		expect(signals2[0].aborted).toBe(false);
		b.unmount();
		expect(signals2[0].aborted).toBe(true);
	});

	it('hydrates synchronously on frame 0 and respects staleTimeMs fresh skip vs staleTimeMs=0 SWR', async () => {
		writeRouteCache('wrapped:2025:plays:self:utc', 'cached-2025');
		const freshFetcher = vi.fn(async () => 'network-2025');

		const fresh = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'wrapped:2025:plays:self:utc',
				staleTimeMs: 60_000,
				fetcher: freshFetcher
			}))
		);
		// Hydrated synchronously on frame 0 and skipped network fetch
		expect(fresh.value.data).toBe('cached-2025');
		expect(fresh.value.loading).toBe(false);
		expect(fresh.value.hasLoaded).toBe(true);
		expect(freshFetcher).not.toHaveBeenCalled();

		// Default staleTimeMs = 0 hydrates synchronously AND revalidates in background
		writeRouteCache('users:all', 'cached-users');
		const swrReq = deferred<string>();
		const swrFetcher = vi.fn(() => swrReq.promise);

		const swr = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'users:all',
				fetcher: swrFetcher
			}))
		);
		expect(swr.value.data).toBe('cached-users');
		expect(swr.value.loading).toBe(false);
		expect(swr.value.fetching).toBe(true);
		expect(swrFetcher).toHaveBeenCalledTimes(1);

		swrReq.resolve('fresh-users');
		await flushMicrotasks();
		expect(swr.value.data).toBe('fresh-users');
		expect(swr.value.fetching).toBe(false);
	});

	it('delays refreshing state by 150ms so fast LAN fetches never flicker', async () => {
		vi.useFakeTimers();
		writeRouteCache('history:log:all', 'initial');

		// Fast 20ms fetch: refreshing stays false
		const fastReq = deferred<string>();
		const fast = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'history:log:all',
				fetcher: () => fastReq.promise
			}))
		);
		vi.advanceTimersByTime(20);
		expect(fast.value.refreshing).toBe(false);
		fastReq.resolve('updated-fast');
		await flushMicrotasks();
		vi.advanceTimersByTime(200);
		expect(fast.value.refreshing).toBe(false);
		fast.unmount();

		// Slow 200ms fetch: refreshing turns true at 150ms, then false on settle
		const slowReq = deferred<string>();
		const slow = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'history:log:all',
				fetcher: () => slowReq.promise
			}))
		);
		vi.advanceTimersByTime(149);
		expect(slow.value.refreshing).toBe(false);
		vi.advanceTimersByTime(1);
		expect(slow.value.refreshing).toBe(true);
		slowReq.resolve('updated-slow');
		await flushMicrotasks();
		expect(slow.value.refreshing).toBe(false);
	});

	it('supports cross-route prefix invalidation (deduped on dual mounts) and optimistic setMiruQueryData', async () => {
		writeRouteCache('users:all', ['alice']);
		writeRouteCache('user:detail:u-1:all', { name: 'Alice' });
		writeRouteCache('history:users:all', ['alice']);
		writeRouteCache('libraries:all', ['Movies']);

		let callCount = 0;
		const fetcher = vi.fn(async () => [`alice-${++callCount}`]);

		const subA = mount(() => createMiruQuery<string[]>(() => ({ key: 'users:all', fetcher })));
		const subB = mount(() => createMiruQuery<string[]>(() => ({ key: 'users:all', fetcher })));
		await flushMicrotasks();
		expect(fetcher).toHaveBeenCalledTimes(1);
		expect(subA.value.data).toEqual(['alice-1']);
		expect(subB.value.data).toEqual(['alice-1']);

		// Optimistic update updates cache + both mounted subscribers immediately
		setMiruQueryData<string[]>('users:all', (prev) => [...(prev ?? []), 'bob']);
		expect(subA.value.data).toEqual(['alice-1', 'bob']);
		expect(subB.value.data).toEqual(['alice-1', 'bob']);
		expect(readRouteCache('users:all')).toEqual(['alice-1', 'bob']);

		// Cross-route prefix invalidation evicts matching keys, leaves unrelated keys intact, and triggers 1 shared refetch
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
		expect(fetcher).toHaveBeenCalledTimes(2);
		expect(subA.value.data).toEqual(['alice-2']);
		expect(subB.value.data).toEqual(['alice-2']);
		expect(readRouteCache('user:detail:u-1:all')).toBeNull();
		expect(readRouteCache('history:users:all')).toBeNull();
		expect(readRouteCache('libraries:all')).toEqual(['Movies']);
	});

	it('enforces principal isolation and aborts in-flight requests on clearRouteCache across LOCAL, OIDC, NONE, and isUnlinkedUser', async () => {
		// 1. LOCAL principal A in-flight aborted on clearRouteCache()
		const reqA = deferred<string>();
		let signalA!: AbortSignal;
		const q = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'users:all',
				fetcher: (sig) => {
					signalA = sig;
					return reqA.promise;
				}
			}))
		);
		expect(signalA.aborted).toBe(false);
		clearRouteCache();
		expect(signalA.aborted).toBe(true);
		reqA.resolve('leaked-a');
		await flushMicrotasks();
		expect(q.value.data).toBeNull();
		expect(readRouteCache('users:all')).toBeNull();
		q.unmount();

		// 2. Principal switch (LOCAL -> OIDC) isolates cache and prevents cross-account writes
		const reqLocal = deferred<string>();
		const reqOidc = deferred<string>();
		const q2 = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'history:log:all',
				fetcher: () =>
					authStore.principal?.authProvider === 'OIDC' ? reqOidc.promise : reqLocal.promise
			}))
		);
		authStore.authMode = 'oidc';
		authStore.principal = makePrincipal('acc-oidc', 'USER', ['u-2'], 'OIDC');
		flushSync();

		reqLocal.resolve('local-secret');
		await flushMicrotasks();
		expect(q2.value.data).toBeNull();
		expect(readRouteCache('history:log:all')).toBeNull();

		reqOidc.resolve('oidc-data');
		await flushMicrotasks();
		expect(q2.value.data).toBe('oidc-data');

		// 3. Unlinked user disables query and clears data
		authStore.principal = makePrincipal('acc-unlinked', 'USER', [], 'OIDC');
		flushSync();
		expect(q2.value.data).toBeNull();
		expect(q2.value.loading).toBe(false);

		// 4. NONE auth mode with persisted no-auth admin principal caches and works cleanly
		authStore.authMode = 'none';
		authStore.principal = {
			...makePrincipal('system-noauth-admin', 'ADMIN', []),
			username: '__miru_noauth_admin__',
			authProvider: 'NONE',
			authSource: 'NO_AUTH'
		};
		const noneFetcher = vi.fn(async () => 'none-data');
		const qNone = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'libraries:all',
				fetcher: noneFetcher
			}))
		);
		await flushMicrotasks();
		expect(qNone.value.data).toBe('none-data');
		expect(readRouteCache('libraries:all')).toBe('none-data');
	});

	it('extracts MiruApiError detail, exposes errorObject, and respects keepPreviousData predicate and clearOnError', async () => {
		const apiErr = new MiruApiError(403, { title: 'Forbidden', detail: 'Library not shared' });
		let section = $state('sec-1');
		let failNext = false;

		const { value: q } = mount(() =>
			createMiruQuery<string>(() => ({
				key: `libraries:section:${section}`,
				clearOnError: true,
				keepPreviousData: (prev, next) => prev === next,
				fallbackError: 'Fallback error',
				fetcher: async () => {
					if (failNext) throw apiErr;
					return `loaded-${section}`;
				}
			}))
		);

		await flushMicrotasks();
		expect(q.data).toBe('loaded-sec-1');
		expect(q.error).toBeNull();

		// Switching section with keepPreviousData returning false clears data immediately
		failNext = true;
		section = 'sec-2';
		flushSync();
		expect(q.data).toBeNull();

		await flushMicrotasks();
		expect(q.error).toBe('Library not shared');
		expect(q.errorObject).toBe(apiErr);
		expect(q.data).toBeNull();
	});

	it('invalidates cross-route prefixes on segment boundaries without colliding across sibling keys', async () => {
		writeRouteCache('libraries:all', ['Movies']);
		writeRouteCache('libraries:recent:all', ['Dune']);
		writeRouteCache('libraries:hygiene:all', { totalStaleCount: 2 });
		writeRouteCache('libraries:section:srv-1:sec-1', { title: 'Movies' });
		writeRouteCache(queryKeys.adminServers(), {
			servers: [],
			maxServers: 10,
			activeCount: 0,
			encryptionKeyConfigured: true
		});
		writeRouteCache(queryKeys.adminBackups(), { backups: [] });
		writeRouteCache(queryKeys.adminBackupsS3(), { configured: true });
		writeRouteCache('history:log:all', { items: [] });

		await invalidateMiruQueries('libraries:');
		expect(readRouteCache('libraries:all')).toBeNull();
		expect(readRouteCache('libraries:recent:all')).toBeNull();
		expect(readRouteCache('libraries:hygiene:all')).toBeNull();
		expect(readRouteCache('libraries:section:srv-1:sec-1')).toBeNull();
		expect(readRouteCache(queryKeys.adminServers())).toEqual({
			servers: [],
			maxServers: 10,
			activeCount: 0,
			encryptionKeyConfigured: true
		});
		expect(readRouteCache('history:log:all')).toEqual({ items: [] });

		// Segment-boundary matching: 'admin:backups' does NOT evict 'admin:backups-s3', and 'admin:console' evicts 'admin:console:servers'
		await invalidateMiruQueries(queryKeys.adminBackups());
		expect(readRouteCache(queryKeys.adminBackups())).toBeNull();
		expect(readRouteCache(queryKeys.adminBackupsS3())).toEqual({ configured: true });

		writeRouteCache('libraries:all', ['Movies']);
		await invalidateMiruQueries(queryKeys.adminConsole(), 'libraries:');
		expect(readRouteCache(queryKeys.adminServers())).toBeNull();
		expect(readRouteCache('libraries:all')).toBeNull();
		expect(readRouteCache('history:log:all')).toEqual({ items: [] });
	});

	it('keeps mounted queries and cached data alive on profile metadata edits while resetting on role or link changes', async () => {
		const initial = makePrincipal('acc-1', 'USER', ['u-1']);
		authStore.principal = initial;
		writeRouteCache('libraries:all', ['Movies']);

		const fetcher = vi.fn(async () => 'history-data');
		const { value: query } = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'history:log:all',
				fetcher
			}))
		);
		await flushMicrotasks();
		expect(query.data).toBe('history-data');
		expect(fetcher).toHaveBeenCalledTimes(1);

		// Profile metadata edit keeps the same RouteCacheScope -> zero refetch, zero cache eviction
		authStore.setPrincipal({
			...initial,
			displayName: 'Updated Name',
			avatarUrl: '/api/v1/users/acc-1/avatar?v=2',
			username: 'renamed'
		});
		flushSync();
		await flushMicrotasks();
		expect(fetcher).toHaveBeenCalledTimes(1);
		expect(query.data).toBe('history-data');
		expect(readRouteCache('libraries:all')).toEqual(['Movies']);

		// Linking an additional media user rotates RouteCacheScope -> resets cache and refetches
		authStore.setPrincipal({
			...initial,
			linkedMediaUserIds: ['u-1', 'u-2']
		});
		flushSync();
		await flushMicrotasks();
		expect(fetcher).toHaveBeenCalledTimes(2);
		expect(readRouteCache('libraries:all')).toBeNull();
	});

	it('preserves optimistic setMiruQueryData updates when an in-flight fetch settles later', async () => {
		const req = deferred<string[]>();
		let capturedSignal!: AbortSignal;
		const { value: query } = mount(() =>
			createMiruQuery<string[]>(() => ({
				key: 'users:optimistic',
				fetcher: (signal) => {
					capturedSignal = signal;
					return req.promise;
				}
			}))
		);

		expect(query.fetching).toBe(true);
		expect(capturedSignal.aborted).toBe(false);

		// Optimistic update aborts in-flight fetch and updates subscriber + cache immediately
		setMiruQueryData<string[]>('users:optimistic', ['optimistic-alice']);
		expect(capturedSignal.aborted).toBe(true);
		expect(query.data).toEqual(['optimistic-alice']);
		expect(query.dataKey).toBe('users:optimistic');
		expect(query.fetching).toBe(false);
		expect(query.loading).toBe(false);
		expect(readRouteCache('users:optimistic')).toEqual(['optimistic-alice']);

		// Late resolution from the superseded fetch must not clobber optimistic state or cache
		req.resolve(['stale-server-list']);
		await flushMicrotasks();
		expect(query.data).toEqual(['optimistic-alice']);
		expect(query.dataKey).toBe('users:optimistic');
		expect(readRouteCache('users:optimistic')).toEqual(['optimistic-alice']);
	});

	it('tracks dataKey accurately for pre-effect cache updates and avoids stale option closures without refetching', async () => {
		let key = $state<string | null>(null);
		let label = $state('v1');
		const successCalls: Array<{ label: string; value: string }> = [];
		const req = deferred<string>();
		const fetcher = vi.fn(() => req.promise);

		const { value: query } = mount(() =>
			createMiruQuery<string>(() => {
				const currentLabel = label;
				return {
					key,
					fetcher,
					onSuccess: (value) => successCalls.push({ label: currentLabel, value })
				};
			})
		);

		// Switch key and push optimistic cache data BEFORE $effect flushes activeKey
		key = 'users:pre-effect';
		setMiruQueryData<string>('users:pre-effect', 'pre-effect-value');
		expect(query.data).toBe('pre-effect-value');
		expect(query.dataKey).toBe('users:pre-effect');
		expect(query.loading).toBe(false);

		// Flushing $effect starts SWR background revalidation without flashing loading = true
		flushSync();
		expect(fetcher).toHaveBeenCalledTimes(1);
		expect(query.loading).toBe(false);
		expect(query.fetching).toBe(true);

		// Changing non-key reactive state read inside getOptions must NOT trigger a refetch
		// and must be observed by onSuccess when the in-flight fetch settles
		label = 'v2';
		flushSync();
		expect(fetcher).toHaveBeenCalledTimes(1);

		req.resolve('fresh-value');
		await flushMicrotasks();
		expect(query.data).toBe('fresh-value');
		expect(successCalls).toEqual([{ label: 'v2', value: 'fresh-value' }]);
	});

	it('supports allowUnlinked opt-in without polluting routeCache while keeping default queries blocked for unlinked users', async () => {
		authStore.principal = makePrincipal('acc-unlinked-1', 'USER', []);
		expect(authStore.isUnlinkedUser).toBe(true);

		const defaultFetcher = vi.fn(async () => 'should-not-run');
		const blocked = mount(() =>
			createMiruQuery<string>(() => ({
				key: 'history:overview:30d',
				fetcher: defaultFetcher
			}))
		);
		expect(defaultFetcher).not.toHaveBeenCalled();
		expect(blocked.value.loading).toBe(false);
		expect(blocked.value.data).toBeNull();

		const signals: AbortSignal[] = [];
		let callCount = 0;
		const req1 = deferred<string>();
		const req2 = deferred<string>();
		const req3 = deferred<string>();
		const optInFetcher = vi.fn((signal: AbortSignal) => {
			signals.push(signal);
			callCount += 1;
			if (callCount === 1) return req1.promise;
			if (callCount === 2) return req2.promise;
			return req3.promise;
		});

		const optIn = mount(() =>
			createMiruQuery<string>(() => ({
				key: queryKeys.selfLinkOptions(),
				allowUnlinked: true,
				fetcher: optInFetcher
			}))
		);

		expect(optInFetcher).toHaveBeenCalledTimes(1);
		expect(optIn.value.loading).toBe(true);
		req1.resolve('options-for-acc-1');
		await flushMicrotasks();
		expect(optIn.value.data).toBe('options-for-acc-1');
		expect(optIn.value.loading).toBe(false);
		// Unlinked scope is null so routeCache stays empty
		expect(readRouteCache(queryKeys.selfLinkOptions())).toBeNull();

		// invalidateMiruQueries refetches mounted allowUnlinked subscribers
		const invPromise = invalidateMiruQueries(queryKeys.selfLinkOptions());
		expect(optInFetcher).toHaveBeenCalledTimes(2);
		req2.resolve('options-refreshed');
		await invPromise;
		await flushMicrotasks();
		expect(optIn.value.data).toBe('options-refreshed');

		// Switching to a different unlinked account resets state and refetches cleanly
		authStore.principal = makePrincipal('acc-unlinked-2', 'USER', []);
		flushSync();
		expect(optIn.value.data).toBeNull();
		expect(optInFetcher).toHaveBeenCalledTimes(3);
		req3.resolve('options-for-acc-2');
		await flushMicrotasks();
		expect(optIn.value.data).toBe('options-for-acc-2');
		expect(signals).toHaveLength(3);
	});
});
