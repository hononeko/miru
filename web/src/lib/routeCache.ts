export const ROUTE_CACHE_TTL_MS = 5 * 60 * 1000;
export const ROUTE_CACHE_MAX_ENTRIES = 64;
export const IMAGE_CACHE_MAX_ENTRIES = 256;

export interface RouteCacheScope {
	readonly id: symbol;
}

export interface RouteCacheEntry<T = unknown> {
	value: T;
	writtenAtMs: number;
}

let principalEntries = new WeakMap<RouteCacheScope, Map<string, RouteCacheEntry>>();
let loadedImageUrls = new WeakMap<RouteCacheScope, Set<string>>();
let lastAuthScope: RouteCacheScope | null = null;
let effectiveScope: RouteCacheScope | null = null;
const clearListeners = new Set<() => void>();
let authScopeReader: () => RouteCacheScope | null = () => null;

/**
 * Registers the reactive auth-scope reader (called once by `auth.svelte.ts` at module init).
 * Keeps `routeCache.ts` a dependency-free leaf so bundler chunk ordering can never hit a
 * circular initialization TDZ with stores that call `onRouteCacheClear()` at module load.
 */
export function registerRouteCacheAuthScopeReader(reader: () => RouteCacheScope | null): void {
	authScopeReader = reader;
}

/**
 * Matches a route/query cache key against a prefix on `:` segment boundaries.
 * Trailing colons are normalized so `'users'` and `'users:'` both match `'users'` and `'users:all'`
 * without colliding with partial-segment prefixes like `'users-extra'` or `'user:...'`.
 */
export function matchesRouteCachePrefix(key: string, prefix: string): boolean {
	const normalized = prefix.endsWith(':') ? prefix.slice(0, -1) : prefix;
	if (normalized.length === 0) return false;
	return key === normalized || key.startsWith(`${normalized}:`);
}

/**
 * Returns a stable opaque cache isolation scope token for the current principal's security/visibility
 * scope (`accountId`, `role`, `isUnlinkedUser`, sorted `linkedMediaUserIds`), or `null` when caching
 * is disabled for this session state.
 *
 * Rotates only when the security/visibility scope changes or `clearRouteCache()` is called; profile
 * metadata edits (`displayName`, `avatarUrl`, `username`) preserve the active scope token.
 */
export function activeRouteCacheScope(): RouteCacheScope | null {
	const authScope = authScopeReader();
	if (authScope === null) {
		lastAuthScope = null;
		effectiveScope = null;
		return null;
	}
	if (authScope !== lastAuthScope || effectiveScope === null) {
		lastAuthScope = authScope;
		effectiveScope = Object.freeze({ id: Symbol('RouteCacheScope') });
	}
	return effectiveScope;
}

function activeStore(create: boolean): Map<string, RouteCacheEntry> | null {
	const scope = activeRouteCacheScope();
	if (scope === null) return null;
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

/** Evicts every cached entry in the current principal's cache matching `prefix` on `:` segment boundaries. */
export function invalidateRouteCachePrefix(prefix: string): number {
	const map = activeStore(false);
	if (!map) return 0;
	let removed = 0;
	for (const key of [...map.keys()]) {
		if (matchesRouteCachePrefix(key, prefix)) {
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

function activeImageStore(create: boolean): Set<string> | null {
	const scope = activeRouteCacheScope();
	if (scope === null) return null;
	let urls = loadedImageUrls.get(scope);
	if (!urls && create) {
		urls = new Set<string>();
		loadedImageUrls.set(scope, urls);
	}
	return urls ?? null;
}

/** Returns true if a same-origin media/avatar image URL already loaded cleanly in the current scope. */
export function isCachedImageUrl(url: string): boolean {
	return activeImageStore(false)?.has(url) ?? false;
}

/** Records a loaded image URL in the current scope so remounts skip the initial fade-in flash. */
export function markCachedImageUrl(url: string): void {
	const urls = activeImageStore(true);
	if (!urls || urls.has(url)) return;
	if (urls.size >= IMAGE_CACHE_MAX_ENTRIES) {
		const oldest = urls.values().next().value;
		if (oldest !== undefined) {
			urls.delete(oldest);
		}
	}
	urls.add(url);
}

/** Evicts an image URL from the current scope after an error or placeholder response. */
export function evictCachedImageUrl(url: string): void {
	activeImageStore(false)?.delete(url);
}

/** Clears all cached route snapshots, rotates the active scope token, and clears loaded image URLs. */
export function clearRouteCache(): void {
	principalEntries = new WeakMap<RouteCacheScope, Map<string, RouteCacheEntry>>();
	loadedImageUrls = new WeakMap<RouteCacheScope, Set<string>>();
	effectiveScope = null;
	for (const listener of [...clearListeners]) {
		listener();
	}
}
