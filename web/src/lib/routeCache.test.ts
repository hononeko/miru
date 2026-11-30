import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import {
	ROUTE_CACHE_MAX_ENTRIES,
	ROUTE_CACHE_TTL_MS,
	clearRouteCache,
	evictCachedImageUrl,
	isCachedImageUrl,
	markCachedImageUrl,
	readRouteCache,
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
});
