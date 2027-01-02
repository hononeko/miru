import { untrack } from 'svelte';
import { MiruApiError } from '$api/client';
import {
	activeRouteCacheScope,
	deleteRouteCacheKey,
	readRouteCacheEntry,
	writeRouteCache,
	type RouteCacheScope
} from '$lib/routeCache';
import { authStore, computePrincipalScopeKey } from '$stores/auth.svelte';
import {
	acquireInFlight,
	querySubscribers,
	releaseInFlight,
	type InFlightEntry,
	type QuerySubscriber
} from './queryRegistry';

export { queryKeys } from './queryKeys';
export { invalidateMiruQueries, setMiruQueryData } from './queryRegistry';

export interface MiruQueryOptions<T> {
	key: string | null;
	fetcher: (signal: AbortSignal) => Promise<T>;
	enabled?: boolean;
	staleTimeMs?: number;
	keepPreviousData?: boolean | ((prevKey: string, nextKey: string) => boolean);
	refreshDelayMs?: number;
	fallbackError?: string;
	cache?: boolean;
	clearOnError?: boolean;
	/** Opt-in override allowing this query to run while `authStore.isUnlinkedUser` is true (bypasses `routeCache` while unlinked). */
	allowUnlinked?: boolean;
	onSuccess?: (data: T) => void;
}

export interface MiruQueryResult<T> {
	readonly data: T | null;
	readonly loading: boolean;
	readonly refreshing: boolean;
	readonly fetching: boolean;
	readonly hasLoaded: boolean;
	readonly isPlaceholderData: boolean;
	readonly error: string | null;
	readonly errorObject: unknown;
	readonly dataKey: string | null;
	readonly dataUpdatedAtMs: number | null;
	refetch: () => Promise<T | null>;
	setData: (updater: T | null | ((prev: T | null) => T | null)) => void;
}

function isAbortError(err: unknown): boolean {
	return err instanceof Error && err.name === 'AbortError';
}

function currentPrincipalKey(): string | null {
	return authStore.principal ? computePrincipalScopeKey(authStore.principal) : null;
}

export function createMiruQuery<T>(getOptions: () => MiruQueryOptions<T>): MiruQueryResult<T> {
	const initOpts = untrack(() => getOptions());
	const initScope = untrack(() => activeRouteCacheScope());
	const initUnlinked = untrack(() => authStore.isUnlinkedUser);
	const initBlocked = initUnlinked && initOpts.allowUnlinked !== true;
	const initEnabled = !initBlocked && initOpts.enabled !== false && initOpts.key !== null;
	const initCached =
		initEnabled && initOpts.cache !== false && initScope !== null
			? readRouteCacheEntry<T>(initOpts.key!)
			: null;

	let data = $state.raw<T | null>(initCached ? initCached.value : null);
	let dataKey = $state<string | null>(initCached ? initOpts.key : null);
	let dataUpdatedAtMs = $state<number | null>(initCached ? initCached.writtenAtMs : null);
	let loading = $state(initEnabled && initCached === null);
	let refreshing = $state(false);
	let fetching = $state(false);
	let hasLoaded = $state(initCached !== null);
	let isPlaceholderData = $state(false);
	let error = $state<string | null>(null);
	let errorObject = $state.raw<unknown>(null);

	let activeScope: RouteCacheScope | null | undefined = undefined;
	let activePrincipalKey: string | null | undefined = undefined;
	let activeKey: string | null = null;
	let activeEnabled = false;
	let activeEntry: InFlightEntry<T> | null = null;
	let entryReleased = true;
	let runSeq = 0;
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	function releaseActiveRun() {
		clearRefreshTimer();
		runSeq += 1;
		if (activeEntry && !entryReleased) {
			entryReleased = true;
			const toRelease = activeEntry;
			activeEntry = null;
			releaseInFlight(toRelease);
		}
	}

	function resetAllState() {
		data = null;
		dataKey = null;
		dataUpdatedAtMs = null;
		loading = false;
		refreshing = false;
		fetching = false;
		hasLoaded = false;
		isPlaceholderData = false;
		error = null;
		errorObject = null;
	}

	function execute(
		opts: MiruQueryOptions<T>,
		scope: RouteCacheScope | null,
		principalKey: string | null,
		key: string,
		force: boolean
	): Promise<T | null> {
		const useCache = opts.cache !== false && scope !== null;
		if (!force && useCache) {
			const cached = readRouteCacheEntry<T>(key);
			if (cached !== null) {
				data = cached.value;
				dataKey = key;
				dataUpdatedAtMs = cached.writtenAtMs;
				hasLoaded = true;
				loading = false;
				isPlaceholderData = false;
				error = null;
				errorObject = null;
				const staleTimeMs = opts.staleTimeMs ?? 0;
				if (staleTimeMs > 0 && Date.now() - cached.writtenAtMs < staleTimeMs) {
					fetching = false;
					refreshing = false;
					clearRefreshTimer();
					return Promise.resolve(cached.value);
				}
			}
		}

		if (data !== null && dataKey === key) {
			loading = false;
			isPlaceholderData = false;
		} else if (data !== null && dataKey !== null) {
			const keep =
				typeof opts.keepPreviousData === 'function'
					? opts.keepPreviousData(dataKey, key)
					: opts.keepPreviousData !== false;
			if (keep) {
				loading = false;
				isPlaceholderData = true;
			} else {
				data = null;
				dataKey = null;
				dataUpdatedAtMs = null;
				hasLoaded = false;
				isPlaceholderData = false;
				loading = true;
			}
		} else {
			loading = true;
			isPlaceholderData = false;
		}

		error = null;
		errorObject = null;
		fetching = true;
		refreshing = false;
		clearRefreshTimer();

		const runId = ++runSeq;
		const entry = acquireInFlight(scope, key, opts.fetcher, useCache, force);
		activeEntry = entry;
		entryReleased = false;

		if (data !== null) {
			const delay = opts.refreshDelayMs ?? 150;
			refreshTimer = setTimeout(() => {
				refreshTimer = null;
				if (runId === runSeq && fetching) refreshing = true;
			}, delay);
		}

		return entry.promise
			.then(
				(value) => {
					if (
						runId !== runSeq ||
						entry.aborted ||
						entry.controller.signal.aborted ||
						activeRouteCacheScope() !== scope ||
						currentPrincipalKey() !== principalKey
					) {
						return null;
					}
					const latestOpts = untrack(() => getOptions());
					data = value;
					dataKey = key;
					dataUpdatedAtMs = Date.now();
					hasLoaded = true;
					isPlaceholderData = false;
					error = null;
					errorObject = null;
					latestOpts.onSuccess?.(value);
					return value;
				},
				(err) => {
					if (
						runId !== runSeq ||
						entry.aborted ||
						entry.controller.signal.aborted ||
						activeRouteCacheScope() !== scope ||
						currentPrincipalKey() !== principalKey ||
						isAbortError(err)
					) {
						return null;
					}
					const latestOpts = untrack(() => getOptions());
					if (latestOpts.clearOnError) {
						data = null;
						dataKey = null;
						dataUpdatedAtMs = null;
						isPlaceholderData = false;
					}
					errorObject = err;
					error =
						err instanceof MiruApiError
							? err.detail
							: (latestOpts.fallbackError ?? 'Request failed');
					return null;
				}
			)
			.finally(() => {
				if (runId === runSeq) {
					clearRefreshTimer();
					loading = false;
					refreshing = false;
					fetching = false;
					entryReleased = true;
					activeEntry = null;
				}
			});
	}

	const subscriber: QuerySubscriber = {
		scope: () => untrack(() => activeRouteCacheScope()),
		key: () => untrack(() => getOptions().key),
		enabled: () =>
			untrack(() => {
				const o = getOptions();
				const blocked = authStore.isUnlinkedUser && o.allowUnlinked !== true;
				return !blocked && o.enabled !== false && o.key !== null;
			}),
		onCacheUpdate: (value, updatedKey) => {
			releaseActiveRun();
			fetching = false;
			refreshing = false;
			loading = false;
			const next = value as T | null;
			data = next;
			if (next !== null) {
				dataKey = updatedKey ?? activeKey ?? untrack(() => getOptions().key);
				dataUpdatedAtMs = Date.now();
				hasLoaded = true;
				isPlaceholderData = false;
				error = null;
				errorObject = null;
			} else {
				dataKey = null;
				dataUpdatedAtMs = null;
			}
		},
		onInvalidate: () => {
			const opts = untrack(() => getOptions());
			const scope = untrack(() => activeRouteCacheScope());
			const principalKey = untrack(() => currentPrincipalKey());
			const blocked = authStore.isUnlinkedUser && opts.allowUnlinked !== true;
			if (blocked || opts.enabled === false || opts.key === null) {
				return Promise.resolve(null);
			}
			releaseActiveRun();
			activeScope = scope;
			activePrincipalKey = principalKey;
			activeKey = opts.key;
			activeEnabled = true;
			return execute(opts, scope, principalKey, opts.key, false);
		}
	};

	$effect(() => {
		untrack(() => {
			querySubscribers.add(subscriber);
		});
		return () => {
			querySubscribers.delete(subscriber);
			releaseActiveRun();
		};
	});

	$effect(() => {
		const opts = getOptions();
		const isUnlinked = authStore.isUnlinkedUser;
		const blocked = isUnlinked && opts.allowUnlinked !== true;
		const scope = activeRouteCacheScope();
		const principalKey = currentPrincipalKey();
		const enabled = !blocked && opts.enabled !== false && opts.key !== null;
		const key = opts.key;

		untrack(() => {
			if (blocked) {
				releaseActiveRun();
				resetAllState();
				activeScope = scope;
				activePrincipalKey = principalKey;
				activeKey = key;
				activeEnabled = false;
				return;
			}

			if (
				(activeScope !== undefined && scope !== activeScope) ||
				(activePrincipalKey !== undefined && principalKey !== activePrincipalKey)
			) {
				releaseActiveRun();
				resetAllState();
			}

			if (!enabled || key === null) {
				releaseActiveRun();
				fetching = false;
				loading = false;
				refreshing = false;
				if (opts.keepPreviousData === false) {
					resetAllState();
				}
				activeScope = scope;
				activePrincipalKey = principalKey;
				activeKey = key;
				activeEnabled = false;
				return;
			}

			if (
				scope === activeScope &&
				principalKey === activePrincipalKey &&
				key === activeKey &&
				activeEnabled
			) {
				return;
			}

			releaseActiveRun();
			activeScope = scope;
			activePrincipalKey = principalKey;
			activeKey = key;
			activeEnabled = true;
			void execute(opts, scope, principalKey, key, false);
		});
	});

	return {
		get data() {
			return data;
		},
		get loading() {
			return loading;
		},
		get refreshing() {
			return refreshing;
		},
		get fetching() {
			return fetching;
		},
		get hasLoaded() {
			return hasLoaded;
		},
		get isPlaceholderData() {
			return isPlaceholderData;
		},
		get error() {
			return error;
		},
		get errorObject() {
			return errorObject;
		},
		get dataKey() {
			return dataKey;
		},
		get dataUpdatedAtMs() {
			return dataUpdatedAtMs;
		},
		refetch() {
			const opts = untrack(() => getOptions());
			const scope = untrack(() => activeRouteCacheScope());
			const principalKey = untrack(() => currentPrincipalKey());
			const blocked = authStore.isUnlinkedUser && opts.allowUnlinked !== true;
			if (blocked || opts.enabled === false || opts.key === null) {
				return Promise.resolve(null);
			}
			releaseActiveRun();
			activeScope = scope;
			activePrincipalKey = principalKey;
			activeKey = opts.key;
			activeEnabled = true;
			return execute(opts, scope, principalKey, opts.key, true);
		},
		setData(updater) {
			const opts = untrack(() => getOptions());
			const next =
				typeof updater === 'function'
					? (updater as (prev: T | null) => T | null)(data)
					: updater;
			releaseActiveRun();
			fetching = false;
			refreshing = false;
			loading = false;
			data = next;
			if (next !== null) {
				dataKey = opts.key;
				dataUpdatedAtMs = Date.now();
				hasLoaded = true;
				isPlaceholderData = false;
				error = null;
				errorObject = null;
				if (opts.cache !== false && opts.key !== null) {
					writeRouteCache(opts.key, next);
				}
			} else {
				dataKey = null;
				dataUpdatedAtMs = null;
				if (opts.cache !== false && opts.key !== null) {
					deleteRouteCacheKey(opts.key);
				}
			}
		}
	};
}
