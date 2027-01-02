import { browser } from '$app/env';
import { api } from '$api/client';
import type {
	ActiveStreamDto,
	ActiveStreamsResponse,
	MediaServersResponse,
	SessionStartedEventDto,
	SessionStoppedEventDto,
	SessionUpdatedEventDto,
	UserNotificationEventDto
} from '$api/types';
import { filterStreamsByCapabilities, streamKey } from '$lib/format/streams';
import { capabilitiesStore } from './capabilities.svelte';
import { terminationsStore } from './terminations.svelte';

export type SseStatus = 'connecting' | 'connected' | 'reconnecting' | 'offline';

export interface StreamBandwidthTotals {
	total: number;
	lan: number;
	wan: number;
}

/** Computes aggregate, LAN, and WAN bandwidth totals (in kbps) across a list of active streams. */
export function computeStreamBandwidthTotals(
	streams: ReadonlyArray<ActiveStreamDto>
): StreamBandwidthTotals {
	let total = 0;
	let lan = 0;
	let wan = 0;
	for (const s of streams) {
		const kbps = s.technical.bandwidthKbps ?? 0;
		total += kbps;
		if ((s.player.location ?? 'lan').toLowerCase() === 'wan') wan += kbps;
		else lan += kbps;
	}
	return { total, lan, wan };
}

const BASE_BACKOFF_MS = 1_000;
const MAX_BACKOFF_MS = 30_000;
const LAST_NOTIFICATION_CURSOR_STORAGE_KEY_PREFIX = 'miru-sse-last-notification-id:';
const LEGACY_LAST_NOTIFICATION_CURSOR_STORAGE_KEY = 'miru-sse-last-notification-id';

function cursorStorageKeyFor(accountId: string | null): string | null {
	return accountId ? `${LAST_NOTIFICATION_CURSOR_STORAGE_KEY_PREFIX}${accountId}` : null;
}

function readStoredNotificationCursor(accountId: string | null): string | null {
	if (typeof window === 'undefined') return null;
	const key = cursorStorageKeyFor(accountId);
	if (!key) return null;
	try {
		return window.sessionStorage?.getItem(key)?.trim() || null;
	} catch {
		return null;
	}
}

function writeStoredNotificationCursor(accountId: string | null, cursor: string | null): void {
	if (typeof window === 'undefined') return;
	try {
		// Remove unscoped legacy key if present so previous releases cannot leak cursors across accounts.
		window.sessionStorage?.removeItem(LEGACY_LAST_NOTIFICATION_CURSOR_STORAGE_KEY);
		const key = cursorStorageKeyFor(accountId);
		if (!key) return;
		if (cursor) {
			window.sessionStorage?.setItem(key, cursor);
		} else {
			window.sessionStorage?.removeItem(key);
		}
	} catch {
		// Ignore private-mode / quota failures
	}
}

/** The server sends a `heartbeat` event this often (DEFAULT_SSE_KEEPALIVE_INTERVAL in Application.kt) */
export const HEARTBEAT_INTERVAL_MS = 15_000;
/**
 * With no event at all for two heartbeats, the stream has stalled even if the connection still looks open: a proxy
 * that stopped forwarding, or a network that dropped without closing the socket. The UI then stops claiming it is live.
 */
export const STALL_AFTER_MS = 2 * HEARTBEAT_INTERVAL_MS + 2_000;

export interface StreamsStoreOptions {
	onStreamsChange?: (streams: ReadonlyArray<ActiveStreamDto>) => void;
}

export class StreamsStore {
	streams = $state<ActiveStreamDto[]>([]);
	status = $state<SseStatus>('offline');
	serverName = $state<string | null>(null);
	lastUpdatedAtMs = $state<number | null>(null);
	/** Timestamp of the most recent completed/stopped stream observed via SSE (for history freshness banners). */
	lastStoppedAtMs = $state<number | null>(null);
	/** When the last event of any kind arrived, heartbeats included: how fresh what the UI shows is */
	lastEventAtMs = $state<number | null>(null);

	private es: EventSource | null = null;
	private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
	private stallTimer: ReturnType<typeof setTimeout> | null = null;
	private visibilityHandler: (() => void) | null = null;
	private openedAtMs = 0;
	private attempt = 0;
	private active = false;
	private serverStatusListeners = new Set<(payload: MediaServersResponse) => void>();
	private userNotificationListeners = new Set<(payload: UserNotificationEventDto) => void>();
	private boundAccountId: string | null = null;
	private boundScopeKey: string | null = null;
	private lastNotificationCursor: string | null = null;
	private readonly onStreamsChange?: (streams: ReadonlyArray<ActiveStreamDto>) => void;

	constructor(options?: StreamsStoreOptions) {
		this.onStreamsChange = options?.onStreamsChange;
	}

	/** Subscribes to `server_status` events pushed over the SSE stream; returns an unsubscribe function. */
	onServerStatus(listener: (payload: MediaServersResponse) => void): () => void {
		this.serverStatusListeners.add(listener);
		return () => {
			this.serverStatusListeners.delete(listener);
		};
	}

	/** Subscribes to per-account `user_notification` events pushed over the SSE stream; returns an unsubscribe function. */
	onUserNotification(listener: (payload: UserNotificationEventDto) => void): () => void {
		this.userNotificationListeners.add(listener);
		return () => {
			this.userNotificationListeners.delete(listener);
		};
	}

	get isLive(): boolean {
		return this.status === 'connected';
	}

	get totalCount(): number {
		return this.streams.length;
	}

	private readonly bandwidthTotals = $derived.by(() => computeStreamBandwidthTotals(this.streams));

	private readonly capabilityVisibleStreams = $derived.by(() =>
		filterStreamsByCapabilities(this.streams, {
			musicEnabled: capabilitiesStore.musicEnabled,
			liveTvEnabled: capabilitiesStore.liveTvEnabled
		})
	);

	private readonly visibleBandwidth = $derived.by(() =>
		this.capabilityVisibleStreams === this.streams
			? this.bandwidthTotals
			: computeStreamBandwidthTotals(this.capabilityVisibleStreams)
	);

	/** Streams filtered against currently enabled capability flags (music, live TV). */
	get visibleStreams(): ActiveStreamDto[] {
		return this.capabilityVisibleStreams;
	}

	/** Capability-filtered streams optionally scoped to a single media server. */
	visibleStreamsForServer(serverId: string | null): ActiveStreamDto[] {
		const visible = this.capabilityVisibleStreams;
		return serverId ? visible.filter((s) => s.serverId === serverId) : visible;
	}

	get visibleCount(): number {
		return this.capabilityVisibleStreams.length;
	}

	get visibleBandwidthTotals(): StreamBandwidthTotals {
		return this.visibleBandwidth;
	}

	get visibleTotalBandwidthKbps(): number {
		return this.visibleBandwidth.total;
	}

	get visibleLanBandwidthKbps(): number {
		return this.visibleBandwidth.lan;
	}

	get visibleWanBandwidthKbps(): number {
		return this.visibleBandwidth.wan;
	}

	get totalBandwidthKbps(): number {
		return this.bandwidthTotals.total;
	}

	get lanBandwidthKbps(): number {
		return this.bandwidthTotals.lan;
	}

	get wanBandwidthKbps(): number {
		return this.bandwidthTotals.wan;
	}

	/**
	 * Binds the SSE stream and its replay cursor to a specific account and authorization scope
	 * (role + linked media users). Switching accounts or scope while already connected clears stale
	 * streams and forces a fresh EventSource so the updated session never reuses privileged data.
	 */
	bindAccount(accountId: string | null, scopeKey?: string | null): void {
		const normalized = accountId?.trim() || null;
		const normalizedScope = normalized ? scopeKey?.trim() || normalized : null;
		if (this.boundAccountId === normalized && this.boundScopeKey === normalizedScope) return;
		const accountChanged = this.boundAccountId !== normalized;
		const hadBoundScope = this.boundScopeKey !== null;
		this.boundAccountId = normalized;
		this.boundScopeKey = normalizedScope;
		if (accountChanged) {
			this.lastNotificationCursor = readStoredNotificationCursor(normalized);
		}
		if (!normalized) {
			if (this.active) {
				this.disconnect();
			}
			return;
		}
		if (hadBoundScope) {
			this.streams = [];
			this.lastEventAtMs = null;
			this.lastUpdatedAtMs = null;
			this.lastStoppedAtMs = null;
			this.serverName = null;
		}
		if (this.active) {
			this.reconnectNow();
		}
	}

	connect(): void {
		if (!browser || this.active) return;
		this.active = true;
		this.attempt = 0;
		this.openEventSource();
		this.attachVisibilityHandler();
	}

	/** Immediately cancels any pending backoff timer and opens a fresh SSE connection. */
	reconnectNow(): void {
		if (!browser) return;
		if (this.reconnectTimer !== null) {
			clearTimeout(this.reconnectTimer);
			this.reconnectTimer = null;
		}
		this.clearStallTimer();
		this.active = true;
		this.attempt = 0;
		this.attachVisibilityHandler();
		this.openEventSource();
	}

	private attachVisibilityHandler(): void {
		if (typeof document !== 'undefined' && !this.visibilityHandler) {
			const onVisibility = () => {
				if (document.visibilityState === 'visible') {
					this.checkForStall();
				}
			};
			document.addEventListener('visibilitychange', onVisibility);
			this.visibilityHandler = onVisibility;
		}
	}

	disconnect(options?: { clearCursor?: boolean }): void {
		this.active = false;
		if (this.reconnectTimer !== null) {
			clearTimeout(this.reconnectTimer);
			this.reconnectTimer = null;
		}
		this.clearStallTimer();
		if (this.visibilityHandler && typeof document !== 'undefined') {
			document.removeEventListener('visibilitychange', this.visibilityHandler);
			this.visibilityHandler = null;
		}
		if (this.es) {
			this.es.close();
			this.es = null;
		}
		if (options?.clearCursor) {
			this.lastNotificationCursor = null;
			writeStoredNotificationCursor(this.boundAccountId, null);
			this.boundAccountId = null;
			this.boundScopeKey = null;
		}
		this.streams = [];
		this.lastEventAtMs = null;
		this.lastUpdatedAtMs = null;
		this.lastStoppedAtMs = null;
		this.openedAtMs = 0;
		this.attempt = 0;
		this.status = 'offline';
		this.serverName = null;
	}

	async refresh(): Promise<void> {
		const res = await api.GET('/api/v1/streams');
		if (res.data && Array.isArray(res.data.streams)) {
			this.applySnapshot(res.data);
		}
	}

	applySnapshot(payload: ActiveStreamsResponse): void {
		const isInitialSnapshot = this.lastUpdatedAtMs === null;
		const previousKeys = !isInitialSnapshot && this.streams.length > 0
			? new Set(this.streams.map((s) => streamKey(s)))
			: null;
		const sorted = [...payload.streams].sort((a, b) => a.startedAtMs - b.startedAtMs);
		const sameOrderAndKeys =
			sorted.length === this.streams.length &&
			sorted.every((stream, idx) => streamKey(stream) === streamKey(this.streams[idx]));

		if (sameOrderAndKeys) {
			for (let i = 0; i < sorted.length; i += 1) {
				patchStreamInPlace(this.streams[i], sorted[i]);
			}
		} else {
			const existingByKey = new Map(this.streams.map((s) => [streamKey(s), s]));
			this.streams = sorted.map((incoming) => {
				const existing = existingByKey.get(streamKey(incoming));
				if (existing) {
					patchStreamInPlace(existing, incoming);
					return existing;
				}
				return incoming;
			});
		}
		this.serverName = payload.serverName?.trim() || null;
		const nowMs = Date.now();
		this.lastUpdatedAtMs = nowMs;
		if (previousKeys && !sameOrderAndKeys) {
			const nextKeys = new Set(this.streams.map((s) => streamKey(s)));
			for (const prevKey of previousKeys) {
				if (!nextKeys.has(prevKey)) {
					this.lastStoppedAtMs = nowMs;
					break;
				}
			}
		}
		if (!sameOrderAndKeys || isInitialSnapshot) {
			this.onStreamsChange?.(this.streams);
		}
	}

	applyStarted(payload: SessionStartedEventDto): void {
		this.upsertStream(payload.stream);
		this.lastUpdatedAtMs = Date.now();
	}

	applyUpdated(payload: SessionUpdatedEventDto): void {
		this.upsertStream(payload.stream);
		this.lastUpdatedAtMs = Date.now();
	}

	applyStopped(payload: SessionStoppedEventDto): void {
		const targetKey = `${payload.serverId}:${payload.sessionKey}:${payload.ratingKey}`;
		this.streams = this.streams.filter((s) => streamKey(s) !== targetKey);
		const nowMs = Date.now();
		this.lastUpdatedAtMs = nowMs;
		this.lastStoppedAtMs = nowMs;
		this.onStreamsChange?.(this.streams);
	}

	private upsertStream(stream: ActiveStreamDto): void {
		const key = streamKey(stream);
		const idx = this.streams.findIndex((s) => streamKey(s) === key);
		if (idx >= 0) {
			patchStreamInPlace(this.streams[idx], stream);
		} else {
			this.streams = [...this.streams, stream];
		}
	}

	/**
	 * Replaces a stream that has gone quiet for longer than two heartbeats with a new one.
	 * A connection that opened but never sent its snapshot counts as quiet from the moment it opened.
	 */
	checkForStall(nowMs: number = Date.now()): void {
		if (!this.active || this.es === null) return;
		const lastSignOfLife = Math.max(this.lastEventAtMs ?? 0, this.openedAtMs);
		const elapsed = nowMs - lastSignOfLife;
		if (elapsed <= STALL_AFTER_MS) {
			this.scheduleStallTimer(STALL_AFTER_MS - elapsed + 1);
			return;
		}
		this.clearStallTimer();
		this.es.close();
		this.es = null;
		this.scheduleReconnect();
	}

	private clearStallTimer(): void {
		if (this.stallTimer !== null) {
			clearTimeout(this.stallTimer);
			this.stallTimer = null;
		}
	}

	private scheduleStallTimer(delayMs: number = STALL_AFTER_MS + 1): void {
		this.clearStallTimer();
		if (!this.active || this.es === null) return;
		this.stallTimer = setTimeout(() => {
			this.stallTimer = null;
			this.checkForStall();
		}, Math.max(1, delayMs));
	}

	private markEvent(): void {
		this.lastEventAtMs = Date.now();
		this.scheduleStallTimer();
	}

	private recordNotificationCursor(cursor: string | null | undefined): void {
		const trimmed = cursor?.trim();
		if (!trimmed) return;
		this.lastNotificationCursor = trimmed;
		writeStoredNotificationCursor(this.boundAccountId, trimmed);
	}

	private openEventSource(): void {
		if (!this.active || !browser) return;
		if (this.es) {
			this.es.close();
			this.es = null;
		}
		this.status = this.attempt === 0 ? 'connecting' : 'reconnecting';

		const sseUrl = this.lastNotificationCursor
			? `/api/v1/streams/events?afterNotificationId=${encodeURIComponent(this.lastNotificationCursor)}`
			: '/api/v1/streams/events';
		const es = new EventSource(sseUrl, { withCredentials: true });
		this.es = es;
		this.openedAtMs = Date.now();
		this.scheduleStallTimer();

		// Live only once the snapshot arrives: a proxy can accept the connection and still forward nothing
		es.addEventListener('snapshot', (ev) => {
			if (this.es !== es) return;
			try {
				const msg = ev as MessageEvent;
				const parsed = JSON.parse(msg.data) as ActiveStreamsResponse;
				this.applySnapshot(parsed);
				this.recordNotificationCursor(msg.lastEventId);
				this.markEvent();
				this.status = 'connected';
				this.attempt = 0;
			} catch {
				// Ignore malformed frame
			}
		});

		es.addEventListener('heartbeat', () => {
			if (this.es !== es || this.status !== 'connected') return;
			this.markEvent();
		});

		es.addEventListener('session_started', (ev) => {
			if (this.es !== es) return;
			try {
				const parsed = JSON.parse((ev as MessageEvent).data) as SessionStartedEventDto;
				this.applyStarted(parsed);
				if (this.status === 'connected') this.markEvent();
			} catch {
				// Ignore malformed frame
			}
		});

		es.addEventListener('session_updated', (ev) => {
			if (this.es !== es) return;
			try {
				const parsed = JSON.parse((ev as MessageEvent).data) as SessionUpdatedEventDto;
				this.applyUpdated(parsed);
				if (this.status === 'connected') this.markEvent();
			} catch {
				// Ignore malformed frame
			}
		});

		es.addEventListener('session_stopped', (ev) => {
			if (this.es !== es) return;
			try {
				const parsed = JSON.parse((ev as MessageEvent).data) as SessionStoppedEventDto;
				this.applyStopped(parsed);
				if (this.status === 'connected') this.markEvent();
			} catch {
				// Ignore malformed frame
			}
		});

		es.addEventListener('server_status', (ev) => {
			if (this.es !== es) return;
			try {
				const parsed = JSON.parse((ev as MessageEvent).data) as MediaServersResponse;
				if (parsed && Array.isArray(parsed.servers)) {
					for (const listener of this.serverStatusListeners) {
						listener(parsed);
					}
					if (this.status === 'connected') this.markEvent();
				}
			} catch {
				// Ignore malformed frame
			}
		});

		es.addEventListener('user_notification', (ev) => {
			if (this.es !== es) return;
			try {
				const msg = ev as MessageEvent;
				const parsed = JSON.parse(msg.data) as UserNotificationEventDto;
				if (parsed && typeof parsed.id === 'string' && typeof parsed.title === 'string') {
					this.recordNotificationCursor(msg.lastEventId || parsed.id);
					for (const listener of this.userNotificationListeners) {
						listener(parsed);
					}
					if (this.status === 'connected') this.markEvent();
				}
			} catch {
				// Ignore malformed frame
			}
		});

		es.onerror = () => {
			if (this.es !== es) return;
			es.close();
			this.es = null;
			if (!this.active) return;
			this.scheduleReconnect();
		};
	}

	private scheduleReconnect(): void {
		this.status = 'reconnecting';
		if (this.reconnectTimer !== null) return;
		const ceiling = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * Math.pow(2, this.attempt));
		this.attempt += 1;
		// Full jitter within [0.5 * ceiling, ceiling]
		const delayMs = Math.round(ceiling * (0.5 + Math.random() * 0.5));
		this.reconnectTimer = setTimeout(() => {
			this.reconnectTimer = null;
			this.openEventSource();
		}, delayMs);
	}
}

export const streamsStore = new StreamsStore({
	onStreamsChange: (streams) => {
		if (terminationsStore.items.length === 0) return;
		terminationsStore.sync(new Set(streams.map((s) => streamKey(s))));
	}
});

function patchFlatFields<T extends Record<string, unknown>>(target: T, source: T): void {
	for (const k in source) {
		if (Object.prototype.hasOwnProperty.call(source, k) && target[k] !== source[k]) {
			target[k] = source[k];
		}
	}
	for (const k in target) {
		if (Object.prototype.hasOwnProperty.call(target, k) && !(k in source)) {
			delete target[k];
		}
	}
}

function patchStreamInPlace(target: ActiveStreamDto, next: ActiveStreamDto): void {
	if (target.sessionId !== next.sessionId) target.sessionId = next.sessionId;
	if (target.serverName !== next.serverName) target.serverName = next.serverName;
	if (target.serverType !== next.serverType) target.serverType = next.serverType;
	if (target.state !== next.state) target.state = next.state;
	if (target.viewOffsetMs !== next.viewOffsetMs) target.viewOffsetMs = next.viewOffsetMs;
	if (target.progressPercent !== next.progressPercent) target.progressPercent = next.progressPercent;
	if (target.startedAtMs !== next.startedAtMs) target.startedAtMs = next.startedAtMs;
	if (target.lastSeenAtMs !== next.lastSeenAtMs) target.lastSeenAtMs = next.lastSeenAtMs;
	if (target.pausedDurationSec !== next.pausedDurationSec) target.pausedDurationSec = next.pausedDurationSec;
	if (target.currentPausedDurationSec !== next.currentPausedDurationSec) {
		target.currentPausedDurationSec = next.currentPausedDurationSec;
	}
	patchFlatFields(target.user as Record<string, unknown>, next.user as Record<string, unknown>);
	patchFlatFields(target.media as Record<string, unknown>, next.media as Record<string, unknown>);
	patchFlatFields(target.player as Record<string, unknown>, next.player as Record<string, unknown>);
	patchFlatFields(target.technical as Record<string, unknown>, next.technical as Record<string, unknown>);
}
