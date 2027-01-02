import { flushSync } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { createSparseNativePlayCountQuery } from './sparsePlayCountQuery.svelte';

function createReactiveRoot<T>(fn: () => T): { value: T; destroy: () => void } {
	let value!: T;
	const destroy = $effect.root(() => {
		value = fn();
	});
	return { value, destroy };
}

describe('createSparseNativePlayCountQuery', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		clearRouteCache();
		authStore.principal = null;
	});

	it('deduplicates concurrent in-flight fetches for the same server across callers and clears on switch/error', async () => {
		authStore.principal = {
			accountId: 'acc-admin-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};

		let resolveFirst!: (res: unknown) => void;
		const firstPromise = new Promise((resolve) => {
			resolveFirst = resolve;
		});

		let callCount = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			opts?: { params?: { path?: { serverRef?: string } } }
		) => {
			if (path !== '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				throw new Error(`Unexpected GET ${path}`);
			}
			callCount += 1;
			const serverRef = opts?.params?.path?.serverRef;
			if (serverRef === 'srv-1' && callCount === 1) {
				return firstPromise;
			}
			if (serverRef === 'srv-err') {
				return {
					error: { title: 'Internal Server Error', detail: 'boom' },
					response: new Response(null, { status: 500 })
				};
			}
			return {
				data: { serverId: serverRef, sparseNativePlayCount: 2 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		let selectedServer = $state<string>('srv-1');
		const rootA = createReactiveRoot(() => createSparseNativePlayCountQuery(() => selectedServer));
		const rootB = createReactiveRoot(() => createSparseNativePlayCountQuery(() => 'srv-1'));

		try {
			flushSync();
			// Shared canonical queryKey deduplicates both mounted callers to one in-flight GET.
			expect(getSpy).toHaveBeenCalledTimes(1);

			resolveFirst({
				data: { serverId: 'srv-1', sparseNativePlayCount: 9 },
				response: new Response(null, { status: 200 })
			});
			await vi.waitFor(() => {
				expect(rootA.value.count).toBe(9);
				expect(rootB.value.count).toBe(9);
			});

			// Switching to a failing server clears stale count immediately (clearOnError + keepPreviousData: false).
			selectedServer = 'srv-err';
			flushSync();
			expect(rootA.value.count).toBe(0);
			await vi.waitFor(() => {
				expect(getSpy).toHaveBeenCalledTimes(2);
				expect(rootA.value.loading).toBe(false);
				expect(rootA.value.count).toBe(0);
			});

			// Switching to blank disables query and stays 0.
			selectedServer = '';
			flushSync();
			expect(rootA.value.count).toBe(0);
			expect(getSpy).toHaveBeenCalledTimes(2);

			// Explicit refetch updates count for srv-1.
			await rootB.value.refetch();
			expect(getSpy).toHaveBeenCalledTimes(3);
			expect(rootB.value.count).toBe(2);
		} finally {
			rootA.destroy();
			rootB.destroy();
		}
	});
});
