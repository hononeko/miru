import { flushSync } from 'svelte';
import { describe, expect, it, vi } from 'vitest';
import { MiruApiError } from '$api/client';
import { authStore } from '$stores/auth.svelte';
import { createMiruPaginatedQuery } from './createMiruPaginatedQuery.svelte';

interface OffsetPage {
	items: Array<{ id: number; name: string }>;
	total: number;
}

interface CursorPage {
	runs: Array<{ id: string; label: string }>;
	hasMore: boolean;
	nextCursor: string | null;
}

function setAdminPrincipal() {
	authStore.principal = {
		accountId: 'acc-admin',
		username: 'admin',
		email: null,
		role: 'ADMIN',
		linkedMediaUserIds: ['u-1'],
		authSource: 'SESSION_COOKIE',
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

describe('createMiruPaginatedQuery', () => {
	it('loads offset-based pages, deduplicates overlapping items, and stops when total is reached', async () => {
		setAdminPrincipal();
		const fetchPage = vi.fn(async (offset: number | null) => {
			if (offset === null) {
				return {
					items: [
						{ id: 1, name: 'Alpha' },
						{ id: 2, name: 'Beta' }
					],
					total: 3
				};
			}
			return {
				items: [
					{ id: 2, name: 'Beta (dup)' },
					{ id: 3, name: 'Gamma' }
				],
				total: 3
			};
		});

		let query!: ReturnType<typeof createMiruPaginatedQuery<OffsetPage, OffsetPage['items'][number], number>>;
		const cleanup = $effect.root(() => {
			query = createMiruPaginatedQuery(() => ({
				key: 'test:offset:all',
				cache: false,
				fetchPage,
				getItems: (page) => page.items,
				getItemKey: (item) => item.id,
				getNextCursor: (page, count) => (count < page.total ? count : null)
			}));
		});

		try {
			flushSync();
			await vi.waitFor(() => expect(query.items).toHaveLength(2));
			expect(query.hasMore).toBe(true);
			expect(query.nextCursor).toBe(2);

			await query.loadMore();
			expect(fetchPage).toHaveBeenLastCalledWith(2, expect.any(AbortSignal));
			expect(query.items.map((i) => i.id)).toEqual([1, 2, 3]);
			expect(query.hasMore).toBe(false);
			expect(query.nextCursor).toBeNull();
		} finally {
			cleanup();
		}
	});

	it('loads cursor-based pages and resets cleanly on key change while aborting in-flight loadMore', async () => {
		setAdminPrincipal();
		const page2Deferred = deferred<CursorPage>();
		const abortedSignals: boolean[] = [];

		let filter = $state('job-1');
		const fetchPage = vi.fn((cursor: string | null, signal: AbortSignal) => {
			signal.addEventListener('abort', () => abortedSignals.push(true));
			if (filter === 'job-1' && cursor === null) {
				return Promise.resolve({
					runs: [{ id: 'r1', label: 'Run 1' }],
					hasMore: true,
					nextCursor: 'cur-2'
				});
			}
			if (filter === 'job-1' && cursor === 'cur-2') {
				return page2Deferred.promise;
			}
			return Promise.resolve({
				runs: [{ id: 'r9', label: 'Job 2 Run 1' }],
				hasMore: false,
				nextCursor: null
			});
		});

		let query!: ReturnType<typeof createMiruPaginatedQuery<CursorPage, CursorPage['runs'][number], string>>;
		const cleanup = $effect.root(() => {
			query = createMiruPaginatedQuery(() => ({
				key: `test:cursor:${filter}`,
				cache: false,
				keepPreviousData: true,
				fetchPage,
				getItems: (page) => page.runs,
				getItemKey: (run) => run.id,
				getNextCursor: (page) => (page.hasMore && page.nextCursor ? page.nextCursor : null)
			}));
		});

		try {
			flushSync();
			await vi.waitFor(() => expect(query.items.map((r) => r.id)).toEqual(['r1']));
			expect(query.nextCursor).toBe('cur-2');

			const pendingLoadMore = query.loadMore();
			expect(query.loadingMore).toBe(true);

			// Switching key aborts the in-flight loadMore and discards its late response
			filter = 'job-2';
			flushSync();
			expect(abortedSignals).toEqual([true]);
			expect(query.loadingMore).toBe(false);

			page2Deferred.resolve({
				runs: [{ id: 'r2-stale', label: 'Stale' }],
				hasMore: false,
				nextCursor: null
			});
			await pendingLoadMore;

			await vi.waitFor(() => expect(query.items.map((r) => r.id)).toEqual(['r9']));
			expect(query.hasMore).toBe(false);
		} finally {
			cleanup();
		}
	});

	it('captures loadMoreError on failure, recovers on retry, and guards against empty-page loops', async () => {
		setAdminPrincipal();
		let loadMoreCalls = 0;
		const fetchPage = vi.fn(async (offset: number | null) => {
			if (offset === null) {
				return { items: [{ id: 1, name: 'First' }], total: 5 };
			}
			loadMoreCalls += 1;
			if (loadMoreCalls === 1) {
				throw new MiruApiError(502, { detail: 'Upstream hiccup' });
			}
			// Simulate empty page even though total still claims 5
			return { items: [], total: 5 };
		});

		let query!: ReturnType<typeof createMiruPaginatedQuery<OffsetPage, OffsetPage['items'][number], number>>;
		const cleanup = $effect.root(() => {
			query = createMiruPaginatedQuery(() => ({
				key: 'test:error-recovery',
				cache: false,
				fetchPage,
				getItems: (page) => page.items,
				getItemKey: (item) => item.id,
				getNextCursor: (page, count) => (count < page.total ? count : null)
			}));
		});

		try {
			flushSync();
			await vi.waitFor(() => expect(query.items).toHaveLength(1));

			await query.loadMore();
			expect(query.loadMoreError).toBe('Upstream hiccup');
			expect(query.loadingMore).toBe(false);
			expect(query.hasMore).toBe(true);

			await query.loadMore();
			expect(query.loadMoreError).toBeNull();
			// Empty subsequent page stops pagination so infinite observers don't spin
			expect(query.hasMore).toBe(false);

			query.resetPagination();
			expect(query.hasMore).toBe(true);
		} finally {
			cleanup();
		}
	});
});
