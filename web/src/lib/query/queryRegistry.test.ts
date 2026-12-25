import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PrincipalResponse } from '$api/types';
import {
	activeRouteCacheScope,
	clearRouteCache,
	readRouteCache,
	writeRouteCache
} from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { queryKeys } from './queryKeys';
import {
	acquireInFlight,
	invalidateMiruQueries,
	querySubscribers,
	type QuerySubscriber
} from './queryRegistry';

function makeAdminPrincipal(): PrincipalResponse {
	return {
		accountId: 'acc-admin',
		username: 'admin',
		email: null,
		role: 'ADMIN',
		linkedMediaUserIds: ['u-1'],
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		avatarUrl: null
	};
}

describe('queryRegistry segment-boundary invalidation', () => {
	const addedSubscribers: QuerySubscriber[] = [];

	function registerSubscriber(key: string): {
		subscriber: QuerySubscriber;
		onInvalidate: ReturnType<typeof vi.fn>;
	} {
		const onInvalidate = vi.fn(async () => {});
		const subscriber: QuerySubscriber = {
			scope: () => activeRouteCacheScope(),
			key: () => key,
			enabled: () => true,
			onCacheUpdate: () => {},
			onInvalidate
		};
		querySubscribers.add(subscriber);
		addedSubscribers.push(subscriber);
		return { subscriber, onInvalidate };
	}

	beforeEach(() => {
		clearRouteCache();
		authStore.principal = makeAdminPrincipal();
	});

	afterEach(() => {
		for (const sub of addedSubscribers.splice(0)) {
			querySubscribers.delete(sub);
		}
		clearRouteCache();
		authStore.principal = null;
	});

	it('invalidates cache, aborts in-flight requests, and refetches subscribers only on segment boundaries', async () => {
		const scope = activeRouteCacheScope()!;

		writeRouteCache(queryKeys.adminBackups(), { items: ['b-1'] });
		writeRouteCache(queryKeys.adminBackupsS3(), { configured: true });
		writeRouteCache('stats:request-funnel:90d:all:all', { total: 10 });
		writeRouteCache('stats:request-funnel-requesters:90d:all:all:requests', { items: [] });
		writeRouteCache('stats:request-funnel-me:acc-admin:all', { hasAnyRequests: true });
		writeRouteCache('users:all', ['alice']);
		writeRouteCache('user:detail:u-1:all', { id: 'u-1' });

		const backupsInFlight = acquireInFlight(
			scope,
			queryKeys.adminBackups(),
			() => new Promise(() => {}),
			true,
			false
		);
		const backupsS3InFlight = acquireInFlight(
			scope,
			queryKeys.adminBackupsS3(),
			() => new Promise(() => {}),
			true,
			false
		);
		const backupsSub = registerSubscriber(queryKeys.adminBackups());
		const backupsS3Sub = registerSubscriber(queryKeys.adminBackupsS3());
		const funnelSub = registerSubscriber('stats:request-funnel:90d:all:all');
		const funnelRequestersSub = registerSubscriber(
			'stats:request-funnel-requesters:90d:all:all:requests'
		);
		const userDetailSub = registerSubscriber('user:detail:u-1:all');
		const usersSub = registerSubscriber('users:all');

		// Invalidating 'admin:backups' does NOT touch 'admin:backups-s3'
		await invalidateMiruQueries(queryKeys.adminBackups());
		expect(readRouteCache(queryKeys.adminBackups())).toBeNull();
		expect(readRouteCache(queryKeys.adminBackupsS3())).toEqual({ configured: true });
		expect(backupsInFlight.controller.signal.aborted).toBe(true);
		expect(backupsS3InFlight.controller.signal.aborted).toBe(false);
		expect(backupsSub.onInvalidate).toHaveBeenCalledTimes(1);
		expect(backupsS3Sub.onInvalidate).not.toHaveBeenCalled();

		// Invalidating 'stats:request-funnel' (with or without trailing ':') does NOT collide with '-requesters' or '-me'
		await invalidateMiruQueries('stats:request-funnel');
		expect(readRouteCache('stats:request-funnel:90d:all:all')).toBeNull();
		expect(readRouteCache('stats:request-funnel-requesters:90d:all:all:requests')).toEqual({
			items: []
		});
		expect(readRouteCache('stats:request-funnel-me:acc-admin:all')).toEqual({
			hasAnyRequests: true
		});
		expect(funnelSub.onInvalidate).toHaveBeenCalledTimes(1);
		expect(funnelRequestersSub.onInvalidate).not.toHaveBeenCalled();

		// Invalidating 'user:' matches 'user:detail:u-1:all' without touching 'users:all'
		await invalidateMiruQueries('user:');
		expect(readRouteCache('user:detail:u-1:all')).toBeNull();
		expect(readRouteCache('users:all')).toEqual(['alice']);
		expect(userDetailSub.onInvalidate).toHaveBeenCalledTimes(1);
		expect(usersSub.onInvalidate).not.toHaveBeenCalled();

		// Parent namespace prefixes still match nested child segments (e.g. 'admin:console' -> 'admin:console:servers')
		writeRouteCache(queryKeys.adminConsole(), { apiKeys: [] });
		writeRouteCache(queryKeys.adminServers(), { servers: [] });
		await invalidateMiruQueries(queryKeys.adminConsole());
		expect(readRouteCache(queryKeys.adminConsole())).toBeNull();
		expect(readRouteCache(queryKeys.adminServers())).toBeNull();

		// Trailing colon normalizes cleanly for exact + child segments
		writeRouteCache(queryKeys.adminLibraryBundles(), []);
		writeRouteCache(queryKeys.adminLibraryBundleSuggestions(), []);
		await invalidateMiruQueries('admin:bundles:');
		expect(readRouteCache(queryKeys.adminLibraryBundles())).toBeNull();
		expect(readRouteCache(queryKeys.adminLibraryBundleSuggestions())).toBeNull();
	});
});
