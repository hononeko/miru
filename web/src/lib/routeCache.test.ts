import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import {
	ROUTE_CACHE_MAX_ENTRIES,
	ROUTE_CACHE_TTL_MS,
	activeRouteCacheScope,
	clearRouteCache,
	deleteRouteCacheKey,
	evictCachedImageUrl,
	invalidateRouteCachePrefix,
	isCachedImageUrl,
	markCachedImageUrl,
	onRouteCacheClear,
	readRouteCache,
	readRouteCacheEntry,
	writeRouteCache
} from './routeCache';

function makePrincipal(accountId: string, role: 'ADMIN' | 'USER' = 'ADMIN', linked: string[] = []): PrincipalResponse {
	return {
		accountId,
		username: accountId,
		email: null,
		role,
		linkedMediaUserIds: linked,
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		avatarUrl: null
	};
}

describe('routeCache', () => {
	beforeEach(() => {
		clearRouteCache();
		authStore.authMode = 'local';
		authStore.principal = makePrincipal('acc-1');
	});

	afterEach(() => {
		clearRouteCache();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	it('isolates cached entries across principal instances and expires entries past TTL', () => {
		writeRouteCache('users:all', ['alice'], 1_000);
		expect(readRouteCache<string[]>('users:all', 1_500)).toEqual(['alice']);
		expect(readRouteCache<string[]>('users:all', 1_000 + ROUTE_CACHE_TTL_MS + 1)).toBeNull();

		writeRouteCache('users:all', ['bob'], 2_000);
		authStore.principal = makePrincipal('acc-2');
		expect(readRouteCache<string[]>('users:all', 2_100)).toBeNull();
	});

	it('ignores reads/writes for unauthenticated or unlinked viewers and supports none auth mode', () => {
		authStore.principal = makePrincipal('acc-unlinked', 'USER', []);
		writeRouteCache('history:log:all', { items: ['hidden'] }, 1_000);
		expect(readRouteCache('history:log:all', 1_000)).toBeNull();

		authStore.principal = null;
		authStore.authMode = 'local';
		writeRouteCache('history:log:all', { items: ['anon'] }, 1_000);
		expect(readRouteCache('history:log:all', 1_000)).toBeNull();

		authStore.authMode = 'none';
		writeRouteCache('history:log:all', { items: ['no-principal'] }, 1_000);
		expect(readRouteCache('history:log:all', 1_000)).toBeNull();

		authStore.principal = {
			...makePrincipal('system-noauth-admin', 'ADMIN', []),
			username: '__miru_noauth_admin__',
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		writeRouteCache('history:log:all', { items: ['open'] }, 1_000);
		expect(readRouteCache('history:log:all', 1_000)).toEqual({ items: ['open'] });
	});

	it('evicts oldest route entry past max capacity and manages cached image URLs', () => {
		for (let i = 0; i < ROUTE_CACHE_MAX_ENTRIES + 5; i++) {
			writeRouteCache(`k-${i}`, i, 1_000);
		}
		expect(readRouteCache<number>('k-0', 1_000)).toBeNull();
		expect(readRouteCache<number>(`k-${ROUTE_CACHE_MAX_ENTRIES + 4}`, 1_000)).toBe(
			ROUTE_CACHE_MAX_ENTRIES + 4
		);

		markCachedImageUrl('/api/v1/users/u-1/avatar');
		expect(isCachedImageUrl('/api/v1/users/u-1/avatar')).toBe(true);
		evictCachedImageUrl('/api/v1/users/u-1/avatar');
		expect(isCachedImageUrl('/api/v1/users/u-1/avatar')).toBe(false);

		markCachedImageUrl('/api/v1/media/m-1/thumb');
		clearRouteCache();
		expect(isCachedImageUrl('/api/v1/media/m-1/thumb')).toBe(false);
		expect(readRouteCache<number>(`k-${ROUTE_CACHE_MAX_ENTRIES + 4}`, 1_000)).toBeNull();
	});

	it('exposes activeRouteCacheScope across LOCAL, OIDC, NONE, unlinked, and logged-out states', () => {
		const localAdmin = makePrincipal('acc-local');
		authStore.authMode = 'local';
		authStore.principal = localAdmin;
		expect(activeRouteCacheScope()).toBe(authStore.principal);

		const oidcViewer: PrincipalResponse = {
			...makePrincipal('acc-oidc', 'USER', ['u-1']),
			authProvider: 'OIDC'
		};
		authStore.authMode = 'oidc';
		authStore.principal = oidcViewer;
		expect(activeRouteCacheScope()).toBe(authStore.principal);

		authStore.principal = makePrincipal('acc-unlinked', 'USER', []);
		expect(activeRouteCacheScope()).toBeNull();

		authStore.principal = null;
		expect(activeRouteCacheScope()).toBeNull();

		authStore.authMode = 'none';
		expect(activeRouteCacheScope()).toBeNull();

		const noAuthAdmin: PrincipalResponse = {
			...makePrincipal('system-noauth-admin', 'ADMIN', []),
			username: '__miru_noauth_admin__',
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		authStore.principal = noAuthAdmin;
		expect(activeRouteCacheScope()).toBe(authStore.principal);
	});

	it('returns entry timestamps, supports key deletion, prefix invalidation, and clear listeners', () => {
		writeRouteCache('users:all', ['alice'], 5_000);
		writeRouteCache('users:srv-1', ['bob'], 5_100);
		writeRouteCache('history:users:all', ['alice'], 5_200);
		writeRouteCache('libraries:all', ['movies'], 5_300);

		expect(readRouteCacheEntry<string[]>('users:all', 5_500)).toEqual({
			value: ['alice'],
			writtenAtMs: 5_000
		});
		expect(readRouteCacheEntry<string[]>('users:all', 5_000 + ROUTE_CACHE_TTL_MS + 1)).toBeNull();

		expect(deleteRouteCacheKey('users:srv-1')).toBe(true);
		expect(deleteRouteCacheKey('users:srv-1')).toBe(false);
		expect(readRouteCache('users:srv-1', 5_500)).toBeNull();

		writeRouteCache('users:all', ['alice'], 5_000);
		writeRouteCache('users:srv-2', ['carol'], 5_100);
		expect(invalidateRouteCachePrefix('users:')).toBe(2);
		expect(readRouteCache('users:all', 5_500)).toBeNull();
		expect(readRouteCache('users:srv-2', 5_500)).toBeNull();
		expect(readRouteCache('history:users:all', 5_500)).toEqual(['alice']);
		expect(readRouteCache('libraries:all', 5_500)).toEqual(['movies']);

		const listenerA = vi.fn();
		const listenerB = vi.fn();
		const unsubA = onRouteCacheClear(listenerA);
		const unsubB = onRouteCacheClear(listenerB);
		clearRouteCache();
		expect(listenerA).toHaveBeenCalledTimes(1);
		expect(listenerB).toHaveBeenCalledTimes(1);

		unsubA();
		clearRouteCache();
		expect(listenerA).toHaveBeenCalledTimes(1);
		expect(listenerB).toHaveBeenCalledTimes(2);
		unsubB();
	});
});
