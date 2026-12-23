import { api, MiruApiError, unwrap } from '$api/client';
import type { MediaDetailsResponse } from '$api/types';
import { serversStore } from '$stores/servers.svelte';
import {
	activeRouteCacheScope,
	onRouteCacheClear,
	readRouteCache,
	writeRouteCache,
	type RouteCacheScope
} from '$lib/routeCache';

export type MediaDetailsFetcher = (
	ratingKey: string,
	serverId?: string | null,
	options?: { archived?: boolean; signal?: AbortSignal }
) => Promise<MediaDetailsResponse>;

export interface MediaDetailsHistoryEntry {
	ratingKey: string;
	serverId: string | null;
	title: string;
	archivedOnly: boolean;
}

export interface MediaDetailsOpenOptions {
	preferSeries?: boolean;
	serverId?: string | null;
	/** Availability hint from Miru's synced library cache (`false` = known removed, `null`/undefined = unknown). */
	mediaAvailable?: boolean | null;
	/** Display title for the unavailable popover and history filter link. */
	title?: string | null;
	/** Optional search query used for the unavailable popover's "Filter in History" link (defaults to `title`). */
	historyQuery?: string | null;
	/** Display server name for the unavailable popover copy. */
	serverName?: string | null;
	/** Trigger element used to anchor the lightweight unavailable popover when still connected. */
	anchorEl?: HTMLElement | null;
	/** Bypass proactive availability suppression to fetch archived Miru stats in the modal. */
	forceFetch?: boolean;
	/** Explicitly request Miru's recorded archived stats without querying upstream media servers. */
	archivedOnly?: boolean;
	/** Internal flag used by `back()` so popping history does not push back onto the stack. */
	skipHistoryPush?: boolean;
}

export interface MediaUnavailableState {
	ratingKey: string;
	serverId: string | null;
	title: string | null;
	historyQuery?: string | null;
	serverName: string | null;
	anchorEl: HTMLElement | null;
	preferSeries: boolean;
	/** True when Miru has recorded history for this item so the user can still inspect archived stats. */
	canViewRecordedStats: boolean;
}

export interface MediaDetailsModalStoreOptions {
	/** Delay before revealing a cold loading sheet so fast LAN fetches open directly to full content. */
	loadingRevealDelayMs?: number;
	/** Delay before dimming existing content while switching items inside an already-open modal. */
	refreshDimDelayMs?: number;
	/** Whether to hydrate repeat opens from the principal-scoped route cache. */
	useRouteCache?: boolean;
	/** TTL in milliseconds before a cached 404 expires so rescanned items can be re-checked without reloading. */
	missingKeyTtlMs?: number;
}

const DEFAULT_LOADING_REVEAL_DELAY_MS = 180;
const DEFAULT_REFRESH_DIM_DELAY_MS = 150;
const DEFAULT_MISSING_KEY_TTL_MS = 60_000;
const MAX_HISTORY_DEPTH = 12;

function mediaDetailsCacheKey(
	ratingKey: string,
	serverId: string | null,
	preferSeries: boolean,
	archivedOnly = false
): string {
	const mode = archivedOnly ? 'archived' : preferSeries ? 'series' : 'item';
	return `media:details:${serverId ?? 'default'}:${mode}:${ratingKey}`;
}

function areMediaDetailsEqual(a: MediaDetailsResponse, b: MediaDetailsResponse): boolean {
	return JSON.stringify(a) === JSON.stringify(b);
}

async function defaultFetchMediaDetails(
	ratingKey: string,
	serverId?: string | null,
	options?: { archived?: boolean; signal?: AbortSignal }
): Promise<MediaDetailsResponse> {
	const normalizedServerId = serverId?.trim() || undefined;
	const query = {
		...(normalizedServerId ? { serverId: normalizedServerId } : {}),
		...(options?.archived ? { archived: true } : {})
	};
	return unwrap(
		await api.GET('/api/v1/media/{ratingKey}', {
			params: {
				path: { ratingKey },
				...(Object.keys(query).length > 0 ? { query } : {})
			},
			...(options?.signal ? { signal: options.signal } : {})
		})
	);
}

export class MediaDetailsModalStore {
	isOpen = $state(false);
	ratingKey = $state<string | null>(null);
	serverId = $state<string | null>(null);
	pendingTitle = $state<string | null>(null);
	loading = $state(false);
	refreshing = $state(false);
	error = $state<string | null>(null);
	errorStatus = $state<number | null>(null);
	errorRetryable = $state(true);
	errorCanViewRecordedStats = $state(false);
	data = $state.raw<MediaDetailsResponse | null>(null);
	history = $state<MediaDetailsHistoryEntry[]>([]);
	unavailable = $state<MediaUnavailableState | null>(null);

	private requestToken = 0;
	private readonly missingKeys = new Map<string, number>();
	private openRevealTimer: ReturnType<typeof setTimeout> | null = null;
	private refreshDimTimer: ReturnType<typeof setTimeout> | null = null;
	private abortController: AbortController | null = null;
	private pendingEscapeCleanup: (() => void) | null = null;
	private returnFocusEl: HTMLElement | null = null;
	private readonly fetcher: MediaDetailsFetcher;
	private readonly loadingRevealDelayMs: number;
	private readonly refreshDimDelayMs: number;
	private readonly useRouteCache: boolean;
	private readonly missingKeyTtlMs: number;

	constructor(
		fetcher: MediaDetailsFetcher = defaultFetchMediaDetails,
		options: MediaDetailsModalStoreOptions = {}
	) {
		this.fetcher = fetcher;
		this.loadingRevealDelayMs = options.loadingRevealDelayMs ?? DEFAULT_LOADING_REVEAL_DELAY_MS;
		this.refreshDimDelayMs = options.refreshDimDelayMs ?? DEFAULT_REFRESH_DIM_DELAY_MS;
		this.useRouteCache = options.useRouteCache ?? true;
		this.missingKeyTtlMs = options.missingKeyTtlMs ?? DEFAULT_MISSING_KEY_TTL_MS;
	}

	get canGoBack(): boolean {
		return this.history.length > 0;
	}

	get previousItem(): MediaDetailsHistoryEntry | null {
		return this.history.length > 0 ? this.history[this.history.length - 1] : null;
	}

	private clearPendingEscape(): void {
		this.pendingEscapeCleanup?.();
		this.pendingEscapeCleanup = null;
	}

	private armPendingEscape(): void {
		this.clearPendingEscape();
		if (typeof window === 'undefined') return;
		const onKeyDown = (event: KeyboardEvent) => {
			if (event.key === 'Escape' && !this.isOpen && this.loading) {
				event.preventDefault();
				this.close();
			}
		};
		window.addEventListener('keydown', onKeyDown);
		this.pendingEscapeCleanup = () => window.removeEventListener('keydown', onKeyDown);
	}

	private abortInFlight(): void {
		if (this.abortController) {
			this.abortController.abort();
			this.abortController = null;
		}
	}

	private clearTimers(): void {
		this.clearPendingEscape();
		if (this.openRevealTimer !== null) {
			clearTimeout(this.openRevealTimer);
			this.openRevealTimer = null;
		}
		if (this.refreshDimTimer !== null) {
			clearTimeout(this.refreshDimTimer);
			this.refreshDimTimer = null;
		}
	}

	private isMissingCached(key: string): boolean {
		const expiresAt = this.missingKeys.get(key);
		if (expiresAt === undefined) return false;
		if (Date.now() >= expiresAt) {
			this.missingKeys.delete(key);
			return false;
		}
		return true;
	}

	private markMissingCached(key: string): void {
		this.missingKeys.set(key, Date.now() + this.missingKeyTtlMs);
	}

	private captureReturnFocus(explicitAnchor?: HTMLElement | null): void {
		if (explicitAnchor && explicitAnchor.isConnected) {
			this.returnFocusEl = explicitAnchor;
			return;
		}
		if (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement) {
			const active = document.activeElement;
			if (active !== document.body && active !== document.documentElement) {
				this.returnFocusEl = active;
			}
		}
	}

	private restoreReturnFocus(): void {
		const el = this.returnFocusEl;
		this.returnFocusEl = null;
		if (!el || !el.isConnected) return;
		queueMicrotask(() => {
			if (el.isConnected) {
				el.focus();
			}
		});
	}

	private readCached(
		ratingKey: string,
		serverId: string | null,
		preferSeries: boolean,
		archivedOnly = false
	): MediaDetailsResponse | null {
		if (!this.useRouteCache) return null;
		return readRouteCache<MediaDetailsResponse>(
			mediaDetailsCacheKey(ratingKey, serverId, preferSeries, archivedOnly)
		);
	}

	private writeCached(
		requestedKey: string,
		requestedServerId: string | null,
		preferSeries: boolean,
		resolved: MediaDetailsResponse,
		archivedOnly = false
	): void {
		if (!this.useRouteCache) return;
		writeRouteCache(
			mediaDetailsCacheKey(requestedKey, requestedServerId, preferSeries, archivedOnly),
			resolved
		);
		const resolvedServerId = resolved.serverId?.trim() || requestedServerId;
		if (!archivedOnly && (resolved.ratingKey !== requestedKey || resolvedServerId !== requestedServerId || preferSeries)) {
			writeRouteCache(mediaDetailsCacheKey(resolved.ratingKey, resolvedServerId, false, false), resolved);
		}
	}

	private cacheKey(ratingKey: string, serverId: string | null): string {
		return `${serverId ?? ''}:${ratingKey}`;
	}

	private isStaleRequest(token: number, requestScope: RouteCacheScope | null): boolean {
		if (token !== this.requestToken) return true;
		if (activeRouteCacheScope() !== requestScope) {
			this.reset();
			return true;
		}
		return false;
	}

	async open(ratingKey: string, options?: MediaDetailsOpenOptions): Promise<void> {
		const trimmed = ratingKey.trim();
		if (!trimmed) return;

		this.clearTimers();
		this.abortInFlight();
		const requestedServerId = options?.serverId?.trim() || null;
		const preferSeries = Boolean(options?.preferSeries);
		const serverLacksMediaDetails =
			requestedServerId !== null && !serversStore.supportsMediaDetails(requestedServerId);
		const archivedOnly = Boolean(options?.archivedOnly) || serverLacksMediaDetails;
		const normalizedTitle = options?.title?.trim() || null;
		const normalizedHistoryQuery = options?.historyQuery?.trim() || null;
		const normalizedServerName = options?.serverName?.trim() || null;
		const key = this.cacheKey(trimmed, requestedServerId);
		const isCachedNotFound = this.isMissingCached(key);
		const isKnownUnavailable = options?.mediaAvailable === false;

		if (!options?.forceFetch && !archivedOnly && (isKnownUnavailable || isCachedNotFound)) {
			this.requestToken++;
			this.isOpen = false;
			this.ratingKey = trimmed;
			this.serverId = requestedServerId;
			this.pendingTitle = null;
			this.loading = false;
			this.refreshing = false;
			this.error = null;
			this.errorStatus = null;
			this.errorRetryable = true;
			this.errorCanViewRecordedStats = false;
			this.data = null;
			this.history = [];
			this.unavailable = {
				ratingKey: trimmed,
				serverId: requestedServerId,
				title: normalizedTitle,
				...(normalizedHistoryQuery ? { historyQuery: normalizedHistoryQuery } : {}),
				serverName: normalizedServerName,
				anchorEl: options?.anchorEl ?? null,
				preferSeries,
				canViewRecordedStats: !isCachedNotFound
			};
			return;
		}

		const token = ++this.requestToken;
		const requestScope = activeRouteCacheScope();
		const wasOpen = this.isOpen;
		if (!wasOpen) {
			this.captureReturnFocus(options?.anchorEl ?? this.unavailable?.anchorEl ?? null);
			this.history = [];
		} else if (
			!options?.skipHistoryPush &&
			this.data !== null &&
			(this.data.ratingKey !== trimmed || (this.data.serverId?.trim() || null) !== requestedServerId)
		) {
			const currentEntry: MediaDetailsHistoryEntry = {
				ratingKey: this.data.ratingKey,
				serverId: this.data.serverId?.trim() || null,
				title: this.data.title,
				archivedOnly: Boolean(this.data.removedFromServer)
			};
			const nextHistory = [...this.history, currentEntry];
			this.history =
				nextHistory.length > MAX_HISTORY_DEPTH
					? nextHistory.slice(nextHistory.length - MAX_HISTORY_DEPTH)
					: nextHistory;
		}

		this.unavailable = null;
		this.pendingTitle = normalizedTitle;
		const rawCached = this.readCached(trimmed, requestedServerId, preferSeries, archivedOnly);
		const cached =
			(options?.forceFetch || isKnownUnavailable || archivedOnly) && rawCached && !rawCached.removedFromServer
				? null
				: rawCached;

		if (cached) {
			this.ratingKey = cached.ratingKey;
			this.serverId = cached.serverId?.trim() || requestedServerId;
			this.data = cached;
			this.pendingTitle = null;
			this.error = null;
			this.errorStatus = null;
			this.errorRetryable = true;
			this.errorCanViewRecordedStats = false;
			this.loading = false;
			this.refreshing = false;
			this.isOpen = true;
		} else {
			this.ratingKey = trimmed;
			this.serverId = requestedServerId;
			this.loading = true;
			this.refreshing = false;
			this.error = null;
			this.errorStatus = null;
			this.errorRetryable = true;
			this.errorCanViewRecordedStats = false;

			if (!wasOpen) {
				this.data = null;
				if (this.loadingRevealDelayMs <= 0) {
					this.isOpen = true;
				} else {
					this.armPendingEscape();
					this.openRevealTimer = setTimeout(() => {
						this.openRevealTimer = null;
						this.clearPendingEscape();
						if (this.isStaleRequest(token, requestScope)) return;
						if (this.loading) {
							this.isOpen = true;
						}
					}, this.loadingRevealDelayMs);
				}
			} else if (this.data !== null) {
				// Keep the current item visible while navigating to its series/season to prevent height collapse.
				this.refreshDimTimer = setTimeout(() => {
					this.refreshDimTimer = null;
					if (this.isStaleRequest(token, requestScope)) return;
					if (this.loading) {
						this.refreshing = true;
					}
				}, this.refreshDimDelayMs);
			}
		}

		const controller = typeof AbortController !== 'undefined' ? new AbortController() : null;
		this.abortController = controller;

		try {
			const response = archivedOnly
				? await this.fetcher(trimmed, requestedServerId, {
						archived: true,
						...(controller ? { signal: controller.signal } : {})
					})
				: controller
					? await this.fetcher(trimmed, requestedServerId, { signal: controller.signal })
					: await this.fetcher(trimmed, requestedServerId);
			if (this.isStaleRequest(token, requestScope)) return;
			const resolvedServerId = response.serverId?.trim() || requestedServerId;
			const seriesKey = response.series?.ratingKey?.trim();
			let resolvedResponse = response;
			if (
				!archivedOnly &&
				preferSeries &&
				!response.removedFromServer &&
				response.mediaType.trim().toLowerCase() !== 'show' &&
				seriesKey &&
				seriesKey !== response.ratingKey
			) {
				try {
					const seriesResponse = controller
						? await this.fetcher(seriesKey, resolvedServerId, { signal: controller.signal })
						: await this.fetcher(seriesKey, resolvedServerId);
					if (this.isStaleRequest(token, requestScope)) return;
					resolvedResponse = seriesResponse;
				} catch {
					if (this.isStaleRequest(token, requestScope)) return;
					resolvedResponse = response;
				}
			}
			this.clearTimers();
			if (this.abortController === controller) this.abortController = null;
			this.missingKeys.delete(key);
			const nextServerId = resolvedResponse.serverId?.trim() || resolvedServerId;
			const unchangedCached =
				cached !== null &&
				this.data === cached &&
				this.ratingKey === resolvedResponse.ratingKey &&
				this.serverId === nextServerId &&
				areMediaDetailsEqual(cached, resolvedResponse);
			if (!unchangedCached) {
				this.ratingKey = resolvedResponse.ratingKey;
				this.serverId = nextServerId;
				this.data = resolvedResponse;
			}
			this.pendingTitle = null;
			this.error = null;
			this.errorStatus = null;
			this.errorRetryable = true;
			this.errorCanViewRecordedStats = false;
			this.loading = false;
			this.refreshing = false;
			this.isOpen = true;
			this.writeCached(trimmed, requestedServerId, preferSeries, resolvedResponse, archivedOnly);
		} catch (err) {
			if (this.isStaleRequest(token, requestScope)) return;
			if (err instanceof DOMException && err.name === 'AbortError') return;
			this.clearTimers();
			if (this.abortController === controller) this.abortController = null;
			if (err instanceof MiruApiError && err.status === 404) {
				this.markMissingCached(key);
				this.isOpen = false;
				this.pendingTitle = null;
				this.loading = false;
				this.refreshing = false;
				this.error = null;
				this.errorStatus = null;
				this.errorRetryable = true;
				this.errorCanViewRecordedStats = false;
				this.data = null;
				this.history = [];
				this.unavailable = {
					ratingKey: trimmed,
					serverId: requestedServerId,
					title: normalizedTitle,
					...(normalizedHistoryQuery ? { historyQuery: normalizedHistoryQuery } : {}),
					serverName: normalizedServerName,
					anchorEl: options?.anchorEl ?? null,
					preferSeries,
					canViewRecordedStats: false
				};
				return;
			}
			const isAuthOrForbidden = err instanceof MiruApiError && (err.status === 401 || err.status === 403);
			if (cached && !isAuthOrForbidden) {
				// Background SWR revalidation failed transiently — keep the cached snapshot visible.
				this.loading = false;
				this.refreshing = false;
				return;
			}
			this.data = null;
			this.pendingTitle = null;
			if (err instanceof MiruApiError) {
				this.error = err.detail;
				this.errorStatus = err.status;
				this.errorRetryable = err.status >= 500 || err.status === 408 || err.status === 429;
				this.errorCanViewRecordedStats =
					!archivedOnly &&
					Boolean(trimmed) &&
					(err.status >= 500 || err.status === 408 || err.status === 409 || err.status === 429);
			} else if (err instanceof Error && err.message.trim().length > 0) {
				this.error = err.message;
				this.errorStatus = null;
				this.errorRetryable = true;
				this.errorCanViewRecordedStats = !archivedOnly && Boolean(trimmed);
			} else {
				this.error = 'Failed to load media details';
				this.errorStatus = null;
				this.errorRetryable = true;
				this.errorCanViewRecordedStats = !archivedOnly && Boolean(trimmed);
			}
			this.loading = false;
			this.refreshing = false;
			this.isOpen = true;
		}
	}

	async back(): Promise<void> {
		if (this.history.length === 0) return;
		const prev = this.history[this.history.length - 1];
		this.history = this.history.slice(0, -1);
		await this.open(prev.ratingKey, {
			serverId: prev.serverId,
			title: prev.title,
			archivedOnly: prev.archivedOnly,
			forceFetch: prev.archivedOnly,
			skipHistoryPush: true
		});
	}

	dismissUnavailable(): void {
		this.unavailable = null;
	}

	close(options?: { restoreFocus?: boolean }): void {
		const shouldRestore = options?.restoreFocus !== false;
		this.clearTimers();
		this.abortInFlight();
		this.requestToken++;
		this.isOpen = false;
		this.pendingTitle = null;
		this.loading = false;
		this.refreshing = false;
		this.error = null;
		this.errorStatus = null;
		this.errorRetryable = true;
		this.errorCanViewRecordedStats = false;
		this.history = [];
		this.unavailable = null;
		if (shouldRestore) {
			this.restoreReturnFocus();
		} else {
			this.returnFocusEl = null;
		}
	}

	reset(): void {
		this.clearTimers();
		this.abortInFlight();
		this.requestToken++;
		this.isOpen = false;
		this.ratingKey = null;
		this.serverId = null;
		this.pendingTitle = null;
		this.loading = false;
		this.refreshing = false;
		this.error = null;
		this.errorStatus = null;
		this.errorRetryable = true;
		this.errorCanViewRecordedStats = false;
		this.data = null;
		this.history = [];
		this.unavailable = null;
		this.returnFocusEl = null;
		this.missingKeys.clear();
	}

	clearMissingCache(): void {
		this.missingKeys.clear();
	}
}

export const mediaDetailsModal = new MediaDetailsModalStore();

onRouteCacheClear(() => {
	mediaDetailsModal.reset();
});
