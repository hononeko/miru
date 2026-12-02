import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';

export const ROUTE_CACHE_TTL_MS = 5 * 60 * 1000;
export const ROUTE_CACHE_MAX_ENTRIES = 64;
const IMAGE_CACHE_MAX_ENTRIES = 256;

const NONE_MODE_SCOPE = Object.freeze({ __miruNoneScope: true });

export type RouteCacheScope = PrincipalResponse | typeof NONE_MODE_SCOPE;

export interface RouteCacheEntry<T = unknown> {
	value: T;
	writtenAtMs: number;
}

let principalEntries = new WeakMap<PrincipalResponse, Map<string, RouteCacheEntry>>();
const noneModeEntries = new Map<string, RouteCacheEntry>();
const loadedImageUrls = new Set<string>();
const clearListeners = new Set<() => void>();

/** Returns the active cache isolation scope token, or `null` when caching is disabled for this session state. */
export function activeRouteCacheScope(): RouteCacheScope | null {
	if (authStore.isUnlinkedUser) return null;
	if (authStore.principal !== null) return authStore.principal;
	if (authStore.authMode === 'none') return NONE_MODE_SCOPE;
	return null;
}

function activeStore(create: boolean): Map<string, RouteCacheEntry> | null {
	const scope = activeRouteCacheScope();
	if (scope === null) return null;
	if ('__miruNoneScope' in scope) {
		return noneModeEntries;
	}
	let map = principalEntries.get(scope);
	if (!map && create) {
		map = new Map<string, RouteCacheEntry>();
		principalEntries.set(scope, map);
	}
	return map ?? null;
}

/** Reads a cached route entry (`value` + `writtenAtMs`) scoped to the current principal, returning `null` if absent or expired. */
export function readRouteCacheEntry<T>(key: string, nowMs: number = Date.now()): RouteCacheEntry<T> | null {
	const map = activeStore(false);
	if (!map) return null;
	const entry = map.get(key);
	if (!entry) return null;
	if (nowMs - entry.writtenAtMs > ROUTE_CACHE_TTL_MS) {
		map.delete(key);
		return null;
	}
	return { value: entry.value as T, writtenAtMs: entry.writtenAtMs };
}

/** Reads a cached route payload scoped to the current principal, returning `null` if absent or expired. */
export function readRouteCache<T>(key: string, nowMs: number = Date.now()): T | null {
	return readRouteCacheEntry<T>(key, nowMs)?.value ?? null;
}

/** Stores a route payload in the current principal's cache with bounded oldest-entry eviction. */
export function writeRouteCache<T>(key: string, value: T, nowMs: number = Date.now()): void {
	const map = activeStore(true);
	if (!map) return;
	if (map.has(key)) {
		map.delete(key);
	} else if (map.size >= ROUTE_CACHE_MAX_ENTRIES) {
		const oldestKey = map.keys().next().value;
		if (oldestKey !== undefined) {
			map.delete(oldestKey);
		}
	}
	map.set(key, { value, writtenAtMs: nowMs });
}

/** Deletes a single cached key in the current principal's cache. */
export function deleteRouteCacheKey(key: string): boolean {
	const map = activeStore(false);
	if (!map) return false;
	return map.delete(key);
}

/** Evicts every cached entry in the current principal's cache whose key starts with `prefix`. */
export function invalidateRouteCachePrefix(prefix: string): number {
	const map = activeStore(false);
	if (!map) return 0;
	let removed = 0;
	for (const key of [...map.keys()]) {
		if (key.startsWith(prefix)) {
			map.delete(key);
			removed++;
		}
	}
	return removed;
}

/** Subscribes to `clearRouteCache()` notifications (e.g. sign-out or session reset). Returns an unsubscribe callback. */
export function onRouteCacheClear(listener: () => void): () => void {
	clearListeners.add(listener);
	return () => {
		clearListeners.delete(listener);
	};
}

/** Returns true if a same-origin media/avatar image URL already loaded cleanly in this session. */
export function isCachedImageUrl(url: string): boolean {
	return loadedImageUrls.has(url);
}

/** Records a loaded image URL so remounts skip the initial fade-in flash. */
export function markCachedImageUrl(url: string): void {
	if (loadedImageUrls.has(url)) return;
	if (loadedImageUrls.size >= IMAGE_CACHE_MAX_ENTRIES) {
		const oldest = loadedImageUrls.values().next().value;
		if (oldest !== undefined) {
			loadedImageUrls.delete(oldest);
		}
	}
	loadedImageUrls.add(url);
}

/** Evicts an image URL after an error or placeholder response. */
export function evictCachedImageUrl(url: string): void {
	loadedImageUrls.delete(url);
}

/** Clears all cached route snapshots and loaded image URLs (called on sign-out or session reset). */
export function clearRouteCache(): void {
	principalEntries = new WeakMap<PrincipalResponse, Map<string, RouteCacheEntry>>();
	noneModeEntries.clear();
	loadedImageUrls.clear();
	for (const listener of [...clearListeners]) {
		listener();
	}
}
