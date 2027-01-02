import { untrack } from 'svelte';
import { MiruApiError } from '$api/client';
import { createMiruQuery, type MiruQueryResult } from './createMiruQuery.svelte';

export interface MiruPaginatedQueryOptions<TPage, TItem, TCursor = number> {
	key: string | null;
	enabled?: boolean;
	cache?: boolean;
	staleTimeMs?: number;
	keepPreviousData?: boolean | ((prevKey: string, nextKey: string) => boolean);
	refreshDelayMs?: number;
	fallbackError?: string;
	loadMoreFallbackError?: string;
	clearOnError?: boolean;
	onSuccess?: (data: TPage) => void;
	/** Fetches the first page (`cursor === null`) or a subsequent page (`cursor !== null`). */
	fetchPage: (cursor: TCursor | null, signal: AbortSignal) => Promise<TPage>;
	/** Extracts the item array from a page response. */
	getItems: (page: TPage) => ReadonlyArray<TItem>;
	/** Stable deduplication key for each item across pages. */
	getItemKey: (item: TItem) => string | number;
	/**
	 * Computes the cursor for the next page, or `null` when all items have been loaded.
	 * Receives the latest fetched page and the total accumulated item count so far.
	 */
	getNextCursor: (lastPage: TPage, accumulatedCount: number) => TCursor | null;
}

export interface MiruPaginatedQueryResult<TPage, TItem, TCursor = number>
	extends MiruQueryResult<TPage> {
	/** Most recently fetched page (the first page until `loadMore()` appends subsequent pages). */
	readonly latestPage: TPage | null;
	/** Deduplicated items across page 1 and all loaded subsequent pages for the active key. */
	readonly items: ReadonlyArray<TItem>;
	/** True while a subsequent page is currently being fetched. */
	readonly loadingMore: boolean;
	/** Error message from the most recent failed `loadMore()` attempt, cleared on key change or retry. */
	readonly loadMoreError: string | null;
	/** Cursor to request on the next `loadMore()` call, or `null` when exhausted. */
	readonly nextCursor: TCursor | null;
	/** True when another page is available to fetch. */
	readonly hasMore: boolean;
	/** Fetches and appends the next page using an abortable request guarded against stale keys. */
	loadMore: () => Promise<TPage | null>;
	/** Aborts any in-flight `loadMore()` request and clears appended pages and load-more errors. */
	resetPagination: () => void;
}

function isAbortError(err: unknown): boolean {
	return err instanceof Error && err.name === 'AbortError';
}

/**
 * Svelte 5 Rune paginated query primitive built on `createMiruQuery`.
 * Handles both offset-based and cursor-based pagination, deduplicates appended items across pages,
 * binds extra pages to the active `(dataKey, basePage)` identity so filter/refetch changes never
 * leak stale rows, and aborts in-flight `loadMore()` requests on key change or unmount.
 */
export function createMiruPaginatedQuery<TPage, TItem, TCursor = number>(
	getOptions: () => MiruPaginatedQueryOptions<TPage, TItem, TCursor>
): MiruPaginatedQueryResult<TPage, TItem, TCursor> {
	let extraItems = $state.raw<TItem[]>([]);
	let extraKey = $state<string | null>(null);
	let extraBasePage = $state.raw<TPage | null>(null);
	let extraLatestPage = $state.raw<TPage | null>(null);
	let extraExhausted = $state(false);
	let loadingMore = $state(false);
	let loadMoreError = $state<string | null>(null);

	let loadMoreController: AbortController | null = null;
	let loadMoreSeq = 0;
	let loadMoreExpectedKey: string | null = null;
	let loadMoreExpectedBasePage: TPage | null = null;

	function abortLoadMore() {
		loadMoreSeq += 1;
		if (loadMoreController) {
			loadMoreController.abort();
			loadMoreController = null;
		}
		loadMoreExpectedKey = null;
		loadMoreExpectedBasePage = null;
		loadingMore = false;
	}

	function clearExtraPages() {
		extraItems = [];
		extraKey = null;
		extraBasePage = null;
		extraLatestPage = null;
		extraExhausted = false;
	}

	function resetPagination() {
		abortLoadMore();
		loadingMore = false;
		loadMoreError = null;
		clearExtraPages();
	}

	const baseQuery = createMiruQuery<TPage>(() => {
		const opts = getOptions();
		return {
			key: opts.key,
			enabled: opts.enabled,
			cache: opts.cache,
			staleTimeMs: opts.staleTimeMs,
			keepPreviousData: opts.keepPreviousData,
			refreshDelayMs: opts.refreshDelayMs,
			fallbackError: opts.fallbackError,
			clearOnError: opts.clearOnError,
			onSuccess: opts.onSuccess,
			fetcher: (signal) => {
				abortLoadMore();
				loadMoreError = null;
				return opts.fetchPage(null, signal);
			}
		};
	});

	$effect(() => {
		return () => {
			abortLoadMore();
		};
	});

	let lastKey: string | null | undefined = undefined;
	let lastEnabled: boolean | undefined = undefined;
	$effect(() => {
		const opts = getOptions();
		const key = opts.key;
		const enabled = opts.enabled !== false;
		untrack(() => {
			if (lastKey !== undefined && key === lastKey && enabled === lastEnabled) {
				return;
			}
			lastKey = key;
			lastEnabled = enabled;
			abortLoadMore();
			loadMoreError = null;
		});
	});

	$effect(() => {
		const isFetching = baseQuery.fetching;
		const currentKey = baseQuery.dataKey;
		const currentPage = baseQuery.data;
		untrack(() => {
			if (isFetching) {
				abortLoadMore();
				loadMoreError = null;
			}
			if (extraKey !== null && (currentKey !== extraKey || currentPage !== extraBasePage)) {
				clearExtraPages();
			}
			if (
				loadMoreController !== null &&
				(currentKey !== loadMoreExpectedKey || currentPage !== loadMoreExpectedBasePage)
			) {
				abortLoadMore();
				loadMoreError = null;
			}
		});
	});

	const hasActiveExtras = $derived(
		extraKey !== null &&
			extraKey === baseQuery.dataKey &&
			extraBasePage !== null &&
			extraBasePage === baseQuery.data
	);

	const activeExtraItems = $derived<ReadonlyArray<TItem>>(hasActiveExtras ? extraItems : []);

	const latestPage = $derived<TPage | null>(
		hasActiveExtras && extraLatestPage !== null ? extraLatestPage : baseQuery.data
	);

	const items = $derived.by<ReadonlyArray<TItem>>(() => {
		const basePage = baseQuery.data;
		if (!basePage) return [];
		const opts = untrack(() => getOptions());
		const firstPageItems = opts.getItems(basePage);
		if (activeExtraItems.length === 0) return firstPageItems;
		const seen = new Set<string | number>(firstPageItems.map((item) => opts.getItemKey(item)));
		const merged = [...firstPageItems];
		for (const item of activeExtraItems) {
			const itemKey = opts.getItemKey(item);
			if (!seen.has(itemKey)) {
				seen.add(itemKey);
				merged.push(item);
			}
		}
		return merged;
	});

	const nextCursor = $derived.by<TCursor | null>(() => {
		if (hasActiveExtras && extraExhausted) return null;
		if (!latestPage) return null;
		const opts = untrack(() => getOptions());
		return opts.getNextCursor(latestPage, items.length);
	});

	const hasMore = $derived(nextCursor !== null);

	async function loadMore(): Promise<TPage | null> {
		const opts = untrack(() => getOptions());
		const basePage = untrack(() => baseQuery.data);
		const expectedKey = untrack(() => baseQuery.dataKey);
		const cursor = untrack(() => nextCursor);

		if (
			opts.enabled === false ||
			opts.key === null ||
			baseQuery.fetching ||
			loadingMore ||
			!basePage ||
			expectedKey === null ||
			expectedKey !== opts.key ||
			cursor === null
		) {
			return null;
		}

		abortLoadMore();
		const seq = ++loadMoreSeq;
		const controller = new AbortController();
		loadMoreController = controller;
		loadMoreExpectedKey = expectedKey;
		loadMoreExpectedBasePage = basePage;
		loadingMore = true;
		loadMoreError = null;

		try {
			const page = await opts.fetchPage(cursor, controller.signal);
			if (
				seq !== loadMoreSeq ||
				loadMoreController !== controller ||
				controller.signal.aborted ||
				baseQuery.fetching ||
				baseQuery.dataKey !== expectedKey ||
				baseQuery.data !== basePage
			) {
				return null;
			}
			const currentItems = untrack(() => items);
			const existingKeys = new Set<string | number>(currentItems.map((item) => opts.getItemKey(item)));
			const pageItems = opts.getItems(page);
			const appended = pageItems.filter((item) => !existingKeys.has(opts.getItemKey(item)));
			const prevExtras = untrack(() => activeExtraItems);

			extraKey = expectedKey;
			extraBasePage = basePage;
			extraLatestPage = page;
			extraItems = appended.length > 0 ? [...prevExtras, ...appended] : [...prevExtras];
			extraExhausted = pageItems.length === 0;
			return page;
		} catch (err) {
			if (
				seq !== loadMoreSeq ||
				loadMoreController !== controller ||
				controller.signal.aborted ||
				isAbortError(err)
			) {
				return null;
			}
			loadMoreError =
				err instanceof MiruApiError
					? err.detail
					: (opts.loadMoreFallbackError ?? 'Failed to load more items.');
			return null;
		} finally {
			if (seq === loadMoreSeq && loadMoreController === controller) {
				loadMoreController = null;
				loadMoreExpectedKey = null;
				loadMoreExpectedBasePage = null;
				loadingMore = false;
			}
		}
	}

	return {
		get data() {
			return baseQuery.data;
		},
		get latestPage() {
			return latestPage;
		},
		get items() {
			return items;
		},
		get loading() {
			return baseQuery.loading;
		},
		get refreshing() {
			return baseQuery.refreshing;
		},
		get fetching() {
			return baseQuery.fetching;
		},
		get hasLoaded() {
			return baseQuery.hasLoaded;
		},
		get isPlaceholderData() {
			return baseQuery.isPlaceholderData;
		},
		get error() {
			return baseQuery.error;
		},
		get errorObject() {
			return baseQuery.errorObject;
		},
		get dataKey() {
			return baseQuery.dataKey;
		},
		get dataUpdatedAtMs() {
			return baseQuery.dataUpdatedAtMs;
		},
		get loadingMore() {
			return loadingMore;
		},
		get loadMoreError() {
			return loadMoreError;
		},
		get nextCursor() {
			return nextCursor;
		},
		get hasMore() {
			return hasMore;
		},
		loadMore,
		resetPagination,
		refetch() {
			resetPagination();
			return baseQuery.refetch();
		},
		setData(updater) {
			resetPagination();
			baseQuery.setData(updater);
		}
	};
}
