import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';

export const ROUTE_CACHE_TTL_MS = 5 * 60 * 1000;
export const ROUTE_CACHE_MAX_ENTRIES = 64;
const IMAGE_CACHE_MAX_ENTRIES = 256;

interface CacheEntry<T = unknown> {
	value: T;
	writtenAtMs: number;
}

let principalEntries = new WeakMap<PrincipalResponse, Map<string, CacheEntry>>();
const noneModeEntries = new Map<string, CacheEntry>();
const loadedImageUrls = new Set<string>();

function activeStore(create: boolean): Map<string, CacheEntry> | null {
	if (authStore.isUnlinkedUser) return null;
	const principal = authStore.principal;
	if (principal !== null) {
		let map = principalEntries.get(principal);
		if (!map && create) {
			map = new Map<string, CacheEntry>();
			principalEntries.set(principal, map);
		}
		return map ?? null;
	}
	if (authStore.authMode === 'none') {
		return noneModeEntries;
	}
	return null;
}

/** Reads a cached route payload scoped to the current principal, returning `null` if absent or expired. */
export function readRouteCache<T>(key: string, nowMs: number = Date.now()): T | null {
	const map = activeStore(false);
	if (!map) return null;
	const entry = map.get(key);
	if (!entry) return null;
	if (nowMs - entry.writtenAtMs > ROUTE_CACHE_TTL_MS) {
		map.delete(key);
		return null;
	}
	return entry.value as T;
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
	principalEntries = new WeakMap<PrincipalResponse, Map<string, CacheEntry>>();
	noneModeEntries.clear();
	loadedImageUrls.clear();
}
