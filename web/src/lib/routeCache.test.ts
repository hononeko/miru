import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import {
	IMAGE_CACHE_MAX_ENTRIES,
	ROUTE_CACHE_MAX_ENTRIES,
	ROUTE_CACHE_TTL_MS,
	activeRouteCacheScope,
	clearRouteCache,
	deleteRouteCacheKey,
	evictCachedImageUrl,
	invalidateRouteCachePrefix,
	isCachedImageUrl,
	markCachedImageUrl,
	matchesRouteCachePrefix,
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

	it('exposes stable opaque activeRouteCacheScope tokens across LOCAL, OIDC, NONE, unlinked, and logged-out states', () => {
		const localAdmin = makePrincipal('acc-local');
		authStore.authMode = 'local';
		authStore.principal = localAdmin;
		const localScope = activeRouteCacheScope();
		expect(localScope).not.toBeNull();
		expect(localScope).not.toBe(localAdmin);
		expect(activeRouteCacheScope()).toBe(localScope);

		const oidcViewer: PrincipalResponse = {
			...makePrincipal('acc-oidc', 'USER', ['u-1']),
			authProvider: 'OIDC'
		};
		authStore.authMode = 'oidc';
		authStore.principal = oidcViewer;
		const oidcScope = activeRouteCacheScope();
		expect(oidcScope).not.toBeNull();
		expect(oidcScope).not.toBe(localScope);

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
		const noAuthScope = activeRouteCacheScope();
		expect(noAuthScope).not.toBeNull();
		expect(noAuthScope).not.toBe(localScope);
		expect(noAuthScope).not.toBe(oidcScope);
	});

	it('preserves scope token and cached entries across profile metadata edits, and rotates on role, link, account, logout, or clearRouteCache changes', () => {
		const initial: PrincipalResponse = {
			...makePrincipal('acc-1', 'USER', ['u-2', 'u-1']),
			displayName: 'Alice',
			avatarUrl: '/api/v1/users/acc-1/avatar?v=1'
		};
		authStore.principal = initial;
		const initialScope = activeRouteCacheScope();
		expect(initialScope).not.toBeNull();
		writeRouteCache('libraries:all', ['Movies'], 1_000);
		writeRouteCache('history:log:all', { items: ['play-1'] }, 1_000);

		// Profile metadata edits (displayName, avatarUrl, username, reordered linkedMediaUserIds) keep the same scope & cache!
		authStore.setPrincipal({
			...initial,
			displayName: 'Alice K',
			hasCustomDisplayName: true,
			avatarUrl: '/api/v1/users/acc-1/avatar?v=2',
			hasCustomAvatar: true,
			username: 'alice_k',
			linkedMediaUserIds: ['u-1', 'u-2']
		});
		expect(activeRouteCacheScope()).toBe(initialScope);
		expect(readRouteCache<string[]>('libraries:all', 1_100)).toEqual(['Movies']);
		expect(readRouteCache<{ items: string[] }>('history:log:all', 1_100)).toEqual({
			items: ['play-1']
		});

		// Changing linkedMediaUserIds rotates scope and isolates cache
		authStore.setPrincipal({
			...initial,
			linkedMediaUserIds: ['u-1', 'u-2', 'u-3']
		});
		const relinkedScope = activeRouteCacheScope();
		expect(relinkedScope).not.toBeNull();
		expect(relinkedScope).not.toBe(initialScope);
		expect(readRouteCache('libraries:all', 1_100)).toBeNull();

		writeRouteCache('libraries:all', ['Movies + Anime'], 1_200);

		// Changing role rotates scope and isolates cache
		authStore.setPrincipal({
			...initial,
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1', 'u-2', 'u-3']
		});
		const promotedScope = activeRouteCacheScope();
		expect(promotedScope).not.toBeNull();
		expect(promotedScope).not.toBe(relinkedScope);
		expect(readRouteCache('libraries:all', 1_300)).toBeNull();

		// Becoming unlinked sets scope to null
		authStore.setPrincipal({
			...initial,
			role: 'USER',
			linkedMediaUserIds: []
		});
		expect(activeRouteCacheScope()).toBeNull();

		// Re-acquiring scope then clearing rotates scope token even when principal stays unchanged
		authStore.setPrincipal(initial);
		const preClearScope = activeRouteCacheScope();
		expect(preClearScope).not.toBeNull();
		writeRouteCache('libraries:all', ['Before Clear'], 1_400);
		clearRouteCache();
		const postClearScope = activeRouteCacheScope();
		expect(postClearScope).not.toBeNull();
		expect(postClearScope).not.toBe(preClearScope);
		expect(readRouteCache('libraries:all', 1_500)).toBeNull();

		// Switching principal to null and back to the same accountId rotates scope
		authStore.principal = null;
		expect(activeRouteCacheScope()).toBeNull();
		authStore.principal = { ...initial };
		const reLoginScope = activeRouteCacheScope();
		expect(reLoginScope).not.toBeNull();
		expect(reLoginScope).not.toBe(postClearScope);
	});

	it('matches prefixes on colon segment boundaries without colliding across sibling keys', () => {
		expect(matchesRouteCachePrefix('admin:backups', 'admin:backups')).toBe(true);
		expect(matchesRouteCachePrefix('admin:backups:list', 'admin:backups')).toBe(true);
		expect(matchesRouteCachePrefix('admin:backups:list', 'admin:backups:')).toBe(true);
		expect(matchesRouteCachePrefix('admin:backups-s3', 'admin:backups')).toBe(false);
		expect(matchesRouteCachePrefix('admin:backups-s3', 'admin:backups:')).toBe(false);
		expect(matchesRouteCachePrefix('users:all', 'user')).toBe(false);
		expect(matchesRouteCachePrefix('users:all', 'user:')).toBe(false);
		expect(matchesRouteCachePrefix('user:detail:1:all', 'user:')).toBe(true);
		expect(matchesRouteCachePrefix('stats:request-funnel-me:acc-1:all', 'stats:request-funnel')).toBe(false);
		expect(matchesRouteCachePrefix('stats:request-funnel:90d:all:all', 'stats:request-funnel')).toBe(true);
		expect(matchesRouteCachePrefix('anything', '')).toBe(false);
		expect(matchesRouteCachePrefix('anything', ':')).toBe(false);

		writeRouteCache('admin:backups', { backups: [] }, 1_000);
		writeRouteCache('admin:backups-s3', { configured: true }, 1_000);
		writeRouteCache('users:all', ['alice'], 1_000);
		writeRouteCache('user:detail:u-1:all', { id: 'u-1' }, 1_000);

		expect(invalidateRouteCachePrefix('admin:backups')).toBe(1);
		expect(readRouteCache('admin:backups', 1_100)).toBeNull();
		expect(readRouteCache('admin:backups-s3', 1_100)).toEqual({ configured: true });

		expect(invalidateRouteCachePrefix('user')).toBe(1);
		expect(readRouteCache('user:detail:u-1:all', 1_100)).toBeNull();
		expect(readRouteCache('users:all', 1_100)).toEqual(['alice']);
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

	it('scopes loaded image URLs to RouteCacheScope and evicts oldest entries at capacity', () => {
		const userA = makePrincipal('acc-img-a', 'USER', ['u-1']);
		authStore.principal = userA;

		markCachedImageUrl('/api/v1/media/1/thumb');
		expect(isCachedImageUrl('/api/v1/media/1/thumb')).toBe(true);

		// Profile metadata edits preserve RouteCacheScope and keep cached image URLs warm
		authStore.setPrincipal({ ...userA, displayName: 'Updated Name' });
		expect(isCachedImageUrl('/api/v1/media/1/thumb')).toBe(true);

		// Changing linked media users rotates RouteCacheScope and resets image URL cache
		authStore.setPrincipal({ ...userA, linkedMediaUserIds: ['u-1', 'u-2'] });
		expect(isCachedImageUrl('/api/v1/media/1/thumb')).toBe(false);

		markCachedImageUrl('/api/v1/media/2/thumb');
		expect(isCachedImageUrl('/api/v1/media/2/thumb')).toBe(true);

		// Switching account or becoming unlinked/logged-out isolates and disables caching
		authStore.principal = makePrincipal('acc-img-b', 'ADMIN');
		expect(isCachedImageUrl('/api/v1/media/2/thumb')).toBe(false);

		authStore.principal = null;
		markCachedImageUrl('/api/v1/media/anon/thumb');
		expect(isCachedImageUrl('/api/v1/media/anon/thumb')).toBe(false);

		authStore.principal = makePrincipal('acc-unlinked', 'USER', []);
		markCachedImageUrl('/api/v1/media/unlinked/thumb');
		expect(isCachedImageUrl('/api/v1/media/unlinked/thumb')).toBe(false);

		// Bounded FIFO eviction within an active scope
		authStore.principal = makePrincipal('acc-cap', 'ADMIN');
		for (let i = 0; i < IMAGE_CACHE_MAX_ENTRIES + 3; i++) {
			markCachedImageUrl(`/api/v1/media/item-${i}/thumb`);
		}
		expect(isCachedImageUrl('/api/v1/media/item-0/thumb')).toBe(false);
		expect(isCachedImageUrl('/api/v1/media/item-2/thumb')).toBe(false);
		expect(isCachedImageUrl('/api/v1/media/item-3/thumb')).toBe(true);
		expect(isCachedImageUrl(`/api/v1/media/item-${IMAGE_CACHE_MAX_ENTRIES + 2}/thumb`)).toBe(true);
	});
});
