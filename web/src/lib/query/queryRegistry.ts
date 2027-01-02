import {
	activeRouteCacheScope,
	deleteRouteCacheKey,
	invalidateRouteCachePrefix,
	matchesRouteCachePrefix,
	onRouteCacheClear,
	readRouteCache,
	writeRouteCache,
	type RouteCacheScope
} from '$lib/routeCache';

export interface InFlightEntry<T = unknown> {
	scope: RouteCacheScope | null;
	key: string;
	controller: AbortController;
	promise: Promise<T>;
	refs: number;
	aborted: boolean;
	superseded: boolean;
	shouldCache: boolean;
}

export interface QuerySubscriber {
	scope: () => RouteCacheScope | null;
	key: () => string | null;
	enabled: () => boolean;
	onCacheUpdate: (value: unknown, key?: string) => void;
	onInvalidate: () => Promise<unknown>;
}

let inFlightByScope = new WeakMap<RouteCacheScope, Map<string, InFlightEntry>>();
const activeInFlight = new Set<InFlightEntry>();
export const querySubscribers = new Set<QuerySubscriber>();

onRouteCacheClear(() => {
	for (const entry of [...activeInFlight]) {
		entry.aborted = true;
		entry.controller.abort();
	}
	activeInFlight.clear();
	inFlightByScope = new WeakMap<RouteCacheScope, Map<string, InFlightEntry>>();
});

function getScopeInFlightMap(
	scope: RouteCacheScope,
	create: boolean
): Map<string, InFlightEntry> | undefined {
	let map = inFlightByScope.get(scope);
	if (!map && create) {
		map = new Map<string, InFlightEntry>();
		inFlightByScope.set(scope, map);
	}
	return map;
}

export function acquireInFlight<T>(
	scope: RouteCacheScope | null,
	key: string,
	fetcher: (signal: AbortSignal) => Promise<T>,
	shouldCache: boolean,
	force: boolean
): InFlightEntry<T> {
	if (scope !== null) {
		const map = getScopeInFlightMap(scope, true)!;
		const existing = map.get(key) as InFlightEntry<T> | undefined;
		if (!force && existing && !existing.aborted) {
			existing.refs += 1;
			if (shouldCache) existing.shouldCache = true;
			return existing;
		}
		if (force && existing) {
			existing.superseded = true;
			map.delete(key);
		}
	}

	const controller = new AbortController();
	const entry: InFlightEntry<T> = {
		scope,
		key,
		controller,
		promise: null as unknown as Promise<T>,
		refs: 1,
		aborted: false,
		superseded: false,
		shouldCache
	};

	let rawPromise: Promise<T>;
	try {
		rawPromise = fetcher(controller.signal);
	} catch (err) {
		rawPromise = Promise.reject(err);
	}

	const cleanup = () => {
		activeInFlight.delete(entry);
		if (scope !== null) {
			const map = inFlightByScope.get(scope);
			if (map?.get(key) === entry) map.delete(key);
		}
	};

	const promise = rawPromise.then(
		(value) => {
			cleanup();
			if (
				!entry.aborted &&
				!entry.superseded &&
				!controller.signal.aborted &&
				entry.shouldCache &&
				scope !== null &&
				activeRouteCacheScope() === scope
			) {
				writeRouteCache(key, value);
			}
			return value;
		},
		(err) => {
			cleanup();
			throw err;
		}
	);

	entry.promise = promise;
	activeInFlight.add(entry);
	if (scope !== null) {
		getScopeInFlightMap(scope, true)!.set(key, entry);
	}
	return entry;
}

export function releaseInFlight(entry: InFlightEntry): void {
	entry.refs -= 1;
	if (entry.refs <= 0 && !entry.aborted) {
		entry.aborted = true;
		activeInFlight.delete(entry);
		if (entry.scope !== null) {
			const map = inFlightByScope.get(entry.scope);
			if (map?.get(entry.key) === entry) map.delete(entry.key);
		}
		entry.controller.abort();
	}
}

/** Evicts cached entries matching any segment-boundary prefix, aborts matching in-flight fetches, and refetches mounted subscribers. */
export async function invalidateMiruQueries(...prefixes: string[]): Promise<void> {
	if (prefixes.length === 0) return;
	const matches = (key: string | null): key is string =>
		key !== null && prefixes.some((p) => matchesRouteCachePrefix(key, p));

	for (const prefix of prefixes) {
		invalidateRouteCachePrefix(prefix);
	}

	const scope = activeRouteCacheScope();
	if (scope !== null) {
		const map = inFlightByScope.get(scope);
		if (map) {
			for (const [key, entry] of [...map.entries()]) {
				if (matches(key)) {
					map.delete(key);
					activeInFlight.delete(entry);
					entry.aborted = true;
					entry.controller.abort();
				}
			}
		}
	} else {
		for (const entry of [...activeInFlight]) {
			if (entry.scope === null && matches(entry.key)) {
				activeInFlight.delete(entry);
				entry.aborted = true;
				entry.controller.abort();
			}
		}
	}

	const refetches: Promise<unknown>[] = [];
	for (const sub of [...querySubscribers]) {
		if (sub.scope() === scope && sub.enabled() && matches(sub.key())) {
			refetches.push(sub.onInvalidate());
		}
	}
	await Promise.allSettled(refetches);
}

/** Optimistically updates a cached query entry, aborts matching in-flight fetches, and notifies mounted subscribers in the active scope. */
export function setMiruQueryData<T>(
	key: string,
	updater: T | null | ((prev: T | null) => T | null)
): void {
	const scope = activeRouteCacheScope();
	if (scope !== null) {
		const map = inFlightByScope.get(scope);
		const existing = map?.get(key);
		if (existing) {
			map?.delete(key);
			activeInFlight.delete(existing);
			existing.aborted = true;
			existing.controller.abort();
		}
	}
	const prev = readRouteCache<T>(key);
	const next =
		typeof updater === 'function' ? (updater as (p: T | null) => T | null)(prev) : updater;
	if (next === null) {
		deleteRouteCacheKey(key);
	} else {
		writeRouteCache(key, next);
	}
	for (const sub of [...querySubscribers]) {
		if (sub.scope() === scope && sub.key() === key) {
			sub.onCacheUpdate(next, key);
		}
	}
}
