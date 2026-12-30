import type { UserNotificationEventDto } from '$api/types';
import {
	browserNotificationsStore,
	type BrowserNotificationsController
} from '$lib/notifications/browserNotifications.svelte';

export type ToastTone = 'info' | 'success' | 'warning' | 'error';
export type ToastVariant = 'default' | 'compact';
export type ToastActionIcon = 'undo' | 'retry';

export interface ToastAction {
	label: string;
	href?: string;
	onclick?: () => void;
	icon?: ToastActionIcon;
}

export interface ToastInput {
	id?: string;
	tone?: ToastTone;
	/** Visual density: `'compact'` renders a sleek single-line status capsule for terse saves; `'default'` renders a rich card. */
	variant?: ToastVariant;
	title: string;
	detail?: string | null;
	dedupeKey?: string | null;
	inlineScope?: string | null;
	action?: ToastAction | null;
	/** Auto-dismiss delay in milliseconds, or `null` for persistent until dismissed. */
	durationMs?: number | null;
	/** Whether this notification may mirror to opt-in browser OS notifications when the tab is hidden. */
	notifyInBackground?: boolean;
	/** True when this toast came from an SSE `user_notification` frame (already Web-Pushed if subscribed). */
	fromServer?: boolean;
}

export interface ToastItem {
	id: string;
	tone: ToastTone;
	variant: ToastVariant;
	title: string;
	detail: string | null;
	dedupeKey: string | null;
	inlineScope: string | null;
	action: ToastAction | null;
	durationMs: number | null;
	createdAtMs: number;
	updateCount: number;
	notifyInBackground: boolean;
}

export const DEFAULT_TOAST_DURATION_MS = 5_000;
export const DEFAULT_ACTION_TOAST_DURATION_MS = 6_500;
export const DEFAULT_COMPACT_TOAST_DURATION_MS = 2_800;
export const DEFAULT_COMPACT_ACTION_TOAST_DURATION_MS = 5_000;
export const DEFAULT_WARNING_TOAST_DURATION_MS = 8_000;
export const MAX_RETAINED_TOASTS = 8;

const SEEN_STORAGE_KEY_PREFIX = 'miru-seen-notifications:';
const MAX_SEEN_NOTIFICATION_IDS = 50;

interface TimerEntry {
	remainingMs: number;
	startedAtMs: number | null;
	handle: ReturnType<typeof setTimeout> | null;
}

type DocumentWithAriaNotify = Document & {
	ariaNotify?: (announcement: string, options?: { priority?: 'normal' | 'high' }) => void;
};

function defaultDurationFor(
	tone: ToastTone,
	variant: ToastVariant,
	hasAction: boolean
): number | null {
	if (tone === 'error') return null;
	if (tone === 'warning') return DEFAULT_WARNING_TOAST_DURATION_MS;
	if (variant === 'compact') {
		return hasAction ? DEFAULT_COMPACT_ACTION_TOAST_DURATION_MS : DEFAULT_COMPACT_TOAST_DURATION_MS;
	}
	return hasAction ? DEFAULT_ACTION_TOAST_DURATION_MS : DEFAULT_TOAST_DURATION_MS;
}

function normalizeTone(raw: string | undefined): ToastTone {
	switch (raw) {
		case 'success':
		case 'warning':
		case 'error':
		case 'info':
			return raw;
		default:
			return 'info';
	}
}

function sanitizeHref(href: string | null | undefined): string | null {
	const trimmed = href?.trim();
	if (!trimmed) return null;
	if (
		!trimmed.startsWith('/') ||
		trimmed.startsWith('//') ||
		trimmed.startsWith('/\\') ||
		/[\s\u0000-\u001f\u007f\\]/.test(trimmed)
	) {
		return null;
	}
	return trimmed;
}

function getSessionStorage(): Storage | null {
	if (typeof window === 'undefined') return null;
	try {
		const ss = window.sessionStorage;
		if (!ss || typeof ss.getItem !== 'function' || typeof ss.setItem !== 'function') return null;
		return ss;
	} catch {
		return null;
	}
}

function readSeenIds(accountId: string | null): string[] {
	if (!accountId) return [];
	const storage = getSessionStorage();
	if (!storage) return [];
	try {
		const raw = storage.getItem(`${SEEN_STORAGE_KEY_PREFIX}${accountId}`);
		if (!raw) return [];
		const parsed = JSON.parse(raw);
		return Array.isArray(parsed) ? parsed.filter((item): item is string => typeof item === 'string') : [];
	} catch {
		return [];
	}
}

function writeSeenIds(accountId: string | null, ids: string[]): void {
	if (!accountId) return;
	const storage = getSessionStorage();
	if (!storage) return;
	try {
		storage.setItem(`${SEEN_STORAGE_KEY_PREFIX}${accountId}`, JSON.stringify(ids.slice(-MAX_SEEN_NOTIFICATION_IDS)));
	} catch {
		// Ignore quota / private-mode storage errors
	}
}

export interface ToastsStoreOptions {
	browserNotifications?: BrowserNotificationsController;
	invalidateOnServerNotification?: (dto: UserNotificationEventDto) => void;
	now?: () => number;
}

/**
 * Session-scoped in-app toast queue with per-surface inline suppression, hover/focus/hidden-tab
 * timer pausing, `dedupeKey` coalescing, reload-safe seen-ID tracking, and optional background
 * browser OS notification dispatch.
 */
export class ToastsStore {
	items = $state<ToastItem[]>([]);
	latestPoliteAnnouncement = $state('');
	politeAnnouncementSeq = $state(0);
	latestAssertiveAnnouncement = $state('');
	assertiveAnnouncementSeq = $state(0);
	liveRegionFallbackActive = $state(true);
	revision = $state(0);

	private readonly browserNotifications: BrowserNotificationsController;
	private invalidateOnServerNotification: ((dto: UserNotificationEventDto) => void) | null;
	private readonly now: () => number;
	private seq = 0;
	private accountId: string | null = null;
	private seenServerIds: string[] = [];
	private seenServerIdSet = new Set<string>();
	private inlineScopes = new Map<string, number>();
	private timers = new Map<string, TimerEntry>();
	private pausedByInteraction = $state(false);
	private pausedByHiddenTab = $state(false);
	private visibilityListener: (() => void) | null = null;

	constructor(options: ToastsStoreOptions = {}) {
		this.browserNotifications = options.browserNotifications ?? browserNotificationsStore;
		this.invalidateOnServerNotification = options.invalidateOnServerNotification ?? null;
		this.now = options.now ?? (() => Date.now());
	}

	setServerNotificationInvalidator(handler: ((dto: UserNotificationEventDto) => void) | null): void {
		this.invalidateOnServerNotification = handler;
	}

	get hasVisible(): boolean {
		return this.items.length > 0;
	}

	get isPaused(): boolean {
		return this.timersPaused;
	}

	bindAccount(accountId: string | null, options?: { syncServerPush?: boolean }): void {
		const normalized = accountId?.trim() || null;
		if (this.accountId !== normalized) {
			if (this.accountId !== null) {
				this.clearAll();
			}
			this.accountId = normalized;
			this.seenServerIds = readSeenIds(normalized);
			this.seenServerIdSet = new Set(this.seenServerIds);
		}
		this.browserNotifications.bindAccount(normalized, options);
		if (normalized) {
			this.attachVisibilitySync();
		}
	}

	/**
	 * Marks an inline feedback surface (e.g. `libraries:sync`, `admin:backups`, `import:tautulli`)
	 * as actively mounted and visible on the current page. Notifications matching an active inline
	 * scope suppress the floating in-app toast so the user never sees duplicate feedback.
	 */
	registerInlineScope(scope: string): () => void {
		const trimmed = scope.trim();
		if (!trimmed) return () => {};
		this.inlineScopes.set(trimmed, (this.inlineScopes.get(trimmed) ?? 0) + 1);
		let released = false;
		return () => {
			if (released) return;
			released = true;
			const count = (this.inlineScopes.get(trimmed) ?? 1) - 1;
			if (count <= 0) {
				this.inlineScopes.delete(trimmed);
			} else {
				this.inlineScopes.set(trimmed, count);
			}
		};
	}

	isInlineScopeActive(scope: string | null | undefined): boolean {
		const trimmed = scope?.trim();
		if (!trimmed) return false;
		return (this.inlineScopes.get(trimmed) ?? 0) > 0;
	}

	/**
	 * Pushes a toast into the queue (or updates an existing toast with the same `dedupeKey`).
	 * Returns `null` when suppressed because the matching inline feedback scope is active.
	 */
	push(input: ToastInput): ToastItem | null {
		const title = input.title.trim();
		if (!title) return null;

		const tone = input.tone ?? 'info';
		const detail = input.detail?.trim() || null;
		const variant: ToastVariant = input.variant === 'compact' && !detail ? 'compact' : 'default';
		const dedupeKey = input.dedupeKey?.trim() || null;
		const inlineScope = input.inlineScope?.trim() || null;
		const notifyInBackground = input.notifyInBackground ?? true;
		const fromServer = input.fromServer ?? false;
		const safeHref = sanitizeHref(input.action?.href);
		const action: ToastAction | null =
			input.action && input.action.label.trim() && (safeHref || input.action.onclick)
				? {
						label: input.action.label.trim(),
						...(safeHref ? { href: safeHref } : {}),
						...(input.action.onclick ? { onclick: input.action.onclick } : {}),
						...(input.action.icon ? { icon: input.action.icon } : {})
					}
				: null;
		const id = input.id?.trim() || `toast-${++this.seq}`;
		const isTabHidden =
			typeof document !== 'undefined' && document.visibilityState === 'hidden';

		// Suppress the floating in-app popover whenever the user stayed on the owning page.
		// If the tab itself is backgrounded, still allow the opt-in browser OS alert to notify them.
		if (inlineScope && this.isInlineScopeActive(inlineScope)) {
			if (notifyInBackground && isTabHidden) {
				void this.browserNotifications.notifyIfBackgrounded({
					id,
					title,
					detail,
					actionHref: action?.href ?? null,
					fromServer
				});
			}
			return null;
		}

		this.attachVisibilitySync();
		const durationMs =
			input.durationMs === undefined
				? defaultDurationFor(tone, variant, action !== null)
				: input.durationMs;
		const createdAtMs = this.now();

		const existingIdx = dedupeKey
			? this.items.findIndex((item) => item.dedupeKey === dedupeKey)
			: this.items.findIndex((item) => item.id === id);
		const existing = existingIdx >= 0 ? this.items[existingIdx] : null;
		const updateCount =
			existing && existing.tone === tone && existing.variant === variant
				? existing.updateCount + 1
				: 1;

		const toast: ToastItem = {
			id: existing ? existing.id : id,
			tone,
			variant,
			title,
			detail,
			dedupeKey,
			inlineScope,
			action,
			durationMs,
			createdAtMs,
			updateCount,
			notifyInBackground
		};

		if (existingIdx >= 0) {
			// Move the updated toast to the end so coalesced items hidden in overflow become visible.
			const next = [
				...this.items.slice(0, existingIdx),
				...this.items.slice(existingIdx + 1),
				toast
			];
			this.items = next;
		} else {
			let next = [...this.items, toast];
			while (next.length > MAX_RETAINED_TOASTS) {
				// Evict the oldest dismissible non-error toast first so unread errors survive bursts.
				const evictIdx = next.findIndex((entry) => entry.tone !== 'error');
				const targetIdx = evictIdx >= 0 ? evictIdx : 0;
				const evicted = next[targetIdx];
				this.clearTimer(evicted.id);
				next = next.filter((_, idx) => idx !== targetIdx);
			}
			this.items = next;
		}

		this.revision += 1;
		this.scheduleTimer(toast);
		this.announce(toast);

		if (notifyInBackground && isTabHidden) {
			void this.browserNotifications.notifyIfBackgrounded({
				id: toast.id,
				title: toast.title,
				detail: toast.detail,
				actionHref: toast.action?.href ?? null,
				fromServer
			});
		}

		return toast;
	}

	/** Handles a server-pushed `user_notification` SSE event with reload-safe ID deduplication. */
	ingestServerNotification(dto: UserNotificationEventDto): ToastItem | null {
		if (!dto || !dto.id || !dto.title) return null;
		if (this.seenServerIdSet.has(dto.id)) return null;
		this.markServerIdSeen(dto.id);
		this.invalidateOnServerNotification?.(dto);

		// Missing `channels` (older backend during rolling deploy) preserves pre-channel defaults.
		const channels = Array.isArray(dto.channels) ? dto.channels : ['in_app', 'browser_push'];
		const allowsInApp = channels.includes('in_app');
		const allowsBrowserPush = channels.includes('browser_push');
		if (!allowsInApp) return null;

		const href = sanitizeHref(dto.actionHref);
		const action: ToastAction | null =
			href && dto.actionLabel?.trim() ? { label: dto.actionLabel.trim(), href } : null;

		return this.push({
			id: dto.id,
			tone: normalizeTone(dto.severity),
			title: dto.title,
			detail: dto.detail ?? null,
			dedupeKey: dto.dedupeKey ?? null,
			inlineScope: dto.inlineScope ?? null,
			action,
			notifyInBackground: allowsBrowserPush,
			fromServer: true
		});
	}

	dismiss(id: string): void {
		this.clearTimer(id);
		if (this.items.some((item) => item.id === id)) {
			this.items = this.items.filter((item) => item.id !== id);
		}
		if (this.items.length === 0) {
			this.pausedByInteraction = false;
		}
	}

	/**
	 * Dismisses any active toast matching `dedupeKey`. Pass `onlyErrors: true` to clear sticky
	 * panel-scoped errors on unmount while letting transient save confirmations finish naturally.
	 */
	dismissByDedupeKey(dedupeKey: string, options?: { onlyErrors?: boolean }): void {
		const trimmed = dedupeKey.trim();
		if (!trimmed) return;
		const onlyErrors = options?.onlyErrors ?? false;
		const matching = this.items.filter(
			(item) => item.dedupeKey === trimmed && (!onlyErrors || item.tone === 'error')
		);
		for (const item of matching) {
			this.dismiss(item.id);
		}
	}

	hasActiveDedupeKey(dedupeKey: string, predicate?: (item: ToastItem) => boolean): boolean {
		const trimmed = dedupeKey.trim();
		if (!trimmed) return false;
		return this.items.some(
			(item) => item.dedupeKey === trimmed && (!predicate || predicate(item))
		);
	}

	clearAll(): void {
		for (const id of [...this.timers.keys()]) {
			this.clearTimer(id);
		}
		this.items = [];
		this.pausedByInteraction = false;
	}

	pauseTimers(): void {
		if (this.pausedByInteraction) return;
		this.pausedByInteraction = true;
		this.freezeRunningTimers();
	}

	resumeTimers(): void {
		if (!this.pausedByInteraction) return;
		this.pausedByInteraction = false;
		if (!this.pausedByHiddenTab) {
			this.unfreezeTimers();
		}
	}

	reset(): void {
		this.clearAll();
		this.inlineScopes.clear();
		this.seenServerIds = [];
		this.seenServerIdSet.clear();
		this.accountId = null;
		this.pausedByInteraction = false;
		this.pausedByHiddenTab = false;
		this.latestPoliteAnnouncement = '';
		this.politeAnnouncementSeq = 0;
		this.latestAssertiveAnnouncement = '';
		this.assertiveAnnouncementSeq = 0;
		this.liveRegionFallbackActive = true;
		this.revision = 0;
		this.detachVisibilitySync();
		this.browserNotifications.reset();
	}

	private get timersPaused(): boolean {
		return this.pausedByInteraction || this.pausedByHiddenTab;
	}

	private markServerIdSeen(id: string): void {
		this.seenServerIdSet.add(id);
		this.seenServerIds.push(id);
		if (this.seenServerIds.length > MAX_SEEN_NOTIFICATION_IDS) {
			const removed = this.seenServerIds.splice(0, this.seenServerIds.length - MAX_SEEN_NOTIFICATION_IDS);
			for (const oldId of removed) {
				this.seenServerIdSet.delete(oldId);
			}
		}
		writeSeenIds(this.accountId, this.seenServerIds);
	}

	private announce(toast: ToastItem): void {
		const base = toast.detail ? `${toast.title}. ${toast.detail}` : toast.title;
		const normalizedBase = /[.!?…]$/.test(base) ? base : `${base}.`;
		const message = toast.action ? `${normalizedBase} Actions available.` : base;
		const isAssertive = toast.tone === 'error' || toast.tone === 'warning';

		let handledNatively = false;
		if (typeof document !== 'undefined') {
			const doc = document as DocumentWithAriaNotify;
			if (typeof doc.ariaNotify === 'function') {
				try {
					doc.ariaNotify(message, { priority: isAssertive ? 'high' : 'normal' });
					handledNatively = true;
				} catch {
					handledNatively = false;
				}
			}
		}

		this.liveRegionFallbackActive = !handledNatively;
		if (isAssertive) {
			this.latestAssertiveAnnouncement = message;
			this.assertiveAnnouncementSeq += 1;
		} else {
			this.latestPoliteAnnouncement = message;
			this.politeAnnouncementSeq += 1;
		}
	}

	private scheduleTimer(toast: ToastItem): void {
		this.clearTimer(toast.id);
		if (toast.durationMs === null || toast.durationMs <= 0) return;

		if (this.timersPaused) {
			this.timers.set(toast.id, {
				remainingMs: toast.durationMs,
				startedAtMs: null,
				handle: null
			});
			return;
		}

		const startedAtMs = this.now();
		const handle = setTimeout(() => {
			this.dismiss(toast.id);
		}, toast.durationMs);
		this.timers.set(toast.id, {
			remainingMs: toast.durationMs,
			startedAtMs,
			handle
		});
	}

	private clearTimer(id: string): void {
		const entry = this.timers.get(id);
		if (!entry) return;
		if (entry.handle !== null) {
			clearTimeout(entry.handle);
		}
		this.timers.delete(id);
	}

	private freezeRunningTimers(): void {
		const currentMs = this.now();
		for (const [id, entry] of this.timers.entries()) {
			if (entry.handle !== null) {
				clearTimeout(entry.handle);
				const elapsed = entry.startedAtMs !== null ? Math.max(0, currentMs - entry.startedAtMs) : 0;
				const remaining = Math.max(250, entry.remainingMs - elapsed);
				this.timers.set(id, { remainingMs: remaining, startedAtMs: null, handle: null });
			}
		}
	}

	private unfreezeTimers(): void {
		const currentMs = this.now();
		for (const [id, entry] of this.timers.entries()) {
			if (entry.handle === null && entry.remainingMs > 0) {
				const handle = setTimeout(() => {
					this.dismiss(id);
				}, entry.remainingMs);
				this.timers.set(id, {
					remainingMs: entry.remainingMs,
					startedAtMs: currentMs,
					handle
				});
			}
		}
	}

	private attachVisibilitySync(): void {
		if (this.visibilityListener || typeof document === 'undefined') return;
		this.pausedByHiddenTab = document.visibilityState === 'hidden';
		const onVisibility = () => {
			const hidden = document.visibilityState === 'hidden';
			if (hidden === this.pausedByHiddenTab) return;
			this.pausedByHiddenTab = hidden;
			if (hidden) {
				this.freezeRunningTimers();
			} else if (!this.pausedByInteraction) {
				this.unfreezeTimers();
			}
		};
		document.addEventListener('visibilitychange', onVisibility);
		this.visibilityListener = onVisibility;
	}

	private detachVisibilitySync(): void {
		if (this.visibilityListener && typeof document !== 'undefined') {
			document.removeEventListener('visibilitychange', this.visibilityListener);
			this.visibilityListener = null;
		}
	}
}

export const toastsStore = new ToastsStore();
